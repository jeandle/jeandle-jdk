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
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Eliminate range checks whose index derives from a loop header PHI bounded by its latch limit
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestHeaderPhiCheckFacts::test*
 *      compiler.jeandle.checks.TestHeaderPhiCheckFacts
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestHeaderPhiCheckFacts {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    // The latch limit n is related to the array length by the entry guard.
    static int testShifted(int[] a, int n) {
        if (n > a.length) return -1;
        int s = 0;
        for (int i = 0; i < n; i++) s += a[i >>> 1];
        return s;
    }

    static int testStride(int[] a, int n) {
        if (n >= a.length) return -1;
        int s = 0;
        for (int i = 0; i < n; i += 2) s += a[i];
        return s;
    }

    // The reference sums stay interpreted: only the test kernels are compiled.
    static int shifted(int[] a, int from, int to) {
        if (to > a.length) return -1;
        int s = 0;
        for (int j = from; j < to; j++) s += a[j / 2];
        return s;
    }

    static int strided(int[] a, int from, int to, int step) {
        if (to > a.length) return -1;
        int s = 0;
        for (int j = from; j < to; j += step) s += a[j];
        return s;
    }

    private static FileCheck rootIR(Method m, boolean optimized) throws Exception {
        FileCheck ir = new FileCheck(System.getProperty("user.dir"), m, optimized);
        ir.selectFunction("^define .*TestHeaderPhiCheckFacts_" + m.getName() + ".*\\.root");
        return ir;
    }

    private static void checkRangeFree(Method m) throws Exception {
        rootIR(m, false).checkPatternAnywhere("!jeandle.range.check");
        FileCheck out = rootIR(m, true);
        out.checkNot("!jeandle.range.check");
        out.checkPatternAnywhere("getelementptr.*i32, ptr addrspace\\(1\\)");
        out.checkPatternAnywhere("load atomic i32");
    }

    public static void main(String[] args) throws Exception {
        int[][] arrays = { {}, {7}, {3, 5, 8}, new int[31] };
        for (int i = 0; i < 31; ++i) arrays[3][i] = 2 * i + 1;
        Method[] methods = {
            TestHeaderPhiCheckFacts.class.getDeclaredMethod("testShifted", int[].class, int.class),
            TestHeaderPhiCheckFacts.class.getDeclaredMethod("testStride", int[].class, int.class)
        };

        // Exercise the guard, empty and non-empty ranges before compiling.
        for (int i = 0; i < 20000; i++) {
            int[] a = arrays[i & 3];
            testShifted(a, i % 37 - 1);
            testStride(a, i % 37 - 1);
        }
        for (Method m : methods) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(m, 4), "enqueue " + m);
            Asserts.assertTrue(WB.isMethodCompiled(m), "ordinary entry " + m);
            Asserts.assertEquals(WB.getMethodCompilationLevel(m), 4);
        }

        int[] bounds = {Integer.MIN_VALUE, -1, 0, 1, 2, 3, 5, 8, 30, 31, 32, 0x40000000, Integer.MAX_VALUE};
        for (int[] a : arrays) {
            for (int n : bounds) {
                Asserts.assertEquals(testShifted(a, n), n > a.length ? -1 : shifted(a, 0, Math.max(n, 0)),
                                     "testShifted " + n);
                Asserts.assertEquals(testStride(a, n), n >= a.length ? -1 : strided(a, 0, Math.max(n, 0), 2),
                                     "testStride " + n);
            }
        }
        for (Method m : methods) {
            Asserts.assertTrue(WB.isMethodCompiled(m), "after execution " + m);
            Asserts.assertEquals(WB.getMethodCompilationLevel(m), 4);
        }

        for (Method m : methods)
            checkRangeFree(m);
    }
}
