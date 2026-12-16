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
 * @summary Check each batch against its own row length and preserve ordered failures
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=1000 -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestArrayRowBounds::sumRows
 *      compiler.jeandle.checks.TestArrayRowBounds
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.Arrays;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestArrayRowBounds {
    private static int sumRows(int[][] rows, int count, int width) {
        int sum = 0;
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < width; j++) {
                sum += rows[i][j];
            }
        }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        int[][] rows = {new int[2049], new int[2017], new int[2016]};
        Arrays.fill(rows[0], 3);
        Arrays.fill(rows[1], 5);
        Arrays.fill(rows[2], 7);
        for (int i = 0; i < 3000; i++) {
            int width = 32 + (i & 31);
            Asserts.assertEquals(sumRows(rows, 3, width), width * 15);
        }

        Method method = TestArrayRowBounds.class.getDeclaredMethod("sumRows", int[][].class, int.class, int.class);
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertEquals(wb.getNMethod(method, false)[5], "jeandle");
        CheckLoopShape.assertVersioned(method);
        for (int width : new int[] {1, 999, 1000, 1001, 2001, 2016}) {
            Asserts.assertEquals(sumRows(rows, 3, width), width * 15);
        }

        rows[2] = null;
        // The second row fails in its third batch before the null row is visited.
        try {
            sumRows(rows, 3, 2018);
            throw new AssertionError("missing short row failure");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "sumRows");
        }
        Asserts.assertEquals(sumRows(rows, 3, 0), 0);
        Asserts.assertEquals(sumRows(null, 0, 10), 0);
        try {
            sumRows(rows, 3, 1);
            throw new AssertionError("missing null row failure");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "sumRows");
        }
    }
}
