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
 * @summary The value-based class check folds to a constant: a plain receiver
 *          keeps its lock elided, a value-based receiver keeps the diagnostic
 *          slow path and its allocation
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestValueBasedCheckFold
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;

public class TestValueBasedCheckFold {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestValueBasedCheckFold$TestWrapper";
    private static final String VALUE_BASED_CHECK = "@jeandle.check_if_value_based";
    private static final String SLOW_LOCK = "@SharedRuntime_complete_monitor_locking_C";
    // JDK 21: 1 exits with a fatal error, 2 only logs the diagnostic.
    private static final String DIAGNOSE = "-XX:DiagnoseSyncOnValueBasedClasses=2";

    public static void main(String[] args) throws Exception {
        Method plain = TestWrapper.class.getMethod("testPlain", int.class);
        Method valueBased = TestWrapper.class.getMethod("testValueBased", int.class);
        Method[] targets = {plain, valueBased};

        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, targets)
                .extraFlags(DIAGNOSE).run()) {
            PEATestUtils.PEAReport plainReport = run.report(plain);
            plainReport.round0Before().assertLineCount(VALUE_BASED_CHECK, 1);
            plainReport.round0Before().assertPresent(SLOW_LOCK);
            PEATestUtils.IRBody plainAfter = plainReport.finalAfter();
            plainAfter.assertAbsent(VALUE_BASED_CHECK);
            plainAfter.assertAbsent(SLOW_LOCK);
            plainAfter.assertAbsent("@jeandle.monitorenter");
            Asserts.assertEquals(plainAfter.peaAllocCount(), 0, "plain receiver allocation");
            PEATestUtils.IRBody plainFinal = run.finalIR(plain);
            Asserts.assertEquals(plainFinal.loweredAllocCount(), 0,
                    "plain receiver in the final dump");
            plainFinal.assertAbsent(SLOW_LOCK);

            PEATestUtils.PEAReport valueBasedReport = run.report(valueBased);
            valueBasedReport.round0Before().assertLineCount(VALUE_BASED_CHECK, 1);
            valueBasedReport.round0Before().assertPresent(SLOW_LOCK);
            PEATestUtils.IRBody valueBasedAfter = valueBasedReport.finalAfter();
            valueBasedAfter.assertAbsent(VALUE_BASED_CHECK);
            valueBasedAfter.assertAbsent("@jeandle.monitorenter_with_thin_lock");
            valueBasedAfter.assertLineCount(SLOW_LOCK, 1);
            valueBasedAfter.assertLineCount("@jeandle.monitorexit", 1);
            Asserts.assertEquals(valueBasedAfter.peaAllocCount(), 1,
                    "the diagnostic slow path keeps the receiver");
            PEATestUtils.IRBody valueBasedFinal = run.finalIR(valueBased);
            Asserts.assertEquals(valueBasedFinal.loweredAllocCount(), 1,
                    "value-based receiver in the final dump");
            valueBasedFinal.assertLineCount(SLOW_LOCK, 1);
        }

        PEATestUtils.behaviorRun(WRAPPER, targets).extraFlags(DIAGNOSE)
                .runPEAOnOffEquivalent();

        // The slow path reports its receiver on every call of the compiled
        // value-based target, and never for the plain one.
        try (PEATestUtils.RunResult run = PEATestUtils.behaviorRun(WRAPPER, targets)
                .extraFlags(DIAGNOSE, "-Xlog:valuebasedclasses").run()) {
            OutputAnalyzer output = run.output();
            Asserts.assertTrue(count(output.getOutput(), "of klass java.lang.Long") >= 512,
                    "the compiled value-based target reaches the slow path in every iteration");
            Asserts.assertFalse(output.getOutput().contains("of klass "
                            + TestWrapper.Point.class.getName()),
                    "a plain receiver raises no diagnostic");
        }
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            ++count;
        }
        return count;
    }

    public static class TestWrapper {
        static final class Point {
            final int x;

            Point(int x) {
                this.x = x;
            }
        }

        public static void main(String[] args) throws Exception {
            // Each target runs once so that the classes it allocates are
            // resolved in the wrapper's constant pool before the level-4
            // compile; an unresolved class compiles to a deoptimization stub.
            testPlain(1);
            testValueBased(2);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x13198A2E03707344L;
            for (int i = 0; i < 512; ++i) {
                int plain = testPlain(i);
                int valueBased = testValueBased(i);
                Asserts.assertEquals(plain, i);
                Asserts.assertEquals(valueBased, i);
                digest = 31 * digest + plain;
                digest = 31 * digest + valueBased;
            }
            System.out.println("PEA-RESULT:" + Long.toUnsignedString(digest, 16));
        }

        public static int testPlain(int x) {
            Point point = new Point(x);
            synchronized (point) {
                return point.x;
            }
        }

        @SuppressWarnings({"removal", "synchronization"})
        public static int testValueBased(int x) {
            // A receiver allocated here has the exact value-based Klass the
            // check is folded on.
            Long box = new Long(x);
            synchronized (box) {
                return x;
            }
        }
    }
}
