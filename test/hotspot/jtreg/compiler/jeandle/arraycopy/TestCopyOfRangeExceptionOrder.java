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
 *
 */

/*
 * @test
 * @summary A hot null check must not precede the length check in Arrays.copyOfRange
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xmx64m -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=3000
 *      -XX:+OmitStackTraceInFastThrow -XX:-StackTraceInThrowable
 *      -XX:CompileCommand=compileonly,compiler.jeandle.arraycopy.TestCopyOfRangeExceptionOrder::copy
 *      compiler.jeandle.arraycopy.TestCopyOfRangeExceptionOrder
 */
package compiler.jeandle.arraycopy;

import java.util.Arrays;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestCopyOfRangeExceptionOrder {
    static Object[] copy(Object[] a, int from, int to, Class<? extends Object[]> type) {
        return Arrays.copyOfRange(a, from, to, type);
    }

    public static void main(String[] args) throws Exception {
        Object[] a = new Object[5];
        for (int i = 0; i < 50_000; i++) {
            boolean missing = i % 3 == 0;
            try {
                Object[] result = copy(missing ? null : a, 1, 3, Object[].class);
                Asserts.assertFalse(missing);
                Asserts.assertEquals(result.length, 2);
            } catch (NullPointerException e) {
                Asserts.assertTrue(missing);
            }
        }
        var method = TestCopyOfRangeExceptionOrder.class.getDeclaredMethod(
                "copy", Object[].class, int.class, int.class, Class.class);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method));
        try {
            copy(null, 0, Integer.MAX_VALUE, Object[].class);
            throw new AssertionError("Oversized allocation accepted");
        } catch (OutOfMemoryError expected) {
            // Allocation precedes the first access to the original array.
        }
        try {
            copy(null, 2, 1, Object[].class);
            throw new AssertionError("Reversed range accepted");
        } catch (IllegalArgumentException expected) {
            // The range is checked before the original array is accessed.
        }
    }
}
