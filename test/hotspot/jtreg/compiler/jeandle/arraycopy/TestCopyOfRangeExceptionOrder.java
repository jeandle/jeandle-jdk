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
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xmx64m -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=3000
 *      -XX:+OmitStackTraceInFastThrow -XX:-StackTraceInThrowable
 *      -XX:CompileCommand=compileonly,compiler.jeandle.arraycopy.TestCopyOfRangeExceptionOrder::copy* -XX:+JeandleDumpIR
 *      compiler.jeandle.arraycopy.TestCopyOfRangeExceptionOrder
 */
package compiler.jeandle.arraycopy;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.util.Arrays;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestCopyOfRangeExceptionOrder {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    // Each failing guard can disable the intrinsic at its own call site.
    static Object[] copyReversed(Object[] a, int from, int to, Class<? extends Object[]> type) {
        return Arrays.copyOfRange(a, from, to, type);
    }

    static Object[] copyOversized(Object[] a, int size) {
        return Arrays.copyOfRange(a, 0, size, Object[].class);
    }

    static Object[] copyWrapped(Object[] a, int from) {
        return Arrays.copyOfRange(a, from, 0, Object[].class);
    }

    static Object[] copyNegative(Object[] a, int size) {
        return Arrays.copyOf(a, size, Object[].class);
    }

    private static int intrinsicTraps(Method m) {
        return WB.getMethodTrapCount(m, "intrinsic")
                + WB.getMethodTrapCount(m, "intrinsic_or_type_checked_inlining");
    }

    private static int sourceTraps(Method m) {
        // Widening can merge the source guard into the preceding type check.
        // The original type is non-null, so this records a predicate failure.
        return intrinsicTraps(m) + WB.getMethodTrapCount(m, "predicate")
                + WB.getMethodTrapCount(m, "profile_predicate");
    }

    private static Method compiled(String name, Class<?>... types) throws Exception {
        Method m = TestCopyOfRangeExceptionOrder.class.getDeclaredMethod(name, types);
        Asserts.assertTrue(WB.isMethodCompiled(m), "ordinary target compiled: " + name);
        Object[] code = WB.getNMethod(m, false);
        Asserts.assertEquals(code[5], "jeandle");
        FileCheck input = new FileCheck(System.getProperty("user.dir"), m, false);
        input.selectFunction("^define .*TestCopyOfRangeExceptionOrder_" + name);
        input.check("copyof_bailout");
        Asserts.assertEquals(intrinsicTraps(m), 0, name);
        System.out.println(name + " compile_id=" + code[3]);
        return m;
    }

    public static void main(String[] args) throws Exception {
        Object[] a = new Object[5];
        for (int i = 0; i < 50_000; i++) {
            boolean missing = i % 3 == 0;
            try {
                Object[] result = copyReversed(a, 1, 3, missing ? null : Object[].class);
                Asserts.assertFalse(missing);
                Asserts.assertEquals(result.length, 2);
            } catch (NullPointerException e) {
                Asserts.assertTrue(missing);
            }
            Asserts.assertEquals(copyOversized(a, 2).length, 2);
            Asserts.assertEquals(copyWrapped(a, 0).length, 0);
            Asserts.assertEquals(copyNegative(a, 2).length, 2);
        }
        Method reversed = compiled("copyReversed", Object[].class, int.class, int.class, Class.class);
        Object id = WB.getNMethod(reversed, false)[3];
        int deopts = WB.getDeoptCount();
        try {
            copyReversed(a, 1, 3, null);
            throw new AssertionError("Null type accepted");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(WB.getDeoptCount(), deopts, "hot type check throws directly");
            Asserts.assertEquals(WB.getNMethod(reversed, false)[3], id);
        }
        try {
            copyReversed(a, 2, 1, null);
            throw new AssertionError("Reversed range accepted");
        } catch (IllegalArgumentException expected) {
            Asserts.assertEquals(intrinsicTraps(reversed), 1);
        }
        Method oversized = compiled("copyOversized", Object[].class, int.class);
        int before = sourceTraps(oversized);
        try {
            copyOversized(null, Integer.MAX_VALUE);
            throw new AssertionError("Oversized allocation accepted");
        } catch (OutOfMemoryError expected) {
            Asserts.assertEquals(sourceTraps(oversized) - before, 1);
        }
        Method wrapped = compiled("copyWrapped", Object[].class, int.class);
        try {
            copyWrapped(null, Integer.MIN_VALUE);
            throw new AssertionError("Wrapped negative range accepted");
        } catch (IllegalArgumentException expected) {
            Asserts.assertEquals(intrinsicTraps(wrapped), 1);
        }
        Method negative = compiled("copyNegative", Object[].class, int.class);
        try {
            copyNegative(null, -1);
            throw new AssertionError("Negative length accepted");
        } catch (NegativeArraySizeException expected) {
            Asserts.assertEquals(intrinsicTraps(negative), 1);
        }
    }
}
