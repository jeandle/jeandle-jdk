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
 * @summary Short-profile descending loops have unchecked bodies and preserve checked failure state
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseOnStackReplacement -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestShortDescendingChecks::test*
 *      compiler.jeandle.checks.TestShortDescendingChecks
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestShortDescendingChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static int effects;
    private static int partial;

    public static int testDescending(int[] a, int end, int offset) {
        int sum = 0;
        for (int i = 0; i > end; i -= 2) sum += a[i + offset];
        return sum;
    }

    public static int testEffects(int[] a, int end, int offset) {
        int sum = 0;
        for (int i = 0; i > end; i -= 2) {
            effects++;
            sum += a[i + offset];
            partial = sum;
        }
        return sum;
    }

    private static Method compile(String name) throws Exception {
        Method method = TestShortDescendingChecks.class.getDeclaredMethod(
                name, int[].class, int.class, int.class);
        if (!WB.isMethodCompiled(method)) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "enqueue " + name);
        }
        Asserts.assertTrue(WB.isMethodCompiled(method), "ordinary Jeandle target " + name);
        return method;
    }

    private static void failure(int[] a, int end, int offset,
                                Class<? extends Throwable> exception,
                                int expectedEffects, int expectedPartial) throws Exception {
        compile("testEffects");
        effects = partial = 0;
        try {
            testEffects(a, end, offset);
            throw new AssertionError("missing " + exception.getName());
        } catch (RuntimeException caught) {
            Asserts.assertTrue(exception.isInstance(caught), caught.toString());
            Asserts.assertEquals(effects, expectedEffects, "effects before failing access");
            Asserts.assertEquals(partial, expectedPartial, "completed accesses before failure");
        }
    }

    public static void main(String[] args) throws Exception {
        int[] shortArray = new int[16];
        for (int i = 0; i < shortArray.length; i++) shortArray[i] = i;
        for (int i = 0; i < 20000; i++) {
            Asserts.assertEquals(testDescending(shortArray, -16, 15), 64);
            testEffects(shortArray, -16, 15);
        }
        Method descending = compile("testDescending");
        Method withEffects = compile("testEffects");
        Asserts.assertEquals(testDescending(shortArray, -16, 15), 64);
        Asserts.assertEquals(testDescending(shortArray, -15, 14), 56);
        int[] longArray = new int[4096];
        for (int i = 0; i < longArray.length; i++) longArray[i] = 1;
        Asserts.assertEquals(testDescending(longArray, -4096, 4095), 2048);
        effects = partial = 0;
        Asserts.assertEquals(testEffects(shortArray, -16, 15), 64);
        Asserts.assertEquals(effects, 8);
        Asserts.assertEquals(partial, 64);
        CheckLoopShape.assertVersioned(descending);
        CheckLoopShape.assertVersioned(withEffects);
        Asserts.assertEquals(testDescending(null, 0, 0), 0);
        failure(shortArray, -18, 15, ArrayIndexOutOfBoundsException.class, 9, 64);
        failure(shortArray, Integer.MIN_VALUE, 15, ArrayIndexOutOfBoundsException.class, 9, 64);
        failure(shortArray, -16, Integer.MAX_VALUE, ArrayIndexOutOfBoundsException.class, 1, 0);
        failure(null, -16, 15, NullPointerException.class, 1, 0);
        System.out.println("SHORT_DESCENDING_EXECUTED short=8 long=2048 fallback=partial bounds/null");
    }
}
