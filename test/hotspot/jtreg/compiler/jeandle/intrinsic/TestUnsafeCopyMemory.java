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
 * @summary Verify Unsafe bulk copies, nullable bases, overlap, and intrinsic gates
 * @requires vm.bits == "64" & vm.compiler2.enabled
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.fileCheck.FileCheck
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeCopyMemory
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeCopyMemory {
    public static void main(String[] args) throws Exception {
        run("enabled", List.of("-XX:+UseG1GC"), true);
        run("uncompressed", List.of("-XX:-UseCompressedOops"), true);
        run("serial", List.of("-XX:+UseSerialGC"), true);
        run("disabled", List.of("-XX:DisableIntrinsic=_copyMemory"), false);
        run("unsafe-disabled", List.of("-XX:-InlineUnsafeOps"), false);
        run("arraycopy-disabled", List.of("-XX:-InlineArrayCopy"), false);
        run("directive", List.of("-XX:CompileCommand=option," + Worker.class.getName()
                + "::copy,ccstrlist,DisableIntrinsic,_copyMemory"), false);
    }

    private static void run(String mode, List<String> options, boolean intrinsic) throws Exception {
        Path dump = Files.createTempDirectory("unsafe-copy-" + mode);
        List<String> command = new ArrayList<>(List.of(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xmx128m",
                "-XX:CompileThreshold=1000000", "-Xlog:jeandle=debug",
                "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                "-XX:CompileCommand=compileonly," + Worker.class.getName() + "::copy",
                "-XX:CompileCommand=dontinline," + Worker.class.getName() + "::copy",
                "-XX:CompileCommand=inline,jdk.internal.misc.Unsafe::*"));
        command.addAll(options);
        command.add(Worker.class.getName());
        OutputAnalyzer output = ProcessTools.executeCommand(
                ProcessTools.createLimitedTestJavaProcessBuilder(command));
        output.shouldHaveExitValue(0).shouldContain("EXECUTED compiled copy");
        Asserts.assertEQ(Pattern.compile("Method `[^\\n]*jdk\\.internal\\.misc\\.Unsafe\\.copyMemory0\\([^\\n]* is parsed as intrinsic")
                .matcher(output.getOutput()).find(),
                intrinsic, "intrinsic recognition in " + mode);
        Method method = Worker.class.getDeclaredMethod("copy", Object.class, long.class,
                Object.class, long.class, long.class);
        // Unsafe's Java wrapper may be inlined by the LLVM pipeline, so
        // inspect its expansion in the final compiled caller.
        FileCheck check = new FileCheck(dump.toString(), method, true);
        check.selectFunction("^define .*TestUnsafeCopyMemory.*_copy\\(");
        if (intrinsic) {
            check.checkPatternAnywhere("store volatile i8 1, ptr");
            check.checkPatternAnywhere("call.*void @StubRoutines_unsafe_arraycopy[^ (]*\\(ptr .*ptr .*i64 ");
            check.checkPatternAnywhere("store volatile i8 0, ptr");
            check.checkNotPattern("(call|invoke).*@[^ ]*Unsafe_copyMemory0\\(");
        } else {
            check.checkPattern("(call|invoke).*@[^ ]*Unsafe_copyMemory0\\(");
            check.checkNot("@StubRoutines_unsafe_arraycopy");
        }
        if (intrinsic) {
            checkLeafCalls(dump, method);
        }
        System.out.println("VERIFIED " + mode + " " + dump);
    }

    private static void checkLeafCalls(Path dump, Method method) throws Exception {
        String prefix = method.getDeclaringClass().getName().replace('.', '_') + "_copy";
        try (var paths = Files.list(dump)) {
            for (Path path : paths.filter(p -> p.getFileName().toString().startsWith(prefix))
                    .filter(p -> p.toString().endsWith("_optimized.ll")).toList()) {
                String module = Files.readString(path);
                var calls = Pattern.compile("(?m)^.*call.*@StubRoutines_unsafe_arraycopy[^ (]*\\([^\\n]*\\) #(\\d+)")
                        .matcher(module);
                int count = 0;
                while (calls.find()) {
                    count++;
                    var attributes = Pattern.compile("attributes #" + calls.group(1) + " = \\{([^}]*)}")
                            .matcher(module);
                    Asserts.assertTrue(attributes.find(), "call attributes in " + path);
                    String attrs = attributes.group(1);
                    Asserts.assertTrue(attrs.contains("\"gc-leaf-function\""), "leaf copy in " + path);
                    Asserts.assertFalse(attrs.contains("memory("), "conservative copy memory effects in " + path);
                }
                Asserts.assertTrue(count > 0, "copy calls in " + path);
                checkProtection(module, path, method);
            }
        }
    }

    static void checkProtection(String module, Path path, Method method) {
        String name = method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName();
        var body = Pattern.compile("(?ms)^define [^\\n]*" + Pattern.quote(name) + "\\([^\\n]*\\{\\n(.*?)^}")
                .matcher(module);
        Asserts.assertTrue(body.find(), "copy body in " + path);
        var blocks = new LinkedHashMap<String, List<String>>();
        String identifier = "(?:\"(?:[^\"\\\\]|\\\\.)*\"|[\\w.$-]+)";
        Pattern blockLabel = Pattern.compile("^(" + identifier + "):(?:\\s*;.*)?$");
        Pattern blockEdge = Pattern.compile("label %(" + identifier + ")");
        String block = "entry";
        blocks.put(block, new ArrayList<>());
        for (String line : body.group(1).split("\\n")) {
            var label = blockLabel.matcher(line);
            if (label.matches()) {
                if (blocks.size() == 1 && blocks.get("entry") != null && blocks.get("entry").isEmpty()) {
                    blocks.remove("entry");
                }
                block = label.group(1);
                blocks.put(block, new ArrayList<>());
            } else if (!line.isBlank() && !line.stripLeading().startsWith(";")) {
                blocks.get(block).add(line.trim());
            }
        }
        record State(String block, boolean protectedCopy) { }
        var queue = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        queue.add(new State(blocks.keySet().iterator().next(), false));
        int copies = 0;
        while (!queue.isEmpty()) {
            State state = queue.remove();
            if (!seen.add(state)) {
                continue;
            }
            boolean protectedCopy = state.protectedCopy();
            List<String> successors = new ArrayList<>();
            Asserts.assertTrue(blocks.containsKey(state.block()), "CFG block " + state.block());
            for (String line : blocks.get(state.block())) {
                if (line.contains("store volatile i8 1,")) protectedCopy = true;
                if (line.contains("store volatile i8 0,")) protectedCopy = false;
                if (line.contains("call") && line.contains("@StubRoutines_unsafe_arraycopy")) {
                    copies++;
                    Asserts.assertTrue(protectedCopy, "copy protected on every CFG path in " + path);
                }
                if (line.contains("experimental.gc.statepoint")) {
                    Asserts.assertFalse(protectedCopy, "no safepoint in protected copy in " + path);
                }
                if (line.startsWith("ret ") || line.startsWith("resume ")) {
                    Asserts.assertFalse(protectedCopy, "protection cleared on return in " + path);
                }
                var edge = blockEdge.matcher(line);
                while (edge.find()) successors.add(edge.group(1));
            }
            for (String successor : successors) queue.add(new State(successor, protectedCopy));
        }
        Asserts.assertTrue(copies > 0, "reachable copy calls in " + path);
    }

    public static class Worker {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;

        public static void copy(Object src, long srcOffset, Object dst, long dstOffset, long bytes) {
            U.copyMemory(src, srcOffset, dst, dstOffset, bytes);
        }

        public static void main(String[] args) throws Exception {
            // Exercise both nullable bases before requesting compilation.
            exercise();
            WhiteBox wb = WhiteBox.getWhiteBox();
            Method method = Worker.class.getDeclaredMethod("copy", Object.class, long.class,
                    Object.class, long.class, long.class);
            Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), "enqueue copy");
            Asserts.assertTrue(wb.isMethodCompiled(method), "installed copy");
            Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4, "copy compilation level");
            exercise();
            Asserts.assertTrue(wb.isMethodCompiled(method), "copy remained compiled after assertions");
            System.out.println("EXECUTED compiled copy");
        }

        private static void exercise() {
            int capacity = 512;
            long nativeSrc = U.allocateMemory(capacity);
            long nativeDst = U.allocateMemory(capacity);
            try {
                for (int kind = 0; kind < 4; kind++) {
                    byte[] src = new byte[capacity];
                    byte[] dst = new byte[capacity];
                    Object srcBase = (kind & 1) == 0 ? src : null;
                    Object dstBase = (kind & 2) == 0 ? dst : null;
                    long srcBaseOffset = srcBase == null ? nativeSrc : BASE;
                    long dstBaseOffset = dstBase == null ? nativeDst : BASE;
                    for (int srcDelta = 0; srcDelta < 8; srcDelta++) {
                        for (int dstDelta = 0; dstDelta < 8; dstDelta++) {
                            for (int size : new int[]{0, 1, 2, 3, 4, 7, 8, 9, 15, 16, 17,
                                    31, 32, 33, 63, 64, 65, 127, 128, 129, 255, 256, 257}) {
                                byte[] expected = new byte[capacity];
                                Arrays.fill(expected, (byte) 0x5a);
                                for (int i = 0; i < capacity; i++) {
                                    U.putByte(srcBase, srcBaseOffset + i, (byte) (i * 37 + 11));
                                    U.putByte(dstBase, dstBaseOffset + i, (byte) 0x5a);
                                }
                                for (int i = 0; i < size; i++) {
                                    expected[dstDelta + i] = (byte) ((srcDelta + i) * 37 + 11);
                                }
                                copy(srcBase, srcBaseOffset + srcDelta,
                                        dstBase, dstBaseOffset + dstDelta, size);
                                for (int i = 0; i < capacity; i++) {
                                    Asserts.assertEQ(U.getByte(dstBase, dstBaseOffset + i), expected[i],
                                            "copy bytes and untouched destination");
                                    Asserts.assertEQ(U.getByte(srcBase, srcBaseOffset + i),
                                            (byte) (i * 37 + 11), "source unchanged");
                                }
                            }
                        }
                    }
                }
                overlap(new byte[capacity], BASE, capacity);
                overlap(null, nativeSrc, capacity);
                primitiveArrays();
                largeCopy();
                copy(null, 0, null, 0, 0);
                expectIllegalArgument(() -> copy(new byte[8], BASE, new byte[8], BASE, -1));
                expectIllegalArgument(() -> copy(new Object[8], BASE, new byte[8], BASE, 1));
                expectIllegalArgument(() -> copy(new byte[8], BASE, new Object[8], BASE, 1));
            } finally {
                U.freeMemory(nativeDst);
                U.freeMemory(nativeSrc);
            }
        }

        private static void overlap(Object base, long offset, int capacity) {
            for (int shift : new int[]{-17, -8, -3, -1, 0, 1, 3, 8, 17}) {
                for (int size : new int[]{1, 2, 7, 8, 9, 16, 31, 64, 127, 257}) {
                    byte[] expected = new byte[capacity];
                    for (int i = 0; i < capacity; i++) {
                        expected[i] = (byte) (i * 19 + 5);
                        U.putByte(base, offset + i, expected[i]);
                    }
                    byte[] snapshot = expected.clone();
                    for (int i = 0; i < size; i++) {
                        expected[64 + shift + i] = snapshot[64 + i];
                    }
                    copy(base, offset + 64, base, offset + 64 + shift, size);
                    for (int i = 0; i < capacity; i++) {
                        Asserts.assertEQ(U.getByte(base, offset + i), expected[i], "overlap shift " + shift);
                    }
                }
            }
        }

        private static void primitiveArrays() {
            for (Object src : new Object[]{new boolean[16], new byte[16], new short[16],
                    new char[16], new int[16], new long[16], new float[16], new double[16]}) {
                int base = U.arrayBaseOffset(src.getClass());
                int size = U.arrayIndexScale(src.getClass()) * 16;
                byte[] dst = new byte[size];
                for (int i = 0; i < size; i++) {
                    U.putByte(src, base + i, (byte) (i * 7 + 1));
                }
                copy(src, base, dst, BASE, size);
                for (int i = 0; i < size; i++) {
                    Asserts.assertEQ(dst[i], (byte) (i * 7 + 1), "primitive array copy");
                }
            }
        }

        private static void largeCopy() {
            byte[] src = new byte[65536 + 8];
            byte[] dst = new byte[src.length];
            for (int i = 0; i < src.length; i++) {
                src[i] = (byte) (i * 13 + 3);
            }
            copy(src, BASE, dst, BASE, src.length);
            Asserts.assertTrue(Arrays.equals(src, dst), "large copy");
        }

        private static void expectIllegalArgument(Runnable action) {
            try {
                action.run();
                throw new AssertionError("Expected IllegalArgumentException");
            } catch (IllegalArgumentException expected) {
            }
        }
    }
}
