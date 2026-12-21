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
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Check Jeandle constant and dynamic array clears with RVV and block zeroing
 * @requires os.arch == "riscv64" & vm.gc.Serial
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UnlockExperimentalVMOptions compiler.jeandle.bytecodeTranslate.alloc.TestRISCVArrayZeroing
 */

package compiler.jeandle.bytecodeTranslate.alloc;

import java.lang.reflect.Method;
import java.util.Arrays;
import compiler.jeandle.checks.CheckLoopShape;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestRISCVArrayZeroing {
    static long[] allocateEmpty() { return new long[0]; }
    static long[] allocateOne() { return new long[1]; }
    static long[] allocateLarge() { return new long[257]; }
    static long[] allocateDynamic(int length) { return new long[length]; }

    private static void run(boolean rvv, boolean block) throws Exception {
        ProcessTools.executeLimitedTestJava(
                "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                "-Xbatch", "-Xcomp", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:+UseSerialGC", "-Xms16m", "-Xmx16m", "-XX:+UseTLAB", "-XX:-ZeroTLAB",
                "-XX:+UnlockExperimentalVMOptions", rvv ? "-XX:+UseRVV" : "-XX:-UseRVV",
                block ? "-XX:+UseBlockZeroing" : "-XX:-UseBlockZeroing", "-XX:BlockZeroingLowLimit=256",
                "-XX:+JeandleDumpIR", "-XX:CompileCommand=compileonly," + TestRISCVArrayZeroing.class.getName()
                        + "::allocate*",
                TestRISCVArrayZeroing.class.getName(), Boolean.toString(rvv), Boolean.toString(block))
                .shouldHaveExitValue(0);
    }

    private static void check(long[] array, int length) {
        Asserts.assertEquals(array.length, length);
        for (int i = 0; i < length; i++) {
            if (array[i] != 0) {
                throw new AssertionError("Nonzero word " + i + " of " + length);
            }
        }
        // Dirty the payload before the next collection reuses this space.
        Arrays.fill(array, -1L);
    }

    private static void checkIR(String name, boolean stub, Class<?>... args) throws Exception {
        Method method = TestRISCVArrayZeroing.class.getDeclaredMethod(name, args);
        CheckLoopShape.jeandleCompileId(method);
        String ir = CheckLoopShape.ordinaryRoot(method);
        Asserts.assertEquals(ir.contains("@zero_heap_words_stub("), stub, name);
        if (!stub && name.equals("allocateOne")) {
            Asserts.assertTrue(ir.contains("store volatile i64 0, ptr addrspace(1)"), name);
        }
        Asserts.assertFalse(ir.contains("<vscale x"), name);
    }

    public static void main(String[] args) throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        boolean rvv = wb.getBooleanVMFlag("UseRVV");
        boolean block = wb.getBooleanVMFlag("UseBlockZeroing");
        if (args.length == 0) {
            // HotSpot enables each extension by default on supported hardware.
            run(false, false);
            if (rvv) run(true, false);
            if (block) run(false, true);
            if (rvv && block) run(true, true);
            return;
        }
        Asserts.assertEquals(rvv, Boolean.parseBoolean(args[0]), "UseRVV");
        Asserts.assertEquals(block, Boolean.parseBoolean(args[1]), "UseBlockZeroing");

        // The RVV stub clears e64/m4 groups. The scalar loop clears eight words.
        int words = rvv ? 4 * wb.getIntxVMFlag("MaxVectorSize").intValue() / Long.BYTES : 8;
        int[] lengths = {0, 1, 7, 8, 9, words - 1, words, words + 1, 2 * words + 1, 31, 32, 33, 257};
        for (int i = 0; i < 3000; i++) {
            check(allocateEmpty(), 0);
            check(allocateOne(), 1);
            check(allocateLarge(), 257);
            for (int n : lengths) {
                check(allocateDynamic(n), n);
            }
        }
        checkIR("allocateEmpty", rvv);
        checkIR("allocateOne", rvv);
        checkIR("allocateLarge", true);
        checkIR("allocateDynamic", true, int.class);
    }
}
