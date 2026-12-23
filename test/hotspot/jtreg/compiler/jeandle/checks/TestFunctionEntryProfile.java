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
        String root = ir.substring(ir.indexOf("_testSlice([III)I."));
        String branch = root.lines().filter(line -> line.stripLeading().startsWith("br i1 ")
                && line.contains("label %bci_") && !line.contains("check")).findFirst().orElseThrow();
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

    public static int testFirstTrip(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) sum += a[i];
        return sum;
    }

    // Both conditions are forward exits from the loop header.  During a long
    // first invocation compilation can happen before either exit is observed,
    // but the exit must not be pruned as an unstable-if path.
    public static int testForwardExits(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < a.length && i < end; i++) sum += a[i];
        return sum;
    }

    public static int testLatch(int[] a, int end) {
        int sum = 0;
        int i = 0;
        do {
            if ((i & 1) == 0) sum += a[i];
        } while (++i < end);
        return sum;
    }

    private static void checkFirstTrip() throws Exception {
        Method method = TestFunctionEntryProfile.class.getDeclaredMethod("testFirstTrip", int[].class, int.class);
        int[] a = new int[65536];
        java.util.Arrays.fill(a, 1);
        Method latch = TestFunctionEntryProfile.class.getDeclaredMethod("testLatch", int[].class, int.class);
        Asserts.assertEquals(testLatch(a, a.length), a.length / 2);
        Asserts.assertTrue(WB.isMethodCompiled(latch, true), "first invocation reached OSR");
        Asserts.assertTrue(WB.isMethodCompiled(latch), "ordinary entry compiled before latch exit");
        int latchId = (int) WB.getNMethod(latch, false)[3];
        Asserts.assertEquals(testLatch(a, 4096), 2048);
        Asserts.assertEquals(WB.getMethodTrapCount(latch, "unstable_if"), 0, "normal latch exit");
        Asserts.assertEQ((int) WB.getNMethod(latch, false)[3], latchId);

        Asserts.assertEquals(testFirstTrip(a, a.length), a.length);
        Asserts.assertTrue(WB.isMethodCompiled(method, true), "OSR during first invocation");
        Asserts.assertTrue(WB.isMethodCompiled(method), "normal entry compiled before first exit");
        int id = (int) WB.getNMethod(method, false)[3];
        String ir = input(method, false);
        Asserts.assertTrue(ir.startsWith("; jeandle compile_id=" + id + " entry_bci=-1 "));
        Asserts.assertEquals(entryProfile(method, false, ir, true), 1L);
        entryProfile(method, true, input(method, true), false);
        String root = ir.substring(ir.indexOf("_testFirstTrip([II)I."));
        String branch = root.lines().filter(line -> line.stripLeading().startsWith("br i1 ")
                && line.contains("label %bci_") && !line.contains("check")).findFirst().orElseThrow();
        Asserts.assertTrue(branch.contains("!prof") && !branch.contains("unstable_if"), branch);
        Asserts.assertEquals(testFirstTrip(a, 4096), 4096);
        Asserts.assertEquals(testFirstTrip(null, 0), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(method, "unstable_if"), 0);
        Asserts.assertEQ((int) WB.getNMethod(method, false)[3], id);

        Method exits = TestFunctionEntryProfile.class.getDeclaredMethod(
                "testForwardExits", int[].class, int.class);
        Asserts.assertEquals(testForwardExits(a, a.length), a.length);
        Asserts.assertTrue(WB.isMethodCompiled(exits, true),
                "OSR during first invocation with two forward exits");
        Asserts.assertTrue(WB.isMethodCompiled(exits),
                "ordinary entry compiled with two forward exits");
        int exitsId = (int) WB.getNMethod(exits, false)[3];
        Asserts.assertEquals(testForwardExits(a, 4096), 4096);
        Asserts.assertEquals(WB.getMethodTrapCount(exits, "unstable_if"), 0,
                "forward loop exits are not unstable-if pruned");
        Asserts.assertEQ((int) WB.getNMethod(exits, false)[3], exitsId);
    }

    public static int testOsr(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            effects++;
            sum += a[i & 7];
        }
        return sum;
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
            Asserts.assertTrue(value > 0 && value < COUNT_LIMIT, "observed unsaturated entry count: " + value);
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
            checkFirstTrip();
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
        // The first normal entry can survive its first loop exit. Retire it
        // explicitly so subsequent calls train the interpreter entry counter.
        WB.deoptimizeMethod(osr);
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
