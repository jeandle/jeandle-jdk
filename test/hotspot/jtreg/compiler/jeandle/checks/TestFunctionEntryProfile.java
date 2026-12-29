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
 * @summary Publish observed normal entry profiles without treating training trips as semantic bounds
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseOnStackReplacement
 *      -XX:CompileThreshold=1000 -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestFunctionEntryProfile::test*
 *      compiler.jeandle.checks.TestFunctionEntryProfile true
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseOnStackReplacement
 *      -XX:CompileThreshold=1000 -XX:+JeandleDumpIR -XX:-JeandleUseProfile
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestFunctionEntryProfile::test*
 *      compiler.jeandle.checks.TestFunctionEntryProfile false
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestFunctionEntryProfile {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final int COUNT_LIMIT = 1 << 30; // InvocationCounter::count_limit
    private static int effects;

    public static int testCold(int value) {
        return value * 3 + 1;
    }

    public static int testHot(int[] a, int end, int offset) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            effects++;
            sum += a[3 * i + offset];
        }
        return sum;
    }

    public static int testSlice(int[] a, int start, int end) {
        int sum = 0;
        for (int i = start; i < end; i++) sum += a[i];
        return sum;
    }

    private static void checkTrainingChange() throws Exception {
        Method slice = TestFunctionEntryProfile.class.getDeclaredMethod("testSlice", int[].class, int.class, int.class);
        int[] a = new int[4096];
        java.util.Arrays.fill(a, 1);
        for (int i = 0; i < 10000; i++) Asserts.assertEquals(testSlice(a, 1, 1), 0);
        Asserts.assertTrue(WB.isMethodCompiled(slice));
        int initialId = (int) WB.getNMethod(slice, false)[3];
        for (int i = 0; i < 10000; i++) Asserts.assertEquals(testSlice(a, 1, 3), 2);
        Asserts.assertGT(WB.getMethodTrapCount(slice, "unstable_if"), 0);
        Asserts.assertTrue(WB.isMethodCompiled(slice));
        int id = (int) WB.getNMethod(slice, false)[3];
        Asserts.assertNE(id, initialId);
        String ir = input(slice, false);
        entryProfile(slice, false, ir, true);
        Asserts.assertTrue(ir.startsWith("; jeandle compile_id=" + id + " entry_bci=-1 "));
        String branch = headerBranches(ir, "_testSlice([III)I.").get(0).line();
        Asserts.assertFalse(branch.contains("!prof"), "mixed loop entry counts: " + branch);
        Asserts.assertEquals(testSlice(a, 1, a.length - 1), a.length - 2);
        Asserts.assertEquals(testSlice(null, 1, 0), 0);
        Asserts.assertEQ((int) WB.getNMethod(slice, false)[3], id);
        try {
            testSlice(a, 1, a.length + 1);
            throw new AssertionError("missing range exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "testSlice");
        }
    }

    public static int testOsr(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            effects++;
            sum += a[i & 7];
        }
        return sum;
    }

    // With an end beyond the array, the element access fails before the exit
    // test can: the call ends in an exception while the loop is still running.
    public static int testLateExit(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) sum += a[i];
        return sum;
    }

    // The same loop inside an outer loop long enough to be profiled itself.
    public static int testNestedLateExit(int[] a, int end) {
        int sum = 0;
        for (int k = 0; k < 64; k++) {
            for (int i = 0; i < end; i++) sum += a[i];
        }
        return sum;
    }

    // An inner loop trained with a range that never runs its body.
    public static int testNestedSlice(int[] a, int start, int end) {
        int sum = 0;
        for (int k = 0; k < 2; k++) {
            for (int i = start; i < end; i++) sum += a[i];
        }
        return sum;
    }

    // A loop compiled before its exit was ever taken prunes the exit and traps
    // on the first exit. The recompile sees a loop that repeats far more often
    // than it is entered and publishes that profile.
    private static void checkLateExit() throws Exception {
        Method loop = TestFunctionEntryProfile.class.getDeclaredMethod("testLateExit", int[].class, int.class);
        int[] a = new int[1 << 16];
        for (int i = 0; i < a.length; i++) a[i] = i;
        try {
            testLateExit(a, a.length + 1);
            throw new AssertionError("missing range exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "testLateExit");
        }
        WB.enqueueMethodForCompilation(loop, 4);
        Asserts.assertTrue(WB.isMethodCompiled(loop), "loop compiled");
        int initialId = (int) WB.getNMethod(loop, false)[3];
        String pruned = input(loop, false);
        Asserts.assertTrue(pruned.startsWith("; jeandle compile_id=" + initialId + " entry_bci=-1 "));
        Asserts.assertTrue(pruned.contains("unstable_if_trap"), "exit pruned before it was ever taken");
        int[] small = new int[100];
        java.util.Arrays.fill(small, 1);
        Asserts.assertEquals(testLateExit(small, small.length), 100);
        Asserts.assertGT(WB.getMethodTrapCount(loop, "unstable_if"), 0, "pruned loop exit traps");
        WB.enqueueMethodForCompilation(loop, 4);
        Asserts.assertTrue(WB.isMethodCompiled(loop));
        int id = (int) WB.getNMethod(loop, false)[3];
        Asserts.assertNE(id, initialId);
        String ir = input(loop, false);
        Asserts.assertTrue(ir.startsWith("; jeandle compile_id=" + id + " entry_bci=-1 "));
        Asserts.assertFalse(ir.contains("unstable_if_trap"), "exit pruned again");
        List<HeaderBranch> branches = headerBranches(ir, "_testLateExit([II)I.");
        Asserts.assertEquals(branches.size(), 1, "one loop header: " + branches);
        long[] weights = exitWeights(ir, branches.get(0).line());
        Asserts.assertEquals(weights[0], 1L, "the exit was taken once");
        Asserts.assertGT(weights[1], weights[0], "the loop body repeats");
        Asserts.assertEquals(testLateExit(small, small.length), 100);
        Asserts.assertEQ((int) WB.getNMethod(loop, false)[3], id);
    }

    // Inside a nest the exit of the inner loop leads back to the inner header
    // through the outer loop, but is still an exit: after the trap the profile
    // of a repeating inner loop is published as well.
    private static void checkNestedLateExit() throws Exception {
        Method nest = TestFunctionEntryProfile.class.getDeclaredMethod("testNestedLateExit", int[].class, int.class);
        int[] a = new int[1 << 16];
        java.util.Arrays.fill(a, 1);
        try {
            testNestedLateExit(a, a.length + 1);
            throw new AssertionError("missing range exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "testNestedLateExit");
        }
        WB.enqueueMethodForCompilation(nest, 4);
        Asserts.assertTrue(WB.isMethodCompiled(nest), "nest compiled");
        int initialId = (int) WB.getNMethod(nest, false)[3];
        String pruned = input(nest, false);
        Asserts.assertTrue(pruned.startsWith("; jeandle compile_id=" + initialId + " entry_bci=-1 "));
        Asserts.assertTrue(pruned.contains("unstable_if_trap"), "inner exit pruned before it was ever taken");
        // One element per trip: the call that takes the trap stays in the
        // interpreter until it returns, so that both loop headers are profiled.
        int[] tiny = {1};
        Asserts.assertEquals(testNestedLateExit(tiny, tiny.length), 64);
        Asserts.assertGT(WB.getMethodTrapCount(nest, "unstable_if"), 0, "pruned loop exit traps");
        WB.enqueueMethodForCompilation(nest, 4);
        Asserts.assertTrue(WB.isMethodCompiled(nest));
        int id = (int) WB.getNMethod(nest, false)[3];
        Asserts.assertNE(id, initialId);
        String ir = input(nest, false);
        Asserts.assertTrue(ir.startsWith("; jeandle compile_id=" + id + " entry_bci=-1 "));
        Asserts.assertFalse(ir.contains("unstable_if_trap"), "exit pruned again");
        List<HeaderBranch> branches = headerBranches(ir, "_testNestedLateExit([II)I.");
        Asserts.assertEquals(branches.size(), 2, "the header branch of each loop: " + branches);
        // The inner loop is left once per outer trip, the outer loop once per call.
        long[] outer = exitWeights(ir, branches.get(0).line());
        Asserts.assertEquals(outer[0], 1L, "one outer exit: " + branches.get(0).line());
        Asserts.assertGT(outer[1], outer[0], "the outer loop repeats");
        long[] inner = exitWeights(ir, branches.get(1).line());
        Asserts.assertEquals(inner[0], 64L, "one inner exit per outer trip: " + branches.get(1).line());
        Asserts.assertGT(inner[1], inner[0], "the inner loop repeats");
        Asserts.assertEquals(testNestedLateExit(tiny, tiny.length), 64);
        Asserts.assertEQ((int) WB.getNMethod(nest, false)[3], id);
    }

    // As in checkTrainingChange, with the loop inside a nest: the path from the
    // inner exit back to the inner header runs through the outer loop, which
    // must not turn the exit into the back edge of the inner loop.
    private static void checkNestedTrainingChange() throws Exception {
        Method nest = TestFunctionEntryProfile.class.getDeclaredMethod("testNestedSlice", int[].class, int.class, int.class);
        int[] a = new int[4096];
        java.util.Arrays.fill(a, 1);
        for (int i = 0; i < 10000; i++) Asserts.assertEquals(testNestedSlice(a, 1, 1), 0);
        Asserts.assertTrue(WB.isMethodCompiled(nest));
        int initialId = (int) WB.getNMethod(nest, false)[3];
        for (int i = 0; i < 10000; i++) Asserts.assertEquals(testNestedSlice(a, 1, 3), 4);
        Asserts.assertGT(WB.getMethodTrapCount(nest, "unstable_if"), 0);
        Asserts.assertTrue(WB.isMethodCompiled(nest));
        int id = (int) WB.getNMethod(nest, false)[3];
        Asserts.assertNE(id, initialId);
        String ir = input(nest, false);
        Asserts.assertTrue(ir.startsWith("; jeandle compile_id=" + id + " entry_bci=-1 "));
        List<HeaderBranch> branches = headerBranches(ir, "_testNestedSlice([III)I.");
        Asserts.assertEquals(branches.size(), 2, "the header branch of each loop: " + branches);
        // The outer loop repeats in every call. The counts of the inner loop
        // still mix zero-trip entries with the iterations of later calls.
        Asserts.assertTrue(branches.get(0).line().contains("!prof"), "outer loop counts: " + branches.get(0).line());
        Asserts.assertFalse(branches.get(1).line().contains("!prof"), "mixed inner loop entry counts: " + branches.get(1).line());
        Asserts.assertEquals(testNestedSlice(a, 1, a.length - 1), 2 * (a.length - 2));
        Asserts.assertEquals(testNestedSlice(null, 1, 0), 0);
        Asserts.assertEQ((int) WB.getNMethod(nest, false)[3], id);
    }

    private record HeaderBranch(int bci, String line) {}

    private static final Pattern BLOCK_LABEL = Pattern.compile("bci_(\\d+)\\S*:\\s*(?:;.*)?");
    private static final Pattern BLOCK_BRANCH = Pattern.compile(
            "br i1 [^,]+, label %bci_\\d+, label %bci_\\d+(?:,.*)?");

    // The conditional branches from one bytecode block to two other bytecode
    // blocks in the root function, each with the bytecode index named by the
    // last label before it, ordered by that index. Such a label is a bytecode
    // index alone: the blocks of checks carry a suffix, and a loop anchor
    // branches to a block that is no bytecode block.
    private static List<HeaderBranch> headerBranches(String ir, String rootHeader) {
        Asserts.assertTrue(ir.contains(rootHeader), "root function: " + rootHeader);
        List<HeaderBranch> branches = new java.util.ArrayList<>();
        int bci = -1;
        for (String line : ir.substring(ir.indexOf(rootHeader)).lines().toList()) {
            Matcher label = BLOCK_LABEL.matcher(line);
            if (label.matches()) {
                bci = Integer.parseInt(label.group(1));
            } else if (BLOCK_BRANCH.matcher(line.stripLeading()).matches()) {
                Asserts.assertTrue(bci >= 0, "branch inside a bytecode block: " + line);
                branches.add(new HeaderBranch(bci, line.strip()));
            }
            if (line.startsWith("}")) {
                break;
            }
        }
        branches.sort(Comparator.comparingInt(HeaderBranch::bci));
        return branches;
    }

    // The branch weights of a loop header branch: the exit side is the target
    // with the larger bytecode index, the body side the other one.
    private static long[] exitWeights(String ir, String branch) {
        Matcher targets = Pattern.compile("label %bci_(\\d+)\\S*, label %bci_(\\d+)").matcher(branch);
        Asserts.assertTrue(targets.find(), "bytecode targets: " + branch);
        Matcher weights = Pattern.compile("!prof !(\\d+)").matcher(branch);
        Asserts.assertTrue(weights.find(), "exit branch weights: " + branch);
        Matcher node = Pattern.compile("(?m)^!" + weights.group(1)
                + " = !\\{!\"branch_weights\", i32 (\\d+), i32 (\\d+)\\}$").matcher(ir);
        Asserts.assertTrue(node.find(), "exit branch weights: " + branch);
        long first = Long.parseLong(node.group(1));
        long second = Long.parseLong(node.group(2));
        boolean exitFirst = Long.parseLong(targets.group(1)) > Long.parseLong(targets.group(2));
        return exitFirst ? new long[] {first, second} : new long[] {second, first};
    }

    private static int reference(int[] a, int end, int offset) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            effects++;
            sum += a[3 * i + offset];
        }
        return sum;
    }

    private static String input(Method method, boolean osr) throws Exception {
        String stem = method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName();
        try (var files = Files.list(Path.of(System.getProperty("user.dir")))) {
            for (Path path : files.filter(p -> p.getFileName().toString().startsWith(stem + "_")
                    && p.toString().endsWith(".ll") && !p.toString().endsWith("_optimized.ll"))
                    .sorted(Comparator.reverseOrder()).toList()) {
                String text = Files.readString(path);
                if (text.lines().anyMatch(line -> line.startsWith("define ")
                        && line.contains(stem + "(") && line.contains(".root")
                        && line.contains("__jeandle_osr") == osr)) {
                    return text;
                }
            }
        }
        throw new AssertionError("missing target input: " + method.getName() + " osr=" + osr);
    }

    private static long entryProfile(Method method, boolean osr, String ir, boolean expected) {
        String stem = method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName();
        String header = ir.lines().filter(line -> line.startsWith("define ")
                && line.contains(stem + "(") && line.contains(".root")
                && line.contains("__jeandle_osr") == osr).findFirst().orElseThrow();
        Matcher reference = Pattern.compile("!prof !(\\d+)").matcher(header);
        Asserts.assertEquals(reference.find(), expected, "entry profile on " + method.getName() + " osr=" + osr);
        if (expected) {
            Matcher count = Pattern.compile("(?m)^!" + reference.group(1)
                    + " = !\\{!\"function_entry_count\", i64 (\\d+)\\}$").matcher(ir);
            Asserts.assertTrue(count.find(), "real entry-count node referenced by target root");
            long value = Long.parseLong(count.group(1));
            Asserts.assertTrue(value > 1 && value < COUNT_LIMIT, "observed unsaturated entry count: " + value);
            return value;
        }
        return 0;
    }

    private static void checkCountLimits(Method method) throws Exception {
        long threshold = WB.getIntxVMFlag("Tier4MinInvocationThreshold");
        for (int count : new int[] {COUNT_LIMIT - 1, COUNT_LIMIT, COUNT_LIMIT + 1, Integer.MAX_VALUE}) {
            WB.deoptimizeMethod(method);
            // markMethodProfiled seeds the MDO invocation counter from this flag.
            try {
                WB.setIntxVMFlag("Tier4MinInvocationThreshold", count);
                WB.markMethodProfiled(method);
            } finally {
                WB.setIntxVMFlag("Tier4MinInvocationThreshold", threshold);
            }
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "compile with count " + count);
            boolean expected = count < COUNT_LIMIT;
            long actual = entryProfile(method, false, input(method, false), expected);
            Asserts.assertEquals(actual, expected ? (long) count : 0L, "entry metadata for count " + count);
        }
    }

    private static void checkCase(int[] a, int end, int offset) {
        effects = 0;
        int expected = 0;
        Class<?> failure = null;
        try {
            expected = reference(a, end, offset);
        } catch (RuntimeException exception) {
            failure = exception.getClass();
        }
        int expectedEffects = effects;
        effects = 0;
        try {
            int actual = testHot(a, end, offset);
            Asserts.assertNull(failure, "expected exception");
            Asserts.assertEquals(actual, expected, "array result beyond training distribution");
        } catch (RuntimeException exception) {
            Asserts.assertEquals(exception.getClass(), failure, "exception type");
        }
        Asserts.assertEquals(effects, expectedEffects, "effects before return or exception");
    }

    public static void main(String[] args) throws Exception {
        boolean profile = Boolean.parseBoolean(args[0]);
        Method cold = TestFunctionEntryProfile.class.getDeclaredMethod("testCold", int.class);
        WB.enqueueMethodForCompilation(cold, 4);
        Asserts.assertTrue(WB.isMethodCompiled(cold), "cold ordinary target compiled");
        String coldInput = input(cold, false);
        entryProfile(cold, false, coldInput, false);
        if (profile) {
            checkCountLimits(cold);
            checkTrainingChange();
            checkLateExit();
            checkNestedLateExit();
            checkNestedTrainingChange();
        }
        Asserts.assertEquals(testCold(7), 22);

        int[] a = new int[256];
        for (int i = 0; i < a.length; i++) a[i] = i * 37 + 11;
        Method hot = TestFunctionEntryProfile.class.getDeclaredMethod("testHot", int[].class, int.class, int.class);
        for (int i = 0; i < 20000; i++) {
            int offset = i & 1;
            Asserts.assertEquals(testHot(a, 2, offset), a[offset] + a[3 + offset]);
        }
        WB.enqueueMethodForCompilation(hot, 4);
        Asserts.assertTrue(WB.isMethodCompiled(hot), "profiled ordinary target compiled");
        String hotInput = input(hot, false);
        checkCase(a, 82, 1);
        Asserts.assertTrue(WB.isMethodCompiled(hot), "larger trip input executes the installed target");
        checkCase(null, 0, Integer.MAX_VALUE);
        checkCase(a, -3, 1);
        checkCase(a, 100, 1);
        checkCase(a, 2, Integer.MAX_VALUE);
        checkCase(null, 2, 1);

        Method osr = TestFunctionEntryProfile.class.getDeclaredMethod("testOsr", int[].class, int.class);
        int[] ring = {1, 2, 3, 4, 5, 6, 7, 8};
        effects = 0;
        Asserts.assertEquals(testOsr(ring, 200000), 900000);
        Asserts.assertEquals(effects, 200000);
        Asserts.assertTrue(WB.isMethodCompiled(osr, true), "OSR installed during the live first invocation");
        int osrBci = WB.getMethodEntryBci(osr);
        Asserts.assertTrue(osrBci >= 0, "observed OSR entry BCI");
        for (int i = 0; i < 20000; i++) Asserts.assertEquals(testOsr(ring, 2), 3);
        WB.enqueueMethodForCompilation(osr, 4);
        Asserts.assertTrue(WB.isMethodCompiled(osr), "ordinary entry of the trained OSR target compiled");
        String osrNormalInput = input(osr, false);
        WB.deoptimizeMethod(osr, true);
        WB.enqueueMethodForCompilation(osr, 4, osrBci);
        Asserts.assertTrue(WB.isMethodCompiled(osr, true), "OSR recompiled after ordinary invocation training");
        entryProfile(osr, true, input(osr, true), false);

        entryProfile(osr, false, osrNormalInput, profile);
        entryProfile(hot, false, hotInput, profile);
        System.out.println("FUNCTION_ENTRY_PROFILE_EXECUTED " + profile);
    }
}
