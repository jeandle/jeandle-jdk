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
 * @summary Preserve conditional casts and exception ordering when hoisting array lengths
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestConditionalArrayLength::length
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestConditionalArrayLength::sumFields
 *      compiler.jeandle.checks.TestConditionalArrayLength
 */
package compiler.jeandle.checks;

import java.util.Arrays;

import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestConditionalArrayLength {
    private int[] values;
    private int[] other;
    private int size;

    private int sumFields() {
        int sum = 0;
        for (int i = 0; i < size; i++) {
            if (values[i] >= 0) sum += other[i];
        }
        return sum;
    }

    private void testFields() throws Exception {
        size = 1026;
        values = new int[size];
        other = new int[size];
        Arrays.fill(other, 1);
        for (int i = 1; i < size; i += 2) values[i] = -1;
        for (int i = 0; i < 2000; i++) {
            Asserts.assertEquals(sumFields(), size / 2);
        }
        var method = TestConditionalArrayLength.class.getDeclaredMethod("sumFields");
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method));
        Arrays.fill(values, -1);
        other = null;
        Asserts.assertEquals(sumFields(), 0);
        values[size - 1] = 0;
        try {
            sumFields();
            throw new AssertionError("selected null array");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "sumFields");
        }
        other = new int[size - 1];
        try {
            sumFields();
            throw new AssertionError("selected out-of-bounds element");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "sumFields");
        }
    }

    static int length(Object obj, int[] flags) {
        if (obj == null) return -1;
        int sum = 0;
        for (int flag : flags) {
            sum += flag == 0 ? 9 : ((int[]) obj).length;
        }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        new TestConditionalArrayLength().testFields();
        Object box = new Object();
        int[] array = new int[7];
        int[] skip = {0, 0, 0};
        int[] mixed = {0, 1, 0};
        for (int i = 0; i < 10000; i++) {
            Asserts.assertEquals(length(box, skip), 27);
            Asserts.assertEquals(length(array, mixed), 25);
        }
        var target = TestConditionalArrayLength.class.getDeclaredMethod("length", Object.class, int[].class);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(target));
        Asserts.assertEquals(length(box, new int[0]), 0);
        Asserts.assertEquals(length(box, skip), 27);
        Asserts.assertEquals(length(null, mixed), -1);
        try {
            length(box, mixed);
            throw new AssertionError("selected non-array passed checkcast");
        } catch (ClassCastException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "length");
        }
    }
}
