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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, 5th Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Keep object array loads and comparisons scalar in Jeandle compiled loops
 * @requires vm.bits == "64"
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -Xmx512m -XX:+UseCompressedOops
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopVectorization::count*
 *      compiler.jeandle.checks.TestOopVectorization 3
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -Xmx512m -XX:-UseCompressedOops
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopVectorization::count*
 *      compiler.jeandle.checks.TestOopVectorization 1
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;

public class TestOopVectorization {
    static int countNull(Object[] a) {
        int count = 0;
        for (int i = 0; i < a.length; i++) {
            count += a[i] == null ? 1 : 0;
        }
        return count;
    }

    static int countEqual(Object[] a, Object needle) {
        int count = 0;
        for (int i = 0; i < a.length; i++) {
            count += a[i] == needle ? 1 : 0;
        }
        return count;
    }

    static int countPairs(Object[] a) {
        int count = 0;
        for (int i = 0; i < (a.length & ~1); i += 2) {
            count += a[i] == a[i + 1] ? 1 : 0;
        }
        return count;
    }

    private static void check(int n) {
        Object x = new Object();
        Object[] values = {null, null, x, x, null, x, new Object(), x};
        Object[] a = new Object[n];
        int nulls = 0, equal = 0, pairs = 0;
        for (int i = 0; i < n; i++) {
            a[i] = values[i % values.length];
            if (a[i] == null) nulls++;
            if (a[i] == x) equal++;
            if (i % 2 == 1 && a[i] == a[i - 1]) pairs++;
        }
        Asserts.assertEquals(countNull(a), nulls);
        Asserts.assertEquals(countEqual(a, x), equal);
        Asserts.assertEquals(countPairs(a), pairs);
    }

    public static void main(String[] args) throws Exception {
        check(4099);
        Method[] methods = {
            TestOopVectorization.class.getDeclaredMethod("countNull", Object[].class),
            TestOopVectorization.class.getDeclaredMethod("countEqual", Object[].class, Object.class),
            TestOopVectorization.class.getDeclaredMethod("countPairs", Object[].class)
        };
        int[] ids = new int[methods.length];
        for (int i = 0; i < methods.length; i++) {
            ids[i] = CheckLoopShape.jeandleCompileId(methods[i]);
        }
        for (int n : new int[] {0, 1, 2, 7, 16, 17, 999, 1000, 1001, 4099}) {
            check(n);
        }
        Pattern vectorOop = Pattern.compile("<(?:vscale x )?[0-9]+ x ptr addrspace\\([13]\\)>");
        for (int i = 0; i < methods.length; i++) {
            Method method = methods[i];
            Asserts.assertEquals(CheckLoopShape.jeandleCompileId(method), ids[i], method.toString());
            String ir = CheckLoopShape.ordinaryRoot(method);
            Asserts.assertTrue(ir.contains("load atomic ptr addrspace(" + args[0] +
                    "), ptr addrspace(1) %array_element_address"), method.toString());
            Asserts.assertFalse(vectorOop.matcher(ir).find(), method.toString());
        }
    }
}
