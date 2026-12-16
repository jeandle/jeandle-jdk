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
 * @summary An invariant array cast guards the array length and respects Java exception order
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:-UseOnStackReplacement -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:-OmitStackTraceInFastThrow -XX:CompileThreshold=500
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestInvariantArrayCast::test*
 *      compiler.jeandle.checks.TestInvariantArrayCast
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestInvariantArrayCast {
    static int effects;
    static int partial;
    static final WhiteBox WB = WhiteBox.getWhiteBox();

    static long testCast(Object a, int n) {
        long sum = 0;
        for (int i = 0; i < n; ++i) sum += ((int[]) a)[i];
        return sum;
    }

    static int testEffects(Object a, int n) {
        int sum = 0;
        for (int i = 0; i < n; ++i) {
            ++effects;
            sum += ((int[]) a)[i];
            partial = sum;
        }
        return sum;
    }

    static Method compiled(String name) throws Exception {
        Method m = TestInvariantArrayCast.class.getDeclaredMethod(name, Object.class, int.class);
        if (!WB.isMethodCompiled(m)) Asserts.assertTrue(WB.enqueueMethodForCompilation(m, 4));
        Asserts.assertTrue(WB.isMethodCompiled(m), name);
        return m;
    }

    static void failure(Object value, Class<? extends RuntimeException> expected, int count) throws Exception {
        compiled("testEffects");
        effects = partial = 0;
        try {
            testEffects(value, 4);
            throw new AssertionError("missing " + expected);
        } catch (RuntimeException e) {
            Asserts.assertEquals(e.getClass(), expected);
            Asserts.assertEquals(e.getStackTrace()[0].getMethodName(), "testEffects");
            Asserts.assertEquals(effects, count);
            Asserts.assertEquals(partial, count == 3 ? 8 : 0);
        }
    }

    public static void main(String[] args) throws Exception {
        int[] a = new int[2021];
        java.util.Arrays.fill(a, 3);
        for (int i = 0; i < 5000; i++) {
            int n = i % (a.length + 1);
            Asserts.assertEquals(testCast(a, n), 3L * n);
            Asserts.assertEquals(testEffects(a, n), 3 * n);
        }
        Method cast = compiled("testCast");
        CheckLoopShape.assertElementLoop(cast);
        String ir = CheckLoopShape.ordinaryRoot(cast);
        Asserts.assertFalse(ir.contains("boundary_check_fail"), "range protection precedes the array loop");
        for (Object o : new Object[] {null, new Object(), new int[0]}) {
            effects = 0;
            Asserts.assertEquals(testCast(o, 0), 0L);
            Asserts.assertEquals(testEffects(o, -1), 0);
            Asserts.assertEquals(effects, 0);
        }
        failure(null, NullPointerException.class, 1);
        failure(new long[1], ClassCastException.class, 1);
        failure(new int[0], ArrayIndexOutOfBoundsException.class, 1);
        failure(new int[] {3, 5}, ArrayIndexOutOfBoundsException.class, 3);
    }
}
