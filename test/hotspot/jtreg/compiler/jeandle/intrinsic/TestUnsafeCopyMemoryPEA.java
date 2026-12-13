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
 * @summary Fold private Unsafe copy windows and preserve protected copy paths for materialized bases and locks
 * @requires vm.bits == "64" & vm.compiler2.enabled
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.intrinsic.TestUnsafeCopyMemory
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeCopyMemoryPEA
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeCopyMemoryPEA {
    private static final String[] TARGETS = {
        "fresh", "toHeap", "fromHeap", "lockedSource", "lockedDestination", "lockedBoth", "conditional", "repeated", "overlap"
    };

    public static void main(String[] args) throws Exception {
        for (int lockingMode = 0; lockingMode <= 2; lockingMode++) {
            run(lockingMode, true);
        }
        run(0, false);
    }

    private static void run(int lockingMode, boolean pea) throws Exception {
        Path dump = Files.createTempDirectory("unsafe-copy-pea-" + lockingMode + "-" + pea);
        List<String> command = new ArrayList<>(List.of(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+UnlockExperimentalVMOptions",
                "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch",
                "-XX:CompileThreshold=1000000", "-Xms32m", "-Xmx32m", "-XX:+UseG1GC",
                "-XX:LockingMode=" + lockingMode, "-XX:" + (pea ? "+" : "-") + "JeandleDoPEA",
                "-Xlog:jeandle=debug,gc,monitorinflation=debug", "-XX:+PrintCompilation",
                "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                "-XX:CompileCommand=compileonly," + Worker.class.getName() + "::*",
                "-XX:CompileCommand=inline,jdk.internal.misc.Unsafe::*"));
        command.add(Worker.class.getName());
        var output = ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(command));
        output.shouldHaveExitValue(0).shouldContain("EXECUTED compiled PEA copies")
                .shouldContain("Unsafe.copyMemory0").shouldContain("is parsed as intrinsic");
        for (String target : TARGETS) {
            Method method = Worker.class.getDeclaredMethod(target, int.class);
            FileCheck check = new FileCheck(dump.toString(), method, true);
            check.selectFunction("^define .*TestUnsafeCopyMemoryPEA.*_" + target + "\\(");
            boolean folded = pea && (target.equals("fresh") || target.equals("repeated") || target.equals("overlap")
                    || target.equals("toHeap") || target.equals("fromHeap"));
            if (folded) {
                check.checkNotPattern("(call|invoke).*@StubRoutines_unsafe_arraycopy");
                check.checkNotPattern("(call|invoke).*@(?:jeandle\\.)?new_array\\b");
                check.checkNot("store volatile i8 1");
                if (target.equals("toHeap")) {
                    check.checkPatternAnywhere("store atomic i64 .* unordered, align 8");
                } else if (target.equals("fromHeap")) {
                    check.checkPatternAnywhere("load atomic i64, .* unordered, align 8");
                }
                continue;
            }
            check.checkPatternAnywhere("call.*@StubRoutines_unsafe_arraycopy_heap_heap\\(");
            String prefix = method.getDeclaringClass().getName().replace('.', '_') + "_" + target + "_";
            try (var paths = Files.list(dump)) {
                List<Path> modules = paths.filter(path -> path.getFileName().toString().startsWith(prefix))
                        .filter(path -> path.toString().endsWith("_optimized.ll")).toList();
                Asserts.assertFalse(modules.isEmpty(), "compiled IR for " + target);
                for (Path module : modules) {
                    String ir = Files.readString(module);
                    TestUnsafeCopyMemory.checkProtection(ir, module, method);
                    if (target.equals("fresh") || target.equals("repeated")) {
                        Asserts.assertFalse(Pattern.compile("call void @StubRoutines_unsafe_arraycopy(?:\\(|_(?:native_heap|heap_native)\\()")
                                .matcher(ir).find(), "known heap bases have no native copy paths in " + module);
                    }
                }
            }
        }
        System.out.println("VERIFIED PEA=" + pea + " locking=" + lockingMode + " " + dump);
    }

    public static class Worker {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
        private static final byte[] SOURCE = new byte[32];
        private static final byte[] DESTINATION = new byte[32];
        private static Object firstLock;
        private static Object secondLock;

        public static int fresh(int value) {
            byte[] src = new byte[32];
            byte[] dst = new byte[32];
            src[0] = (byte) value;
            src[17] = (byte) (value + 1);
            U.copyMemory(src, BASE, dst, BASE, 32);
            return dst[0] + dst[17] + dst[1] + dst[31];
        }

        public static int toHeap(int value) {
            byte[] src = { (byte) value, 0, 1, 2, 3, 4, 5, (byte) (value + 1) };
            U.copyMemory(src, BASE, DESTINATION, BASE + 8, 8);
            return DESTINATION[8] + DESTINATION[15];
        }

        public static int fromHeap(int value) {
            SOURCE[8] = (byte) value;
            SOURCE[15] = (byte) (value + 1);
            byte[] dst = new byte[8];
            U.copyMemory(SOURCE, BASE + 8, dst, BASE, 8);
            SOURCE[8] = 0;
            return dst[0] + dst[7];
        }

        public static int lockedSource(int value) {
            byte[] src = new byte[32];
            synchronized (src) {
                src[0] = (byte) value;
                src[17] = (byte) (value + 1);
                U.copyMemory(src, BASE, DESTINATION, BASE, 32);
            }
            firstLock = src;
            return DESTINATION[0] + DESTINATION[17];
        }

        public static int lockedDestination(int value) {
            byte[] dst = new byte[32];
            SOURCE[0] = (byte) value;
            SOURCE[17] = (byte) (value + 1);
            synchronized (dst) {
                U.copyMemory(SOURCE, BASE, dst, BASE, 32);
            }
            firstLock = dst;
            return dst[0] + dst[17];
        }

        public static int lockedBoth(int value) {
            byte[] src = new byte[32];
            byte[] dst = new byte[32];
            synchronized (src) {
                synchronized (dst) {
                    src[0] = (byte) value;
                    src[17] = (byte) (value + 1);
                    U.copyMemory(src, BASE, dst, BASE, 32);
                }
            }
            firstLock = src;
            secondLock = dst;
            return dst[0] + dst[17];
        }

        public static int conditional(int value) {
            byte[] src;
            if ((value & 1) == 0) {
                src = new byte[32];
                src[0] = (byte) value;
            } else {
                src = new byte[40];
                src[0] = (byte) value;
            }
            byte[] dst = new byte[32];
            src[17] = (byte) (value + 1);
            U.copyMemory(src, BASE, dst, BASE, 32);
            return dst[0] + dst[17];
        }

        public static int repeated(int value) {
            byte[] src = new byte[32];
            byte[] dst = new byte[32];
            src[7] = (byte) value;
            U.copyMemory(src, BASE, dst, BASE, 32);
            int first = dst[7];
            src[7] = (byte) (value + 1);
            U.copyMemory(src, BASE, dst, BASE, 32);
            return first + dst[7];
        }

        public static int overlap(int value) {
            int[] array = { value };
            long base = Unsafe.ARRAY_INT_BASE_OFFSET;
            U.copyMemory(array, base, array, base + 1, 3);
            return array[0];
        }

        private static void exercise(int value) {
            int expected = (byte) value + (byte) (value + 1);
            Asserts.assertEQ(fresh(value), expected, "fresh arrays and initialized cells");
            Asserts.assertEQ(toHeap(value), expected, "publish a coherent word");
            Asserts.assertEQ(DESTINATION[14], (byte) 5, "middle of published word");
            Asserts.assertEQ(fromHeap(value), expected, "snapshot before source mutation");
            Asserts.assertEQ(lockedSource(value), expected, "locked source");
            Asserts.assertFalse(Thread.holdsLock(firstLock), "source lock released");
            Asserts.assertEQ(lockedDestination(value), expected, "locked destination");
            Asserts.assertFalse(Thread.holdsLock(firstLock), "destination lock released");
            Asserts.assertEQ(lockedBoth(value), expected, "two virtual locks");
            Asserts.assertFalse(Thread.holdsLock(firstLock), "first nested lock released");
            Asserts.assertFalse(Thread.holdsLock(secondLock), "second nested lock released");
            Asserts.assertEQ(conditional(value), expected, "conditional source identity");
            Asserts.assertEQ(repeated(value), expected, "copy read/write ordering");
            int packed = value * 0x01020305;
            int moved = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                    ? (packed << 8) | (packed & 0xff)
                    : (packed >>> 8) | (packed & 0xff000000);
            Asserts.assertEQ(overlap(packed), moved, "overlapping unaligned bytes");
        }

        public static void main(String[] args) throws Exception {
            for (int i = 0; i < 64; i++) exercise(i);
            WhiteBox wb = WhiteBox.getWhiteBox();
            for (String name : TARGETS) {
                Method method = Worker.class.getDeclaredMethod(name, int.class);
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), "enqueue " + name);
                Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4, "compiled " + name);
            }
            for (int i = 0; i < 10000; i++) exercise(i);
            for (String name : TARGETS) {
                Method method = Worker.class.getDeclaredMethod(name, int.class);
                Asserts.assertTrue(wb.isMethodCompiled(method), "still compiled after assertions: " + name);
            }
            System.out.println("EXECUTED compiled PEA copies");
        }
    }
}
