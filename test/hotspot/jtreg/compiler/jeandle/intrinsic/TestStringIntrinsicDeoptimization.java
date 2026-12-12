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
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary String vector comparisons must retain walkable frames when their guards deoptimize
 * @library /test/lib /
 * @compile --patch-module java.base=${test.src} java/lang/JeandleStringIntrinsicCaller.java
 * @run main/othervm/timeout=180 compiler.jeandle.intrinsic.TestStringIntrinsicDeoptimization
 * @run main/othervm/timeout=180 compiler.jeandle.intrinsic.TestStringIntrinsicDeoptimization preserveFramePointer
 * @run main/othervm/timeout=180 compiler.jeandle.intrinsic.TestStringIntrinsicDeoptimization pollIntervals
 */
package compiler.jeandle.intrinsic;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class TestStringIntrinsicDeoptimization {
    private static final String CALLER = "java.lang.JeandleStringIntrinsicCaller";
    private static final String[] METHODS = {"compareToL", "compareToLU", "compareToUL", "compareToU", "equalsL", "equalsU"};

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && args[0].equals("child")) {
            exercise();
            System.out.println("String comparison guard deoptimization PASSED");
            return;
        }
        if (args.length != 0 && args[0].equals("pollIntervals")) {
            for (int interval : new int[] {0, 1, 2, 3, 4}) {
                run(false, interval);
            }
            return;
        }
        run(args.length != 0, null);
    }

    private static void run(boolean preserveFramePointer, Integer interval) throws Exception {
        Path log = Files.createTempFile("jeandle-string-guard-deopt", ".xml");
        Path dumps = Files.createTempDirectory("jeandle-string-compare-ir");
        String options = "-jeandle-verify-safepoint-coverage=fatal";
        if (interval != null) {
            options += " -jeandle-loop-strip-mining-iter=" + interval;
        }
        var command = new ArrayList<>(Arrays.asList(
                "--patch-module=java.base=" + System.getProperty("test.class.path"),
                "-Xcomp", "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:" + (preserveFramePointer ? "+" : "-") + "PreserveFramePointer",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                "-XX:JeandleLLVMOptions=" + options,
                "-XX:+JeandleDumpIR", "-XX:+JeandleDumpObjects", "-XX:JeandleDumpDirectory=" + dumps,
                "-XX:CompileCommand=compileonly," + CALLER + "::compareTo*",
                "-XX:CompileCommand=compileonly," + CALLER + "::equals*"));
        if (interval != null && interval == 4) {
            command.add("-XX:MaxVectorSize=32");
        }
        command.add(TestStringIntrinsicDeoptimization.class.getName());
        command.add("child");
        OutputAnalyzer output = ProcessTools.executeTestJava(command.toArray(String[]::new));
        output.shouldHaveExitValue(0).shouldContain("String comparison guard deoptimization PASSED");
        String xml = Files.readString(log);
        for (String method : METHODS) {
            String nmethod = xml.lines().filter(line -> line.contains("<nmethod")
                    && line.contains("compiler='jeandle'")
                    && line.contains(CALLER + " " + method + " ")).findFirst().orElseThrow(
                            () -> new AssertionError("Missing Jeandle compilation of " + method + ": " + log));
            Matcher compileId = Pattern.compile("compile_id='([0-9]+)'").matcher(nmethod);
            if (!compileId.find()) {
                throw new AssertionError("Missing compilation id: " + nmethod);
            }
            String id = "compile_id='" + compileId.group(1) + "'";
            if (!xml.lines().anyMatch(line -> line.startsWith("<uncommon_trap thread=")
                    && line.contains(id)
                    && line.contains("reason='intrinsic_or_type_checked_inlining'"))) {
                throw new AssertionError("Missing executed intrinsic guard trap for " + method + ": " + log);
            }
        }
        try (var files = Files.list(dumps)) {
            var optimized = files.filter(path -> path.toString().endsWith("_optimized.ll")).toList();
            for (String method : METHODS) {
                Path methodIR = optimized.stream().filter(path -> path.getFileName().toString()
                        .startsWith("java_lang_JeandleStringIntrinsicCaller_" + method + "_"))
                        .findFirst().orElseThrow(() -> new AssertionError("Missing comparison IR for " + method));
                String ir = Files.readString(methodIR);
                Matcher root = Pattern.compile("(?m)^define [^\n]*\\.root\"\\([^\n]* #(\\d+) gc \"hotspotgc\"")
                        .matcher(ir);
                if (!root.find() || !Pattern.compile("(?m)^attributes #" + root.group(1)
                        + " = \\{[^\n]*\"no-realign-stack\"[^\n]*\\}").matcher(ir).find()) {
                    throw new AssertionError("Comparison frame permits stack realignment: " + methodIR);
                }
                boolean hasChunkPoll = ir.lines().anyMatch(line -> line.contains("@safepoint_handler,")
                        && line.contains("\"deopt\"(") && line.contains("\"gc-live\"(ptr addrspace(1)"));
                if (!hasChunkPoll) {
                    throw new AssertionError("Missing safepoint with live array in comparison: " + methodIR);
                }
                if (!method.startsWith("equals") && interval != null && interval == 4) {
                    // With a 16-unit vector loop and a scalar tail of up to three
                    // units, a 35-unit batch would already require five iterations.
                    Path input = Path.of(methodIR.toString().replace("_optimized.ll", ".ll"));
                    String call = Files.readAllLines(input).stream()
                            .filter(line -> line.contains("call hotspotcc i32 @jeandle.string_compare_remaining("))
                            .findFirst().orElseThrow();
                    Matcher batch = Pattern.compile(", i32 ([0-9]+), i32 [0-3], i1 false\\)").matcher(call);
                    if (!batch.find() || Integer.parseInt(batch.group(1)) >= 35) {
                        throw new AssertionError("Unbounded vector and scalar work: " + call);
                    }
                }
                if (method.startsWith("equals") || (interval != null && interval > 0 && interval <= 3)) {
                    continue; // Equality kernels and tiny batches need no vector mismatch recovery.
                }
                // Mismatch masks locate the first unequal lane; scalar source
                // reloads recover its exact code units without a vector spill.
                if (!ir.contains("@llvm.cttz.")
                        || !Pattern.compile("load (?:atomic )?i(?:8|16), ptr addrspace\\(1\\)")
                                .matcher(ir).find()) {
                    throw new AssertionError("Missing scalar mismatch character recovery: " + methodIR);
                }
                if (Pattern.compile("extractelement <\\d+ x i\\d+>[^\\n]*, i\\d+ %")
                        .matcher(ir).find()) {
                    throw new AssertionError("Variable mismatch extraction requires a vector spill: " + methodIR);
                }
                if (method.equals("compareToL") && (!ir.contains("load <32 x i8>")
                        || !Pattern.compile("icmp (?:eq|ne) <32 x i8>").matcher(ir).find())) {
                    throw new AssertionError("Missing 32-byte Latin1 bulk comparison: " + methodIR);
                }
            }
        }
    }

    private static void exercise() throws Exception {
        Class<?> caller = Class.forName(CALLER);
        for (String name : METHODS) {
            Method method = caller.getMethod(name, byte[].class, byte[].class);
            if (name.startsWith("equals")) {
                byte[] left = new byte[65536];
                byte[] right = left.clone();
                if (!(boolean) method.invoke(null, left, right)) {
                    throw new AssertionError("Long equal arrays: " + name);
                }
                right[right.length - 1] = 1;
                if ((boolean) method.invoke(null, left, right)) {
                    throw new AssertionError("Final byte mismatch: " + name);
                }
                checkNullTrap(method);
                continue;
            }
            boolean aWide = name.equals("compareToU") || name.equals("compareToUL");
            boolean bWide = name.equals("compareToU") || name.equals("compareToLU");
            for (int size : new int[] {31, 32, 33, 63, 64, 65, 1023, 1024, 1025, 65536}) {
                byte[] a = new byte[size * (aWide ? 2 : 1)];
                byte[] b = new byte[size * (bWide ? 2 : 1)];
                check(method, a, b, aWide, bWide);
                b[b.length - 1] = (byte) 0xfd;
                check(method, a, b, aWide, bWide);
            }
            if (name.equals("compareToL")) {
                exerciseLatin1(method);
                continue;
            }
            boolean leftUTF16 = !name.equals("compareToLU");
            boolean rightUTF16 = !name.equals("compareToUL");
            byte[] left = new byte[leftUTF16 ? 64 : 32];
            byte[] right = new byte[rightUTF16 ? 64 : 32];
            check(method, left, right, leftUTF16, rightUTF16);
            // Exercise both vector mismatch lanes before taking the odd-array
            // guard. A variable vector extraction must not create a frame
            // that the deoptimizer cannot walk.
            for (int lane : new int[]{0, 15, 16, 31}) {
                int offset = rightUTF16 ? lane * 2 : lane;
                right[offset] = 7;
                check(method, left, right, leftUTF16, rightUTF16);
                right[offset] = 0;
            }
            byte[] odd = {1, 0, 2};
            check(method, odd, odd, leftUTF16, rightUTF16);
        }
    }

    private static void exerciseLatin1(Method method) throws Exception {
        for (int length : new int[]{0, 1, 15, 16, 17, 31, 32, 33, 63, 64, 65, 95, 96, 97, 129}) {
            byte[] left = new byte[length];
            for (int i = 0; i < length; i++) {
                left[i] = (byte) (129 + 73 * i);
            }
            byte[] right = left.clone();
            check(method, left, right, false, false);
            for (int lane = 0; lane < length; lane++) {
                right[lane] = (byte) (left[lane] ^ 0x80);
                check(method, left, right, false, false);
                check(method, right, left, false, false);
                right[lane] = left[lane];
            }
            if (length != 0) {
                byte[] prefix = Arrays.copyOf(left, length - 1);
                check(method, left, prefix, false, false);
                check(method, prefix, left, false, false);
            }
            if (length > 1) {
                right[0] = (byte) (left[0] ^ 0x80);
                right[length - 1] = (byte) (left[length - 1] ^ 0x80);
                check(method, left, right, false, false);
            }
        }
        // Take a guard after exercising every bulk mismatch lane, so the
        // deoptimizer must walk the same frame that contains the vector path.
        checkNullTrap(method);
    }

    private static void checkNullTrap(Method method) throws Exception {
        try {
            method.invoke(null, null, new byte[64]);
            throw new AssertionError("Expected NullPointerException for a null array");
        } catch (InvocationTargetException e) {
            if (!(e.getCause() instanceof NullPointerException)) {
                throw e;
            }
        }
    }

    private static void check(Method method, byte[] a, byte[] b, boolean au, boolean bu) throws Exception {
        int an = a.length >> (au ? 1 : 0);
        int bn = b.length >> (bu ? 1 : 0);
        int expected = an - bn;
        for (int i = 0; i < Math.min(an, bn); i++) {
            int x = character(a, i, au);
            int y = character(b, i, bu);
            if (x != y) {
                expected = x - y;
                break;
            }
        }
        int actual = (int) method.invoke(null, a, b);
        if (actual != expected) {
            throw new AssertionError(method.getName() + ": " + actual + " != " + expected);
        }
    }

    private static int character(byte[] a, int index, boolean utf16) {
        if (!utf16) return a[index] & 255;
        int first = a[2 * index] & 255;
        int second = a[2 * index + 1] & 255;
        return ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                ? first | second << 8 : first << 8 | second;
    }
}
