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
 * @summary Verify lowered polling batches after unrolling scans with a cold exit
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=1000
 *      -XX:JeandleLoopStripMiningIter=1000 -XX:JeandleLLVMOptions=-jeandle-verify-safepoint-coverage=fatal
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestUnrolledScanCoverage::scan*
 *      compiler.jeandle.checks.TestUnrolledScanCoverage
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.code.NMethod;

public class TestUnrolledScanCoverage {
    private static int scanFrom(int[] a, int start, int end) {
        int sum = 0;
        for (int i = start; i < end; i++) {
            if (a[i] == -1) break;
            sum += a[i];
        }
        return sum;
    }

    private static int scanUntil(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i != end; i++) {
            if (a[i] == -1) break;
            sum += a[i];
        }
        return sum;
    }

    private static void check(int[] a, int start, int end) {
        int total = end * (end + 1) / 2;
        Asserts.assertEquals(scanFrom(a, start, end), total - start * (start + 1) / 2);
        Asserts.assertEquals(scanUntil(a, end), total);
    }

    private static int compiledId(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, "Missing compilation for " + method);
        Asserts.assertTrue("jeandle".equalsIgnoreCase(code.compiler), method.toString());
        return code.compile_id;
    }

    public static void main(String[] args) throws Exception {
        int[] a = new int[2048];
        for (int i = 0; i < a.length; i++) a[i] = i + 1;
        for (int i = 0; i < 2500; i++) check(a, 1, 1028);

        Class<?> c = TestUnrolledScanCoverage.class;
        Method from = c.getDeclaredMethod("scanFrom", int[].class, int.class, int.class);
        Method until = c.getDeclaredMethod("scanUntil", int[].class, int.class);
        int fromId = compiledId(from);
        int untilId = compiledId(until);
        for (Method method : new Method[] {from, until}) {
            String ir = CheckLoopShape.ordinaryRoot(method);
            long loads = ir.lines().filter(line -> line.contains("load atomic i32")
                    && line.contains("%array_element_address")).count();
            Asserts.assertTrue(loads >= 4, "Missing unrolled scan in " + method);
            Asserts.assertTrue(ir.contains("@safepoint_handler,"), "Missing poll in " + method);
        }
        for (int start = 0; start < 4; start++) {
            for (int end : new int[] {4, 999, 1000, 1001, 2003}) check(a, start, end);
        }
        Asserts.assertEquals(compiledId(from), fromId);
        Asserts.assertEquals(compiledId(until), untilId);
    }
}
