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
 * @requires os.arch == "amd64" | os.arch == "x86_64"
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck
 * @run main/othervm -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:CompileCommand=quiet
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::update*
 *      compiler.jeandle.TestAutoVectorization true
 * @run main/othervm -Xbatch -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:CompileCommand=quiet
 *      -XX:JeandleLLVMOptions=-jeandle-vectorize-unordered=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.TestAutoVectorization::update*
 *      compiler.jeandle.TestAutoVectorization false
 */

package compiler.jeandle;

import compiler.jeandle.fileCheck.FileCheck;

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

    private static void checkIR(String name, boolean enabled) throws Exception {
        var method = TestAutoVectorization.class.getDeclaredMethod(name, int[].class);
        var ir = new FileCheck(System.getProperty("user.dir"), method, true);
        ir.selectFunction("define hotspotcc (?:void|i32) .*TestAutoVectorization_" + name);
        boolean reduction = name.equals("updatePairSum");
        if (enabled) {
            if (!name.equals("updatePack")) {
                ir.checkPattern("^vector\\.body:");
            }
            ir.checkPattern("load <[0-9]+ x i32>");
            ir.checkPattern("add <[0-9]+ x i32>");
            ir.checkPattern(reduction ? "@llvm\\.vector\\.reduce\\.add\\." : "store <[0-9]+ x i32>");
        } else {
            ir.checkNotPattern("(?:load|store) <[0-9]+ x i32>");
        }
        if (!enabled || name.equals("updateLoop")) {
            String element = ", ptr addrspace\\(1\\) %array_element_.* unordered";
            ir.checkPatternAnywhere("load atomic i32" + element);
            if (!reduction) {
                ir.checkPatternAnywhere("store atomic i32 .*" + element);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[] {0, 1, 3, 4, 15, 16, 17, 999, 1000, 1001, 4099}) {
            int[] a = new int[n];
            for (int i = 0; i < n; i++) {
                a[i] = Integer.MAX_VALUE - i;
            }
            updateLoop(a);
            updatePack(a);
            updatePairs(a);
            int sum = 0;
            for (int i = 0; i < n; i++) {
                int expected = Integer.MAX_VALUE - i + 3 + (n >= 4 && i < 4 ? i + 1 : 0);
                if (i < (n & ~1)) {
                    expected += 1 + (i & 1);
                    sum += expected;
                }
                if (a[i] != expected) {
                    throw new AssertionError("length " + n + ", index " + i + ", got " + a[i]);
                }
            }
            if (updatePairSum(a) != sum) {
                throw new AssertionError("pair reduction at length " + n);
            }
        }
        boolean enabled = Boolean.parseBoolean(args[0]);
        checkIR("updateLoop", enabled);
        checkIR("updatePack", enabled);
        checkIR("updatePairs", enabled);
        checkIR("updatePairSum", enabled);
    }
}
