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
 * @summary Check partial sums and exceptions at batch boundaries after the exit profile changes
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=1000 -XX:-OmitStackTraceInFastThrow
 *      -XX:JeandleLoopStripMiningIter=1000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestBatchScanResults::scan*
 *      compiler.jeandle.checks.TestBatchScanResults
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.code.NMethod;

public class TestBatchScanResults {
    private static int scan(int[] values, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            if (values[i] == -1) {
                break;
            }
            sum += values[i];
        }
        return sum;
    }

    private static int scanStride(int[] values, int end) {
        int sum = 0;
        for (int i = 0; i < end; i += 3) {
            sum += values[i];
        }
        return sum;
    }

    private static Method compiled(String name) throws Exception {
        Method method = TestBatchScanResults.class.getDeclaredMethod(name, int[].class, int.class);
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, "Missing compilation for " + method);
        Asserts.assertTrue("jeandle".equalsIgnoreCase(code.compiler), method.toString());
        return method;
    }

    private static int total(int end) {
        return end * (end + 1) / 2;
    }

    private static int strided(int end) {
        int count = (end + 2) / 3;
        return count + 3 * count * (count - 1) / 2;
    }

    public static void main(String[] args) throws Exception {
        int[] a = new int[6005];
        for (int i = 0; i < a.length; i++) {
            a[i] = i + 1;
        }
        for (int i = 0; i < 3000; i++) {
            Asserts.assertEquals(scan(a, a.length), total(a.length));
            Asserts.assertEquals(scanStride(a, a.length), strided(a.length));
        }
        for (String name : new String[]{"scan", "scanStride"}) {
            String ir = CheckLoopShape.ordinaryRoot(compiled(name));
            long loads = ir.lines().filter(line -> line.contains("load atomic i32")
                    && line.contains("%array_element_address")).count();
            // A strided vector reduction can replace the unrolled scalar loads.
            boolean vectorSum = ir.contains("vector.body:") && ir.contains("@llvm.vector.reduce.add.")
                    && (ir.contains("load <") || ir.contains("@llvm.masked.load.")
                        || ir.contains("@llvm.masked.gather.") || ir.contains("@llvm.vp.load.")
                        || ir.contains("@llvm.vp.gather."));
            Asserts.assertTrue(loads >= 4 || vectorSum, "Missing batched loads in " + name);
        }

        // The first new exit may deoptimize. Later calls must recover the
        // partial sum at the right lane, also after recompilation.
        int[] hits = {0, 1, 2, 3, 4, 997, 998, 999, 1000, 1001, 2003, a.length - 1};
        for (int i = 0; i < 3000; i++) {
            int hit = hits[i % hits.length];
            a[hit] = -1;
            Asserts.assertEquals(scan(a, a.length), total(hit));
            a[hit] = hit + 1;
        }
        compiled("scan");
        for (int end : new int[]{0, 1, 2, 3, 4, 23, 24, 25, 2998, 2999, 3000, 3001, 6002, 6005, 6006}) {
            Asserts.assertEquals(scanStride(a, end), strided(end));
        }

        // An out-of-bounds end must not fail before the early return.
        a[a.length - 1] = -1;
        Asserts.assertEquals(scan(a, Integer.MAX_VALUE), total(a.length - 1));
        a[a.length - 1] = a.length;
        try {
            scan(a, a.length + 1);
            throw new AssertionError("Missing range failure");
        } catch (ArrayIndexOutOfBoundsException e) {
            Asserts.assertEquals(e.getStackTrace()[0].getMethodName(), "scan");
        }
        try {
            scanStride(a, 6007);
            throw new AssertionError("Missing stride range failure");
        } catch (ArrayIndexOutOfBoundsException e) {
            Asserts.assertEquals(e.getStackTrace()[0].getMethodName(), "scanStride");
        }
        Asserts.assertEquals(scan(null, -1), 0);
        Asserts.assertEquals(scanStride(null, 0), 0);
        try {
            scan(null, 1);
            throw new AssertionError("Missing null failure");
        } catch (NullPointerException e) {
            Asserts.assertEquals(e.getStackTrace()[0].getMethodName(), "scan");
        }
    }
}
