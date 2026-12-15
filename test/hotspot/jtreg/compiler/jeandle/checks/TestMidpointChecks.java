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
 * @summary Guarded midpoint range proofs preserve modular arithmetic and array exceptions
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-OmitStackTraceInFastThrow
 *      -XX:+UseSerialGC -XX:LoopStripMiningIter=0 -XX:-UseOnStackReplacement
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestMidpointChecks::test*
 *      compiler.jeandle.checks.TestMidpointChecks
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-OmitStackTraceInFastThrow -XX:-JeandleDoPEA
 *      -XX:+UseSerialGC -XX:LoopStripMiningIter=0 -XX:-UseOnStackReplacement
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestMidpointChecks::test*
 *      compiler.jeandle.checks.TestMidpointChecks
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.whitebox.WhiteBox;

public class TestMidpointChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final int SKIP = Integer.MIN_VALUE;

    public static int testSingle(int[] array, int low, int high) {
        if (low < 0 || high < low) return SKIP;
        if (high >= array.length) return SKIP;
        return array[(low + high) >>> 1];
    }

    public static int testDifference(int[] array, int low, int high) {
        if (low < 0 || high < low) return SKIP;
        if (high >= array.length) return SKIP;
        return array[low + ((high - low) >>> 1)];
    }

    public static int testExclusive(int[] array, int low, int high) {
        if (low < 0 || low >= high || high > array.length) return SKIP;
        return array[(low + high) >>> 1];
    }

    public static int testBinary(int[] array, int key) {
        int low = 0;
        int high = array.length - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int value = array[middle];
            if (value < key) low = middle + 1;
            else if (value > key) high = middle - 1;
            else return middle;
        }
        return -(low + 1);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static Object[] announce(Method method, String phase) {
        Object[] code = WB.getNMethod(method, false);
        check(code != null && WB.isMethodCompiled(method), "ordinary " + method);
        check(WB.getMethodCompilationLevel(method) == 4, "level " + method);
        System.out.println("MIDPOINT_PROOF_" + phase + " method=" + method.getName()
                + " compile_id=" + code[3] + " entry=" + code[4]
                + " traps=" + WB.getMethodTrapCount(method));
        return new Object[] {code[3], code[4], WB.getMethodTrapCount(method)};
    }

    private static void assertGuardedBoundsEliminated(Method method) throws Exception {
        FileCheck input = new FileCheck(System.getProperty("user.dir"), method, false);
        input.selectFunction("^define .*\\.root");
        input.checkPattern("icmp ult i32");
        input.checkPattern("i32 -26");
        FileCheck result = new FileCheck(System.getProperty("user.dir"), method, true);
        result.selectFunction("^define .*\\.root");
        // Both direct range failure and widened predicate recovery must vanish.
        // The sole remaining deoptimization request is the necessary null check.
        result.checkPatternAnywhere("@__llvm_deoptimize, i32 1, i32 0, i32 -10,");
        result.checkNotPattern("@__llvm_deoptimize, i32 1, i32 0, i32 (?!-10,)");
        result.checkNotPattern("@llvm\\.experimental\\.deoptimize\\.");
        result.checkPattern("getelementptr.*i32");
        result.checkPattern("load atomic i32");
    }

    public static void main(String[] args) throws Exception {
        int[] lengths = {0, 1, 2, 3, 7, 16, 31, 64, 1009};
        int[][] arrays = new int[lengths.length][];
        for (int k = 0; k < lengths.length; ++k) {
            arrays[k] = new int[lengths[k]];
            for (int i = 0; i < lengths[k]; ++i) arrays[k][i] = i * 37 + 11;
        }
        boolean useCompiler = WB.getBooleanVMFlag("UseCompiler");
        WB.setBooleanVMFlag("UseCompiler", false);
        try {
            for (int i = 0; i < 20000; ++i) {
                int[] a = arrays[i % arrays.length];
                int low = i % (a.length + 2) - 1;
                int high = a.length - 1;
                testSingle(a, low, high);
                testDifference(a, low, high);
                testExclusive(a, low, a.length + (i & 1));
                testBinary(a, i % (37 * 1010));
            }
        } finally {
            WB.setBooleanVMFlag("UseCompiler", useCompiler);
        }
        Method[] methods = {
            TestMidpointChecks.class.getDeclaredMethod("testSingle", int[].class, int.class, int.class),
            TestMidpointChecks.class.getDeclaredMethod("testDifference", int[].class, int.class, int.class),
            TestMidpointChecks.class.getDeclaredMethod("testBinary", int[].class, int.class),
            TestMidpointChecks.class.getDeclaredMethod("testExclusive", int[].class, int.class, int.class)
        };
        Object[][] initial = new Object[methods.length][];
        for (int i = 0; i < methods.length; ++i) {
            check(WB.enqueueMethodForCompilation(methods[i], 4), "enqueue " + methods[i]);
            initial[i] = announce(methods[i], "BEGIN");
        }
        int cases = 0;
        for (int[] a : arrays) {
            int[] endpoints = {Integer.MIN_VALUE, -1, 0, 1, a.length / 2,
                               a.length - 1, a.length, Integer.MAX_VALUE};
            for (int low : endpoints) for (int high : endpoints) {
                int expected = low < 0 || high < low || high >= a.length ? SKIP
                        : a[(int) (((long) low + high) / 2)];
                check(testSingle(a, low, high) == expected, "single " + a.length);
                check(testDifference(a, low, high) == expected, "difference " + a.length);
                int exclusive = low < 0 || low >= high || high > a.length ? SKIP
                        : a[(int) (((long) low + high) / 2)];
                check(testExclusive(a, low, high) == exclusive, "exclusive " + a.length);
                ++cases;
            }
            for (int key : new int[] {Integer.MIN_VALUE, -1, 0, 11, 12, 48,
                                     a.length * 37 + 10, Integer.MAX_VALUE}) {
                int at = 0;
                while (at < a.length && a[at] < key) ++at;
                int expected = at < a.length && a[at] == key ? at : -(at + 1);
                check(testBinary(a, key) == expected, "binary " + a.length);
                ++cases;
            }
        }
        for (int i = 0; i < methods.length; ++i) {
            Object[] end = announce(methods[i], "END");
            check(java.util.Arrays.equals(initial[i], end), "unstable installation " + methods[i]);
        }
        assertGuardedBoundsEliminated(methods[0]);
        assertGuardedBoundsEliminated(methods[1]);
        assertGuardedBoundsEliminated(methods[3]);
        check(testExclusive(null, 1, 1) == SKIP, "empty interval");
        check(testSingle(null, -1, 1) == SKIP, "unused null");
        check(testDifference(null, 2, 1) == SKIP, "unused difference null");
        try { testSingle(null, 0, 0); throw new AssertionError("missing single null"); }
        catch (NullPointerException expected) { }
        try { testBinary(null, 0); throw new AssertionError("missing binary null"); }
        catch (NullPointerException expected) { }
        System.out.println("MIDPOINT_PROOF_SEMANTICS_PASS cases=" + cases);
    }
}
