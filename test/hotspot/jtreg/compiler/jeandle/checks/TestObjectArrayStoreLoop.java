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
 * @summary Check loop guards and partial writes for covariant array stores
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000
 *      -XX:-UseOnStackReplacement -XX:+JeandleUseProfile
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestObjectArrayStoreLoop::copy*
 *      -XX:CompileCommand=inline,compiler.jeandle.checks.TestObjectArrayStoreLoop::inlineHelper
 *      compiler.jeandle.checks.TestObjectArrayStoreLoop
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000
 *      -XX:+UseOnStackReplacement -XX:+JeandleUseProfile -XX:-UseCompressedOops
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestObjectArrayStoreLoop::copy*
 *      -XX:CompileCommand=inline,compiler.jeandle.checks.TestObjectArrayStoreLoop::inlineHelper
 *      compiler.jeandle.checks.TestObjectArrayStoreLoop osr
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.Arrays;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestObjectArrayStoreLoop {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static int effects;
    private static volatile int inlineSink;
    private Object[] destination;

    public static void copy(Object[] dst, Object[] src, int n) {
        for (int i = 0; i < n; i++) {
            effects++;
            dst[i] = src[i];
        }
    }

    static void inlineHelper(Object[] dst, Object[] src, int n) {
        for (int i = 0; i < n; i++) dst[i] = src[i];
        inlineSink++;
    }

    static void copyInline(String[] dst, String[] src, int n) {
        inlineHelper(dst, src, n);
    }

    public void copyField(Object[] src, int n) {
        Object[] dst = destination;
        for (int i = 0; i < n; i++) {
            dst[i] = src[i];
        }
    }

    public static void copyNumbers(Number[] dst, Integer[] src, int n) {
        for (int i = 0; i < n; i++) {
            dst[i] = src[i];
        }
    }

    private static void testArrays(boolean osr) throws Exception {
        Method field = TestObjectArrayStoreLoop.class.getMethod("copyField", Object[].class, int.class);
        Method numbers = TestObjectArrayStoreLoop.class.getMethod("copyNumbers", Number[].class, Integer[].class, int.class);
        TestObjectArrayStoreLoop holder = new TestObjectArrayStoreLoop();
        int length = osr ? 100_000 : 32;
        Integer[] src = new Integer[length];
        Arrays.fill(src, 42);
        src[0] = null;
        Number[] dst = new Number[length];
        holder.destination = new Object[length];
        for (int i = 0; i < (osr ? 1 : 10_000); i++) {
            holder.copyField(src, length);
            copyNumbers(dst, src, length);
        }
        Asserts.assertTrue(WB.isMethodCompiled(field, osr));
        Asserts.assertTrue(WB.isMethodCompiled(numbers, osr));
        Asserts.assertTrue(Arrays.equals(holder.destination, src));
        Asserts.assertTrue(Arrays.equals(dst, src));
        if (osr) {
            return;
        }

        int traps = WB.getMethodTrapCount(field, "array_check");
        holder.destination = null;
        holder.copyField(null, 0);
        copyNumbers(null, null, 0);
        copyNumbers(src, src, length);
        Asserts.assertEquals(src[length - 1], 42);

        // The array types are incompatible, but the first two elements fit.
        Object[] mixed = {"first", null, 7};
        holder.destination = new String[] {"a", "b", "c"};
        holder.copyField(mixed, 2);
        Asserts.assertTrue(Arrays.equals(holder.destination, new String[] {"first", null, "c"}));
        Asserts.assertEquals(WB.getMethodTrapCount(field, "array_check"), traps);
        Arrays.fill(holder.destination, "c");
        try {
            holder.copyField(mixed, 3);
            throw new AssertionError("missing ArrayStoreException");
        } catch (ArrayStoreException expected) {
            Asserts.assertTrue(Arrays.equals(holder.destination, new String[] {"first", null, "c"}));
        }

        // A Number[] parameter can hold an array that rejects Integer.
        Double[] doubles = {1.0, 2.0, 3.0};
        try {
            copyNumbers(doubles, src, doubles.length);
            throw new AssertionError("missing ArrayStoreException");
        } catch (ArrayStoreException expected) {
            Asserts.assertTrue(Arrays.equals(doubles, new Double[] {null, 2.0, 3.0}));
        }
        try {
            copyNumbers(null, new Integer[0], 1);
            throw new AssertionError("missing source bounds exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            // The source load precedes the destination null check.
        }
    }

    public static void main(String[] args) throws Exception {
        testArrays(args.length > 0);
        if (args.length > 0) {
            return;
        }
        Method copy = TestObjectArrayStoreLoop.class.getDeclaredMethod("copy", Object[].class, Object[].class, int.class);
        Object[] src = {"one", null, "three", new Object()};
        Object[] dst = new Object[src.length];
        for (int i = 0; i < 10000; i++) {
            copy(dst, src, src.length);
        }
        Asserts.assertTrue(WB.isMethodCompiled(copy));
        Asserts.assertTrue(Arrays.equals(src, dst));
        copy(dst, dst, src.length);
        Asserts.assertTrue(Arrays.equals(src, dst));
        int before = WB.getMethodTrapCount(copy, "array_check");
        effects = 0;
        copy(null, null, 0);
        String[] strings = {"a", "b", "c", "d"};
        // The first miss is a legal covariant store. Resume at aastore
        // without repeating the increment or treating the miss as a throw.
        copy(strings, src, 3);
        Asserts.assertEquals(effects, 3);
        Asserts.assertGT(WB.getMethodTrapCount(copy, "array_check"), before);
        Asserts.assertTrue(Arrays.equals(strings, new String[] {"one", null, "three", "d"}));
        Arrays.fill(strings, "d");
        effects = 0;
        try {
            copy(strings, src, src.length);
            throw new AssertionError("missing ArrayStoreException");
        } catch (ArrayStoreException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "copy");
        }
        Asserts.assertEquals(effects, src.length);
        Asserts.assertTrue(Arrays.equals(strings, new String[] {"one", null, "three", "d"}));
        for (int i = 0; i < 10000; i++) {
            copy(strings, src, 3);
        }
        Asserts.assertTrue(WB.isMethodCompiled(copy));
        int traps = WB.getMethodTrapCount(copy, "array_check");
        for (int i = 0; i < 1000; i++) {
            copy(strings, src, 3);
            copy(dst, src, 4);
        }
        Asserts.assertEquals(WB.getMethodTrapCount(copy, "array_check"), traps);

        String[] inlineSrc = {"one", null, "three", "four"};
        String[] inlineDst = {null, null, null, null};
        for (int i = 0; i < 10000; i++) {
            copyInline(inlineDst, inlineSrc, inlineSrc.length);
        }
        Method inline = TestObjectArrayStoreLoop.class.getDeclaredMethod(
                "copyInline", String[].class, String[].class, int.class);
        Asserts.assertTrue(WB.isMethodCompiled(inline));
        int inlineTraps = WB.getMethodTrapCount(inline, "array_check");
        Method inlineHelper = TestObjectArrayStoreLoop.class.getDeclaredMethod(
                "inlineHelper", Object[].class, Object[].class, int.class);
        Asserts.assertEquals(WB.getMethodTrapCount(inlineHelper, "array_check"), 0,
                "inlined Object[] helper must not speculate before covariant caller substitution");
        Asserts.assertEquals(inlineTraps, 0,
                "covariant inline must not deopt on a legal array store");
        copyInline(inlineDst, inlineSrc, inlineSrc.length);
        Asserts.assertEquals(WB.getMethodTrapCount(inline, "array_check"), inlineTraps);
        Asserts.assertTrue(Arrays.equals(inlineDst, inlineSrc));
        effects = 0;
        try {
            copy(new String[3], src, 4);
            throw new AssertionError("missing bounds exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(effects, 4);
        }
    }
}
