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
 * @summary Eliminate reverse-index, scaled-product and null-coalescing checks under their source guards
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestDerivedCheckFacts::test*
 *      compiler.jeandle.checks.TestDerivedCheckFacts
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestDerivedCheckFacts {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    static class Node {
        int value;
        Node(int value) { this.value = value; }
    }

    static int testReverse(int[] a, int i) {
        int n = a.length;
        if (i < 0 || i >= n) return 0;
        return a[n - 1 - i];
    }

    static int testProduct(int[] a, int bits) {
        int n = a.length;
        if (n == 0) return 0;
        int i = (int) (((long) (bits & Integer.MAX_VALUE) * n) >>> 31);
        return a[i];
    }

    static int testPaired(Node x, Node y) {
        if (x == null && y == null) return 0;
        return (x != null ? x : y).value;
    }

    private static FileCheck rootIR(Method m, boolean optimized) throws Exception {
        FileCheck ir = new FileCheck(System.getProperty("user.dir"), m, optimized);
        ir.selectFunction("^define .*TestDerivedCheckFacts_" + m.getName() + ".*\\.root");
        return ir;
    }

    private static void checkRange(Method m) throws Exception {
        FileCheck input = rootIR(m, false);
        input.checkPatternAnywhere("icmp ult i32");
        input.checkPatternAnywhere("boundary_check_fail");
        input.checkPatternAnywhere("i32 -26");
        FileCheck out = rootIR(m, true);
        out.checkNot("boundary_check_fail");
        out.checkNotPattern("(i32 |\\[ )-26[,)]");
        out.checkPatternAnywhere("getelementptr.*i32, ptr addrspace\\(1\\)");
        out.checkPatternAnywhere("load atomic i32");
    }

    private static void expectNull(Method m, Runnable action) {
        try {
            action.run();
            throw new AssertionError("Missing NPE in " + m);
        } catch (NullPointerException expected) {
            StackTraceElement site = expected.getStackTrace()[0];
            Asserts.assertEquals(site.getClassName(), TestDerivedCheckFacts.class.getName());
            Asserts.assertEquals(site.getMethodName(), m.getName());
        }
    }

    public static void main(String[] args) throws Exception {
        int[][] arrays = { {}, {7}, {3, 5, 8}, new int[31] };
        for (int i = 0; i < 31; ++i) arrays[3][i] = 2 * i + 1;
        Node x = new Node(17), y = new Node(29);
        Method reverse = TestDerivedCheckFacts.class.getDeclaredMethod("testReverse", int[].class, int.class);
        Method product = TestDerivedCheckFacts.class.getDeclaredMethod("testProduct", int[].class, int.class);
        Method paired = TestDerivedCheckFacts.class.getDeclaredMethod("testPaired", Node.class, Node.class);
        Method[] methods = {reverse, product, paired};

        // Exercise both successors of every source guard before compiling.
        for (int i = 0; i < 20000; i++) {
            int[] a = arrays[i & 3];
            testReverse(a, i % 37 - 1);
            testProduct(a, i * 524287);
            testPaired((i & 1) == 0 ? x : null, (i & 2) == 0 ? y : null);
        }
        Object[] ids = new Object[methods.length];
        for (int i = 0; i < methods.length; i++) {
            Method m = methods[i];
            Asserts.assertTrue(WB.enqueueMethodForCompilation(m, 4), "enqueue " + m);
            Asserts.assertTrue(WB.isMethodCompiled(m), "ordinary entry " + m);
            Asserts.assertEquals(WB.getMethodCompilationLevel(m), 4);
            ids[i] = WB.getNMethod(m, false)[3];
        }

        for (int[] a : arrays) {
            for (int i : new int[] {Integer.MIN_VALUE, -1, 0, 1, a.length - 1,
                                     a.length, 0x40000000, Integer.MAX_VALUE}) {
                int r = i < 0 || i >= a.length ? 0 : a[(int) ((long) a.length - i - 1)];
                long bucket = (Integer.toUnsignedLong(i) % (1L << 31)) * a.length / (1L << 31);
                Asserts.assertEquals(testReverse(a, i), r);
                Asserts.assertEquals(testProduct(a, i), a.length == 0 ? 0 : a[(int) bucket]);
            }
        }
        Asserts.assertEquals(testPaired(null, null), 0);
        Asserts.assertEquals(testPaired(x, null), 17);
        Asserts.assertEquals(testPaired(null, y), 29);
        Asserts.assertEquals(testPaired(x, y), 17);
        for (int i = 0; i < methods.length; i++) {
            Asserts.assertTrue(WB.isMethodCompiled(methods[i]), "after execution " + methods[i]);
            Asserts.assertEquals(WB.getNMethod(methods[i], false)[3], ids[i]);
        }

        checkRange(reverse);
        checkRange(product);
        rootIR(paired, false).checkPatternAnywhere("null_check_fail");
        FileCheck out = rootIR(paired, true);
        out.checkPatternAnywhere("load atomic i32");
        out.checkNot("null_check_fail");
        out.checkNot("!make.implicit");
        out.checkNot("@__llvm_deoptimize");

        // The source length read must still fail before either index guard.
        expectNull(reverse, () -> testReverse(null, -1));
        expectNull(product, () -> testProduct(null, Integer.MIN_VALUE));
    }
}
