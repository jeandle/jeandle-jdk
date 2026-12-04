/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 */

/*
 * @test
 * @summary Verify protected Unsafe copy faults from Jeandle code become InternalError
 * @requires os.family == "linux" & vm.bits == "64" & vm.compiler2.enabled
 * @modules java.base/jdk.internal.misc java.base/java.nio:+open
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.fileCheck.FileCheck
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeCopyMemoryFault
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.Buffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeCopyMemoryFault {
    public static void main(String[] args) throws Exception {
        for (String side : List.of("source", "destination")) {
            for (boolean disabled : new boolean[]{false, true}) {
                Path dump = Files.createTempDirectory("unsafe-copy-fault-" + side);
                List<String> command = new ArrayList<>(List.of(
                        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "--add-opens=java.base/java.nio=ALL-UNNAMED",
                        "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                        "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xmx128m",
                        "-XX:CompileThreshold=1000000", "-Xlog:jeandle=debug",
                        "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                        "-XX:CompileCommand=compileonly," + Worker.class.getName() + "::copy",
                        "-XX:CompileCommand=dontinline," + Worker.class.getName() + "::copy",
                        "-XX:CompileCommand=inline,jdk.internal.misc.Unsafe::*"));
                if (disabled) {
                    command.add("-XX:DisableIntrinsic=_copyMemory");
                }
                command.addAll(List.of(Worker.class.getName(), side));
                OutputAnalyzer output = ProcessTools.executeCommand(
                        ProcessTools.createLimitedTestJavaProcessBuilder(command));
                output.shouldHaveExitValue(0).shouldContain("COMPILED before fault")
                        .shouldContain("RECOVERED " + side).shouldContain("POST-FAULT copy passed");
                Method method = Worker.class.getDeclaredMethod("copy", Object.class, long.class,
                        Object.class, long.class, long.class);
                FileCheck check = new FileCheck(dump.toString(), method, true);
                check.selectFunction("^define .*TestUnsafeCopyMemoryFault.*_copy\\(");
                if (disabled) {
                    check.checkPattern("(call|invoke).*Unsafe_copyMemory0\\(");
                    check.checkNot("@StubRoutines_unsafe_arraycopy");
                } else {
                    check.checkPatternAnywhere("store volatile i8 1, ptr");
                    check.checkPatternAnywhere("call.*@StubRoutines_unsafe_arraycopy[^ (]*\\(");
                    check.checkPatternAnywhere("store volatile i8 0, ptr");
                }
            }
        }
    }

    public static class Worker {
        private static final Unsafe U = Unsafe.getUnsafe();

        public static void copy(Object src, long srcOffset, Object dst, long dstOffset, long bytes) {
            U.copyMemory(src, srcOffset, dst, dstOffset, bytes);
        }

        public static void main(String[] args) throws Exception {
            int page = U.pageSize();
            Path file = Files.createTempFile("unsafe-copy-mapping", ".bin");
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ,
                    StandardOpenOption.WRITE)) {
                MappedByteBuffer mapping = channel.map(FileChannel.MapMode.READ_WRITE, 0, 3L * page);
                try {
                    Field field = Buffer.class.getDeclaredField("address");
                    field.setAccessible(true);
                    long address = field.getLong(mapping) + page;
                    byte[] bytes = new byte[256];
                    boolean sourceFault = args[0].equals("source");
                    Object src = sourceFault ? null : bytes;
                    long srcOffset = sourceFault ? address : Unsafe.ARRAY_BYTE_BASE_OFFSET;
                    Object dst = sourceFault ? bytes : null;
                    long dstOffset = sourceFault ? Unsafe.ARRAY_BYTE_BASE_OFFSET : address;
                    copy(src, srcOffset, dst, dstOffset, bytes.length);
                    WhiteBox wb = WhiteBox.getWhiteBox();
                    Method method = Worker.class.getDeclaredMethod("copy", Object.class, long.class,
                            Object.class, long.class, long.class);
                    Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), "enqueue copy");
                    Asserts.assertTrue(wb.isMethodCompiled(method), "installed copy");
                    Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4, "copy compilation level");
                    copy(src, srcOffset, dst, dstOffset, bytes.length);
                    channel.truncate(page);
                    Asserts.assertTrue(wb.isMethodCompiled(method), "compiled before truncated mapping access");
                    System.out.println("COMPILED before fault");
                    try {
                        copy(src, srcOffset, dst, dstOffset, bytes.length);
                        wb.forceSafepoint();
                        throw new AssertionError("Expected InternalError after truncated mapping access");
                    } catch (InternalError expected) {
                        Asserts.assertTrue(expected.getMessage().contains("fault occurred in an unsafe memory access"),
                                "unsafe-access InternalError: " + expected);
                        System.out.println("RECOVERED " + args[0]);
                    }
                    byte[] result = new byte[256];
                    for (int i = 0; i < bytes.length; i++) {
                        bytes[i] = (byte) (i * 13 + 7);
                    }
                    copy(bytes, Unsafe.ARRAY_BYTE_BASE_OFFSET, result,
                            Unsafe.ARRAY_BYTE_BASE_OFFSET, bytes.length);
                    Asserts.assertTrue(java.util.Arrays.equals(bytes, result), "copy after fault recovery");
                    System.out.println("POST-FAULT copy passed");
                } finally {
                    U.invokeCleaner(mapping);
                }
            } finally {
                Files.delete(file);
            }
        }
    }
}
