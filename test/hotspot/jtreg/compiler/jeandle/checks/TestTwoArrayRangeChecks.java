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
 * @summary Preserve aliasing, partial stores and exception order in a loop bounded by two array lengths
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:-UseOnStackReplacement
 *      -XX:-OmitStackTraceInFastThrow -XX:CompileThreshold=100
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestTwoArrayRangeChecks::transform
 *      compiler.jeandle.checks.TestTwoArrayRangeChecks
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.Arrays;

import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestTwoArrayRangeChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    public static int transform(int[] src, int[] dst) {
        for (int i = 0; i < src.length; i++) {
            dst[i] = (src[i] * 7) ^ (src[i] >>> 3);
        }
        return dst[dst.length - 1];
    }

    private static void compile(Method method) {
        if (!WB.isMethodCompiled(method)) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4));
        }
        Asserts.assertEQ(WB.getMethodCompilationLevel(method), 4);
    }

    private static int[] values(int size) {
        int[] result = new int[size];
        for (int i = 0; i < size; i++) {
            result[i] = (i + 1) * 0x9e3779b9;
        }
        return result;
    }

    private static void checkCopy(Method method, int size, int destSize, boolean alias) {
        int[] src = values(size);
        int[] dst = alias ? src : new int[destSize];
        if (!alias) {
            Arrays.fill(dst, -41);
        }
        int[] expected = dst.clone();
        int written = Math.min(size, dst.length);
        for (int i = 0; i < written; i++) {
            expected[i] = (src[i] * 7) ^ (src[i] >>> 3);
        }
        boolean shouldThrow = size > dst.length || dst.length == 0;
        compile(method);
        try {
            int result = transform(src, dst);
            Asserts.assertFalse(shouldThrow);
            Asserts.assertEQ(result, expected[dst.length - 1]);
        } catch (ArrayIndexOutOfBoundsException e) {
            Asserts.assertTrue(shouldThrow);
            int failedIndex = size > dst.length ? dst.length : -1;
            Asserts.assertTrue(e.getMessage().startsWith("Index " + failedIndex + " out of bounds"), e.toString());
        }
        Asserts.assertTrue(Arrays.equals(dst, expected), "stores for src=" + size + ", dst=" + destSize);
    }

    private static int nullLine(Method method, int[] src, int[] dst) {
        compile(method);
        try {
            transform(src, dst);
            throw new AssertionError("missing NPE");
        } catch (NullPointerException e) {
            StackTraceElement top = e.getStackTrace()[0];
            Asserts.assertEQ(top.getMethodName(), "transform");
            Asserts.assertTrue(top.getLineNumber() > 0);
            return top.getLineNumber();
        }
    }

    public static void main(String[] args) throws Exception {
        Method method = TestTwoArrayRangeChecks.class.getDeclaredMethod("transform", int[].class, int[].class);
        int[] src = values(64);
        int[] dst = new int[64];
        for (int i = 0; i < 1000; i++) {
            transform(src, dst);
        }
        for (int n : new int[] {1, 7, 8, 1000, 1001, 4099}) {
            checkCopy(method, n, n, false);
            checkCopy(method, n, n, true);
            checkCopy(method, n, n + 1, false);
        }
        checkCopy(method, 0, 3, false);
        checkCopy(method, 0, 0, false);
        checkCopy(method, 1, 0, false);
        checkCopy(method, 5, 3, false);
        checkCopy(method, 4099, 2001, false);

        int sourceLength = nullLine(method, null, new int[1]);
        int store = nullLine(method, new int[1], null);
        int returnLength = nullLine(method, new int[0], null);
        Asserts.assertNE(sourceLength, store);
        Asserts.assertNE(sourceLength, returnLength);
        Asserts.assertNE(store, returnLength);
        Asserts.assertEQ(nullLine(method, null, null), sourceLength);
    }
}
