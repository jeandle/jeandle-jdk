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
import java.util.HashMap;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    private static final String VALUE = "(%[-\\w.$]+)";
    private static final String VECTOR = "<\\d+ x i32>";
    private static final Pattern LABEL = Pattern.compile("^([-\\w.$]+):");
    private static final Pattern LOAD = Pattern.compile(VALUE + " = (?:load (?:atomic i32|" + VECTOR + "), |"
            + "(?:tail )?call " + VECTOR + " @llvm\\.(?:masked|vp)\\.load\\.[^(]+\\()ptr addrspace\\(1\\)");
    private static final Pattern SHUFFLE = Pattern.compile(VALUE + " = shufflevector " + VECTOR + " " + VALUE);
    private static final Pattern INSERT = Pattern.compile(VALUE + " = insertelement " + VECTOR
            + " (?:poison|" + VALUE + "), i32 " + VALUE + ",");
    private static final Pattern PHI = Pattern.compile(VALUE + " = phi " + VECTOR);
    private static final Pattern INCOMING = Pattern.compile("\\[ " + VALUE + ", %([-\\w.$]+) \\]");
    private static final Pattern ADD = Pattern.compile(VALUE + " = add " + VECTOR + " " + VALUE + ", " + VALUE);
    private static final Pattern REDUCE = Pattern.compile(
            "@llvm\\.vector\\.reduce\\.add\\.[^(]+\\(" + VECTOR + " " + VALUE);

    private static boolean hasVectorSum(String ir) {
        var loads = new HashSet<String>();
        var backedges = new HashMap<String, String>();
        var sums = new HashSet<String>();
        String block = null;
        for (String line : ir.split("\n")) {
            Matcher m = LABEL.matcher(line);
            if (m.find()) {
                block = m.group(1);
                loads.clear();
                backedges.clear();
            } else if ((m = LOAD.matcher(line)).find()) {
                loads.add(m.group(1));
            } else if ((m = SHUFFLE.matcher(line)).find() && loads.contains(m.group(2))) {
                // Interleaved loads select every third element before the add.
                loads.add(m.group(1));
            } else if ((m = INSERT.matcher(line)).find() && loads.contains(m.group(3))
                    && (m.group(2) == null || loads.contains(m.group(2)))) {
                // Some targets assemble the same vector from scalar heap loads.
                loads.add(m.group(1));
            } else if ((m = PHI.matcher(line)).find()) {
                Matcher incoming = INCOMING.matcher(line);
                while (incoming.find()) {
                    if (incoming.group(2).equals(block)) {
                        backedges.put(m.group(1), incoming.group(1));
                    } else if (sums.contains(incoming.group(1))) {
                        sums.add(m.group(1));
                    }
                }
            } else if ((m = ADD.matcher(line)).find()) {
                String result = m.group(1), x = m.group(2), y = m.group(3);
                // Check the accumulator recurrence in the load's loop. LLVM may
                // combine several such accumulators and reduce them on exit.
                if ((loads.contains(x) && result.equals(backedges.get(y)))
                        || (loads.contains(y) && result.equals(backedges.get(x)))
                        || sums.contains(x) || sums.contains(y)) {
                    sums.add(result);
                }
            } else if ((m = REDUCE.matcher(line)).find() && sums.contains(m.group(1))) {
                return true;
            }
        }
        return false;
    }

    private static void checkUnrelatedReduction() {
        String ir = """
                vector.body:
                  %sum = phi <4 x i32> [ zeroinitializer, %entry ], [ %next, %vector.body ]
                  %data = load <4 x i32>, ptr addrspace(1) %array
                  %next = add <4 x i32> %sum, %data
                  br i1 %done, label %other, label %vector.body
                other:
                  %count = phi <4 x i32> [ zeroinitializer, %vector.body ], [ %inc, %other ]
                  %inc = add <4 x i32> %count, %ones
                  br i1 %last, label %exit, label %other
                exit:
                  %result = call i32 @llvm.vector.reduce.add.v4i32(<4 x i32> %inc)
                """;
        Asserts.assertFalse(hasVectorSum(ir), "Reduction in an unrelated loop");
        Asserts.assertTrue(hasVectorSum(ir.replace("i32> %inc)", "i32> %next)")), "Reduction on exit");
    }

    public static void main(String[] args) throws Exception {
        checkUnrelatedReduction();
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
            CheckLoopShape.assertNoVectorOops(ir, name);
            if (ir.contains("vector.body:")) {
                Asserts.assertTrue(hasVectorSum(ir), "Missing array reduction in " + name);
            } else {
                long loads = ir.lines().filter(line -> line.contains("load atomic i32")
                        && line.contains("%array_element_address")).count();
                Asserts.assertTrue(loads >= 4, "Missing batched loads in " + name);
            }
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
