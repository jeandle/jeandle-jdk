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
 * @summary Verify strip-mined coverage and periodic tests at batch boundaries
 * @requires vm.gc.G1
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseG1GC
 *      -XX:JeandleLLVMOptions=--jeandle-verify-safepoint-coverage=fatal
 *      -XX:CompileCommand=compileonly,compiler.jeandle.bytecodeTranslate.safepoint.TestPostTestedBatchCoverage::shortNest
 *      -XX:CompileCommand=compileonly,compiler.jeandle.bytecodeTranslate.safepoint.TestPostTestedBatchCoverage::alternating
 *      compiler.jeandle.bytecodeTranslate.safepoint.TestPostTestedBatchCoverage
 */

package compiler.jeandle.bytecodeTranslate.safepoint;

import java.lang.reflect.Method;

import jdk.test.whitebox.code.NMethod;

public class TestPostTestedBatchCoverage {
    private static int shortNest(int n, int x) {
        for (int j = 0; j < n; j++) {
            for (int i = 0; i < 16; i++) {
                x = (x * 31) ^ (i + j);
            }
        }
        return x;
    }

    private static int alternating(int n, int x) {
        for (int i = 1; i < n; i++) {
            x = (i & 1) == 0 ? x ^ i : x + (i ^ 17);
        }
        return x;
    }

    private static void check(int n) {
        int expected = 17;
        for (int k = 0; k < n * 16; k++) {
            expected = (expected * 31) ^ ((k % 16) + (k / 16));
        }
        int actual = shortNest(n, 17);
        if (actual != expected) {
            throw new AssertionError("n=" + n + ", expected " + expected + ", got " + actual);
        }
        expected = 17;
        for (int i = 1; i < n; i += 2) {
            expected += i ^ 17;
            if (i + 1 < n) expected ^= i + 1;
        }
        actual = alternating(n, 17);
        if (actual != expected) {
            throw new AssertionError("n=" + n + ", alternating expected " + expected + ", got " + actual);
        }
    }

    private static int compileId(Method method) {
        NMethod code = NMethod.get(method, false);
        if (code == null || !"jeandle".equalsIgnoreCase(code.compiler)) {
            throw new AssertionError("Missing Jeandle nmethod for " + method);
        }
        return code.compile_id;
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        Method method = TestPostTestedBatchCoverage.class.getDeclaredMethod("shortNest", int.class, int.class);
        Method periodic = TestPostTestedBatchCoverage.class.getDeclaredMethod("alternating", int.class, int.class);
        check(2048);
        int periodicId = compileId(periodic);
        int id = compileId(method);
        for (int n : new int[] {0, 1, 999, 1000, 1001, 1002, 2000, 2001, 2002, 2048}) {
            check(n);
        }
        if (compileId(method) != id || compileId(periodic) != periodicId) {
            throw new AssertionError("Compilation changed during checks");
        }
    }
}
