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
 * @summary Native-width square, mask, remainder and correlated index proofs preserve Java behavior
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape compiler.jeandle.fileCheck.FileCheck
 *        jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestResidualCheckProofs::test*
 *      -XX:CompileCommand=compileonly,java.lang.Math::floorMod
 *      -XX:CompileCommand=inline,java.lang.Math::floorMod
 *      compiler.jeandle.checks.TestResidualCheckProofs
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestResidualCheckProofs {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    public static int testSquares(int[] a, int n) {
        if (n < 0 || n > 46340 || a == null || a.length < n * n) return 0;
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i * i];
        return sum;
    }

    public static int testLongSquares(int[] a, int n) {
        if (n < 0 || n > 46340 || a == null || a.length < (long) n * n) return 0;
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[(int) ((long) i * i)];
        return sum;
    }

    // Match the benchmark's implicit null check and mixed-width square exactly.
    public static int testProfiledSquares(int[] a, int n) {
        if (n < 0 || n > 46340 || (long) n * n > a.length) return 0;
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i * i];
        return sum;
    }

    public static int testShortProfiledSquares(int[] a, int n) {
        if (n < 0 || n > 46340 || (long) n * n > a.length) return 0;
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i * i];
        return sum;
    }

    public static int testBoundedStride(int[] a, int limit, int step) {
        if (step < 1 || step > 1024) return -1;
        int end = Math.min(1000000, Math.min(a.length, limit));
        int sum = 0;
        for (int i = 0; i < end; i += step) sum += a[i];
        return sum;
    }

    public static int testCheckedSlice(int[] a, int offset, int n, int step) {
        if (offset < 0 || n < 0 || n > 10000 || step < 1 || step >= 100 || n > a.length - offset) {
            return -1;
        }
        int sum = 0;
        for (int i = 0; i < n; i += step) sum += a[offset + i];
        return sum;
    }

    public static int testUncheckedStride(int[] a, int offset, int n, int step) {
        if (offset < 0 || n < 2 || step < 1 || n > a.length - offset) return -1;
        int sum = 0;
        for (int i = 1; i < n; i += step) {
            a[0]++;
            sum += a[offset + i];
        }
        return sum;
    }

    public static int testCircular(int[] a, int start, int count) {
        if (start < 0 || start >= a.length) return -1;
        int sum = 0;
        int pos = start;
        for (int i = 0; i < count; i++) {
            sum += a[pos];
            pos = pos == a.length - 1 ? 0 : pos + 1;
        }
        return sum;
    }

    public static int testWideEnd(int[] a, long end) {
        int sum = 0;
        for (int i = 0; (long) i < end; i++) sum += a[i];
        return sum;
    }

    public static int testMask(int[] a, int i, int mask) {
        if (mask < 0 || a.length <= mask) return 0;
        return a[i & mask];
    }

    public static int testModulo(int[] a, int i, int divisor) {
        if (i < 0 || divisor <= 0 || a.length < divisor) return 0;
        return a[i % divisor];
    }

    public static int testFloorMod(int[] values, int dividend) {
        if (values.length == 0) return -1;
        return values[Math.floorMod(dividend, values.length)];
    }

    public static int testUnsignedModulo(int[] a, int i, int divisor) {
        if (divisor <= 0 || a.length < divisor) return 0;
        return a[Integer.remainderUnsigned(i, divisor)];
    }

    public static int testRelated(int[] a, int i, int n) {
        if (n < 0 || n > 10000 || i < 0 || i >= n || a.length < n + n) return 0;
        return a[i + i];
    }

    public static int testUncheckedModulo(int[] a, int i, int divisor) {
        return a[i % divisor];
    }

    public static int testCastAfterSquare(int[] a, int i) {
        return a[(int) ((long) i * i)];
    }

    public static int testCastBeforeSquare(int[] a, long i) {
        return a[(int) i * (int) i];
    }

    private static Method compiled(String name, Class<?>... types) throws Exception {
        Method method = TestResidualCheckProofs.class.getDeclaredMethod(name, types);
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "enqueue " + name);
        Asserts.assertTrue(WB.isMethodCompiled(method), "installed ordinary Jeandle target " + name);
        System.out.println("INSTALLED " + name);
        return method;
    }

    private static void assertBoundsEliminated(Method method) throws Exception {
        String directory = System.getProperty("user.dir");
        FileCheck input = new FileCheck(directory, method, false);
        input.selectFunction("^define .*\\.root");
        input.checkPattern("icmp ult i32");
        input.checkPattern("i32 -26");
        FileCheck result = new FileCheck(directory, method, true);
        result.selectFunction("^define .*\\.root");
        // The actual range-failure recovery request is RangeCheck (-26).
        // Check the complete ordinary root, including unrolled and slow paths.
        result.checkNotPattern("@__llvm_deoptimize.*i32 -26");
        result.checkNotPattern("@llvm\\.experimental\\.deoptimize.*i32 -26");
        // Recovery requests can flow through a select or PHI before the call.
        result.checkNotPattern("i32 -26");
        result.checkNotPattern("\\[ -26,");
        CheckLoopShape.assertElementLoop(method);
    }

    private static void expect(Class<? extends Throwable> type, Runnable action) {
        try {
            action.run();
        } catch (Throwable actual) {
            if (type.isInstance(actual)) return;
            throw new AssertionError("expected " + type.getName(), actual);
        }
        throw new AssertionError("missing " + type.getName());
    }

    public static void main(String[] args) throws Exception {
        int[] a = new int[1024];
        for (int i = 0; i < a.length; i++) a[i] = Integer.MAX_VALUE - i * 17;
        boolean useCompiler = WB.getBooleanVMFlag("UseCompiler");
        Asserts.assertTrue(useCompiler, "compiler enabled before training");
        // Keep the real branch profiles interpreted even with mature method counters.
        WB.setBooleanVMFlag("UseCompiler", false);
        try {
            Asserts.assertFalse(WB.getBooleanVMFlag("UseCompiler"), "compiler disabled for training");
            WB.markMethodProfiled(TestResidualCheckProofs.class.getDeclaredMethod(
                    "testProfiledSquares", int[].class, int.class));
            WB.markMethodProfiled(TestResidualCheckProofs.class.getDeclaredMethod(
                    "testShortProfiledSquares", int[].class, int.class));
            for (int repeat = 0; repeat < 20000; repeat++) {
                testProfiledSquares(a, 17);
                testShortProfiledSquares(a, 2);
                testBoundedStride(a, 120, 1 + repeat % 7);
                testCheckedSlice(a, repeat % 32, 120, 1 + repeat % 7);
                testCircular(a, a.length - 8, 16);
                testWideEnd(a, 120L);
                testFloorMod(a, repeat % 2 == 0 ? repeat : -repeat);
            }
            Asserts.assertFalse(WB.isMethodCompiled(TestResidualCheckProofs.class.getDeclaredMethod(
                    "testProfiledSquares", int[].class, int.class)), "normal training is interpreted");
            Asserts.assertFalse(WB.isMethodCompiled(TestResidualCheckProofs.class.getDeclaredMethod(
                    "testShortProfiledSquares", int[].class, int.class)), "short training is interpreted");
        } finally {
            WB.setBooleanVMFlag("UseCompiler", useCompiler);
            Asserts.assertEQ(WB.getBooleanVMFlag("UseCompiler"), Boolean.valueOf(useCompiler),
                    "compiler restored after training");
        }
        Method floorMod = compiled("testFloorMod", int[].class, int.class);
        String floorIR = CheckLoopShape.ordinaryRoot(floorMod);
        Asserts.assertTrue(floorIR.lines().anyMatch(line -> line.contains("load atomic i32")
                && line.contains("%array_element_address")), "compiled element access");
        Asserts.assertFalse(floorIR.contains("i32 -26") || floorIR.contains("[ -26,"),
                "floorMod index has no range trap");
        for (int size : new int[] {1, 3, 17, 1024}) {
            int[] values = java.util.Arrays.copyOf(a, size);
            for (int key : new int[] {Integer.MIN_VALUE, -size, -1, 0, size, Integer.MAX_VALUE}) {
                int index = (int) (((long) key % size + size) % size);
                Asserts.assertEquals(testFloorMod(values, key), values[index]);
            }
        }
        Asserts.assertEquals(testFloorMod(new int[0], -1), -1);
        expect(NullPointerException.class, () -> testFloorMod(null, 0));
        Method profiled = compiled("testProfiledSquares", int[].class, int.class);
        Method shortProfiled = compiled("testShortProfiledSquares", int[].class, int.class);
        // Exercise the compiled residual loop beyond the short training profile.
        for (int n : new int[] {2, 3, 17, 32}) {
            int expected = 0;
            for (int i = 0; i < n; i++) expected += a[i * i];
            Asserts.assertEquals(testProfiledSquares(a, n), expected);
            Asserts.assertEquals(testShortProfiledSquares(a, n), expected);
        }
        Asserts.assertTrue(WB.isMethodCompiled(profiled), "normal profile remains installed");
        Asserts.assertTrue(WB.isMethodCompiled(shortProfiled), "short profile remains installed");
        assertBoundsEliminated(profiled);
        assertBoundsEliminated(shortProfiled);
        Method slice = compiled("testCheckedSlice", int[].class, int.class, int.class, int.class);
        Method circular = compiled("testCircular", int[].class, int.class, int.class);
        for (int n : new int[] {1, 16, a.length - 1}) {
            for (int step : new int[] {1, 3, 99}) {
                int expected = 0;
                for (int i = 0; i < n; i += step) expected += a[1 + i];
                Asserts.assertEquals(testCheckedSlice(a, 1, n, step), expected);
            }
        }
        for (int start : new int[] {0, a.length - 1}) {
            int expected = 0;
            for (int i = 0; i < 3 * a.length; i++) expected += a[(start + i) % a.length];
            Asserts.assertEquals(testCircular(a, start, 3 * a.length), expected);
        }
        Asserts.assertTrue(WB.isMethodCompiled(slice) && WB.isMethodCompiled(circular),
                "ordinary checked slice and circular loops executed");
        assertBoundsEliminated(slice);
        assertBoundsEliminated(circular);
        Asserts.assertEquals(testCheckedSlice(a, a.length, 0, 1), 0);
        Asserts.assertEquals(testCheckedSlice(a, 1, a.length, 1), -1);
        Asserts.assertEquals(testCheckedSlice(a, -1, 5, 1), -1);
        Asserts.assertEquals(testCheckedSlice(a, 0, 5, Integer.MAX_VALUE), -1);
        Asserts.assertEquals(testCircular(a, a.length, 1), -1);

        // A mature short-trip profile peels several accesses before PEA.
        WB.deoptimizeMethod(slice);
        WB.setBooleanVMFlag("UseCompiler", false);
        try {
            WB.markMethodProfiled(slice);
            for (int i = 0; i < 20000; i++) testCheckedSlice(a, i & 15, 16, 1 + (i & 7));
        } finally {
            WB.setBooleanVMFlag("UseCompiler", useCompiler);
        }
        compiled("testCheckedSlice", int[].class, int.class, int.class, int.class);
        Asserts.assertEquals(testCheckedSlice(a, 1, 16, 7), a[1] + a[8] + a[15]);
        Asserts.assertTrue(WB.isMethodCompiled(slice), "short-profile ordinary slice executed");
        assertBoundsEliminated(slice);
        compiled("testUncheckedStride", int[].class, int.class, int.class, int.class);
        int[] sideEffects = new int[16];
        expect(ArrayIndexOutOfBoundsException.class,
                () -> testUncheckedStride(sideEffects, 2, 10, Integer.MAX_VALUE));
        Asserts.assertEquals(sideEffects[0], 2, "writes up to and including the failing iteration");
        Method stride = compiled("testBoundedStride", int[].class, int.class, int.class);
        Method wide = compiled("testWideEnd", int[].class, long.class);
        for (int step : new int[] {1, 3, 7, 1024}) {
            int expected = 0;
            for (int i = 0; i < a.length; i += step) expected += a[i];
            Asserts.assertEquals(testBoundedStride(a, Integer.MAX_VALUE, step), expected);
        }
        Asserts.assertTrue(WB.isMethodCompiled(stride), "bounded stride remains installed");
        assertBoundsEliminated(stride);
        Asserts.assertEquals(testBoundedStride(null, 16, 0), -1);
        Asserts.assertEquals(testWideEnd(a, a.length), java.util.Arrays.stream(a).sum());
        Asserts.assertTrue(WB.isMethodCompiled(wide), "wide end remains installed");
        CheckLoopShape.assertElementLoop(wide);
        expect(ArrayIndexOutOfBoundsException.class, () -> testWideEnd(a, Long.MAX_VALUE));
        Asserts.assertEquals(testWideEnd(null, Long.MIN_VALUE), 0);
        expect(NullPointerException.class, () -> testWideEnd(null, 1));
        Method squares = compiled("testSquares", int[].class, int.class);
        Method longSquares = compiled("testLongSquares", int[].class, int.class);
        compiled("testMask", int[].class, int.class, int.class);
        compiled("testModulo", int[].class, int.class, int.class);
        compiled("testUnsignedModulo", int[].class, int.class, int.class);
        compiled("testRelated", int[].class, int.class, int.class);
        compiled("testUncheckedModulo", int[].class, int.class, int.class);
        compiled("testCastAfterSquare", int[].class, int.class);
        compiled("testCastBeforeSquare", int[].class, long.class);
        for (int repeat = 0; repeat < 100; repeat++) {
            for (int n : new int[] {-1, 0, 1, 2, 17, 32, 33, 46340, 46341,
                                     Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                long reference = 0;
                if (n >= 0 && n <= 46340 && (long) n * n <= a.length) {
                    for (int i = 0; i < n; i++) reference += a[(int) ((long) i * i)];
                }
                Asserts.assertEquals(testSquares(a, n), (int) reference, "square sum and int wrap");
                Asserts.assertEquals(testLongSquares(a, n), (int) reference, "extended square sum");
                Asserts.assertEquals(testProfiledSquares(a, n), (int) reference, "normal micro square sum");
                Asserts.assertEquals(testShortProfiledSquares(a, n), (int) reference, "short micro square sum");
                Asserts.assertEquals(testSquares(null, n), 0, "null seed gate");
                Asserts.assertEquals(testLongSquares(null, n), 0, "long null seed gate");
            }
            for (int i : new int[] {Integer.MIN_VALUE, -17, -1, 0, 1, 127, Integer.MAX_VALUE}) {
                Asserts.assertEquals(testMask(a, i, 127), a[i & 127]);
                Asserts.assertEquals(testModulo(a, i, 127), i < 0 ? 0 : a[i % 127]);
                Asserts.assertEquals(testUnsignedModulo(a, i, 127),
                        a[(int) (Integer.toUnsignedLong(i) % 127L)]);
                Asserts.assertEquals(testRelated(a, i, 32), i >= 0 && i < 32 ? a[2 * i] : 0);
            }
        }
        Asserts.assertTrue(WB.isMethodCompiled(squares), "square execution remains installed");
        Asserts.assertTrue(WB.isMethodCompiled(longSquares), "long square execution remains installed");
        assertBoundsEliminated(squares);
        assertBoundsEliminated(longSquares);
        System.out.println("SEMANTICS checked installed square/mask/modulo/related targets");
        Asserts.assertEquals(testUncheckedModulo(a, Integer.MIN_VALUE, -1), a[0]);
        expect(ArithmeticException.class, () -> testUncheckedModulo(null, 1, 0));
        expect(ArrayIndexOutOfBoundsException.class, () -> testUncheckedModulo(a, -1, 7));
        expect(NullPointerException.class, () -> testUncheckedModulo(null, 1, 7));
        // 65536 squared wraps to zero after narrowing; 46341 squared becomes negative.
        Asserts.assertEquals(testCastAfterSquare(a, 65536), a[0]);
        Asserts.assertEquals(testCastBeforeSquare(a, (1L << 32) + 65536), a[0]);
        expect(ArrayIndexOutOfBoundsException.class, () -> testCastAfterSquare(a, 46341));
        expect(ArrayIndexOutOfBoundsException.class, () -> testCastBeforeSquare(a, 46341));
        Asserts.assertEquals(testModulo(a, 1, 0), 0);
        Asserts.assertEquals(testUnsignedModulo(a, 1, -1), 0);
        Asserts.assertEquals(testMask(a, 1, -1), 0);
        Asserts.assertEquals(testSquares(new int[0], 0), 0);
        Asserts.assertEquals(testProfiledSquares(new int[0], 0), 0);
        Asserts.assertEquals(testShortProfiledSquares(new int[0], 0), 0);
        Asserts.assertEquals(testProfiledSquares(null, -1), 0);
        Asserts.assertEquals(testShortProfiledSquares(null, 46341), 0);
        expect(NullPointerException.class, () -> testProfiledSquares(null, 0));
        expect(NullPointerException.class, () -> testShortProfiledSquares(null, 2));
        System.out.println("SEMANTICS checked division/null/bounds ordering and modular counterexamples");
    }
}
