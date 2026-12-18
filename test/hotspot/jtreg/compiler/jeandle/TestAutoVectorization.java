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
 * @summary Jeandle vectorizes unordered Java array accesses and retains scalar tails
 * @requires os.arch == "amd64" | os.arch == "x86_64" | os.arch == "riscv64"
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:CompileCommand=quiet
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::update*
 *      compiler.jeandle.TestAutoVectorization true
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:CompileCommand=quiet
 *      -XX:JeandleLLVMOptions=-jeandle-vectorize-unordered=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::update*
 *      compiler.jeandle.TestAutoVectorization false
 */

package compiler.jeandle;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.regex.Pattern;
import compiler.jeandle.checks.CheckLoopShape;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;

public class TestAutoVectorization {
    static void updateLoop(int[] a) {
        for (int i = 0; i < a.length; i++) {
            a[i] += 3;
        }
    }

    static void updatePairs(int[] a) {
        for (int i = 0; i < (a.length & ~1); i += 2) {
            a[i] += 1;
            a[i + 1] += 2;
        }
    }

    static int updatePairSum(int[] a) {
        int sum = 0;
        for (int i = 0; i < (a.length & ~1); i += 2) {
            sum += a[i] + a[i + 1];
        }
        return sum;
    }

    static void updatePack(int[] a) {
        if (a.length >= 4) {
            a[0] += 1;
            a[1] += 2;
            a[2] += 3;
            a[3] += 4;
        }
    }

    static void updatePrefixSum(int[] a) {
        for (int i = 1; i < a.length; i++) {
            a[i] += a[i - 1];
        }
    }

    private static final Pattern VECTOR_ACCESS = Pattern.compile(
            "vector\\.body|(?:load|store) <|@llvm\\.(?:masked|vp)\\.(?:load|store|gather|scatter)\\.");

    private static void checkIR(Method method, boolean enabled) throws Exception {
        String name = method.getName();
        String ir = CheckLoopShape.ordinaryRoot(method);
        boolean reduction = name.equals("updatePairSum");
        if (enabled && !name.equals("updatePrefixSum")) {
            if (!name.equals("updatePack")) {
                Asserts.assertTrue(ir.contains("vector.body:"), name);
            }
            String vector = " <[0-9]+ x i32>";
            Asserts.assertTrue(Pattern.compile("load" + vector).matcher(ir).find(), name);
            Asserts.assertTrue(Pattern.compile("add" + vector).matcher(ir).find(), name);
            Asserts.assertTrue(reduction ? ir.contains("@llvm.vector.reduce.add.")
                    : Pattern.compile("store" + vector).matcher(ir).find(), name);
        } else {
            Asserts.assertFalse(VECTOR_ACCESS.matcher(ir).find(), name);
        }
        if (!enabled || name.equals("updateLoop") || name.equals("updatePrefixSum")) {
            String element = ", ptr addrspace\\(1\\) %array_element_.* unordered";
            Asserts.assertTrue(Pattern.compile("load atomic i32" + element).matcher(ir).find(), name);
            if (!reduction) {
                Asserts.assertTrue(Pattern.compile("store atomic i32 .*" + element).matcher(ir).find(), name);
            }
        }
    }

    private static void check(int n, boolean overflow) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) {
            a[i] = overflow ? Integer.MAX_VALUE - i : 31 * i + 7;
        }
        int[] expected = a.clone();
        updateLoop(a);
        for (int i = 0; i < n; i++) {
            expected[i] += 3;
        }
        Asserts.assertTrue(Arrays.equals(a, expected), "loop at length " + n);
        updatePack(a);
        if (n >= 4) {
            for (int i = 0; i < 4; i++) {
                expected[i] += i + 1;
            }
        }
        Asserts.assertTrue(Arrays.equals(a, expected), "pack at length " + n);
        updatePairs(a);
        int sum = 0;
        for (int i = 0; i < (n & ~1); i++) {
            expected[i] += 1 + (i & 1);
            sum += expected[i];
        }
        Asserts.assertTrue(Arrays.equals(a, expected), "pairs at length " + n);
        Asserts.assertEquals(updatePairSum(a), sum, "pair reduction at length " + n);
        updatePrefixSum(a);
        int prefix = 0;
        for (int i = 0; i < n; i++) {
            prefix += expected[i];
            expected[i] = prefix;
        }
        Asserts.assertTrue(Arrays.equals(a, expected), "prefix sum at length " + n);
    }

    public static void main(String[] args) throws Exception {
        check(4099, false);
        String[] names = {"updateLoop", "updatePack", "updatePairs", "updatePairSum", "updatePrefixSum"};
        Method[] methods = new Method[names.length];
        int[] ids = new int[names.length];
        for (int i = 0; i < methods.length; i++) {
            methods[i] = TestAutoVectorization.class.getDeclaredMethod(names[i], int[].class);
            ids[i] = CheckLoopShape.jeandleCompileId(methods[i]);
        }
        for (int n : new int[] {0, 1, 3, 4, 15, 16, 17, 999, 1000, 1001, 4099}) {
            check(n, true);
            check(n, false);
        }
        // Jeandle currently requires fixed-size stack frames, ruling out RVV spills.
        boolean enabled = Boolean.parseBoolean(args[0]) && !Platform.isRISCV64();
        for (int i = 0; i < methods.length; i++) {
            Asserts.assertEquals(CheckLoopShape.jeandleCompileId(methods[i]), ids[i], names[i]);
            checkIR(methods[i], enabled);
        }
    }
}
