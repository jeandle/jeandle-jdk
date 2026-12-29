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
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary PEA elides the array store check for a value whose type is known
 *          only through a dominating checkcast: the checkcast result carries
 *          no static type of its own, so the guard-sensitive type query is
 *          what proves the value assignable to the virtual array's element
 *          type. The failing cast path keeps throwing ClassCastException.
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAArrayStoreCheckGuardedValue
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.test.lib.Asserts;

public class TestPEAArrayStoreCheckGuardedValue {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAArrayStoreCheckGuardedValue$TestWrapper";

    public static void main(String[] args) throws Exception {
        PEATestUtils.assertPhiParserContracts();

        Method intoNumber = TestWrapper.class.getMethod("castIntoNumberArray", Object.class);
        Method intoInteger = TestWrapper.class.getMethod("castIntoIntegerArray", Object.class);
        Method[] targets = {intoNumber, intoInteger};

        PEATestUtils.behaviorRun(WRAPPER, targets).runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run =
                PEATestUtils.shapeRun(WRAPPER, targets).run()) {
            assertCheckElided(run, intoNumber);
            assertCheckElided(run, intoInteger);
        }
    }

    private static void assertCheckElided(PEATestUtils.RunResult run, Method target)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertEquals(before.peaAllocCount(), 1,
                target + ": one virtual array before PEA");
        before.assertPresent("jeandle.array_store_check");
        Asserts.assertTrue(after.allocationBCIs().isEmpty(),
                target + ": array eliminated once the check is elided");
        after.assertAbsent("jeandle.array_store_check");
        after.assertAbsent("jeandle.new_array");
        after.assertAbsent("poison");
        Asserts.assertTrue(report.maxNeverEscapes() >= 1,
                target + ": array NeverEscape in some round");
        // Bind the fold to its callee: only the store check's own replacement
        // counts, not any arraylength or null-check replacement in the plan.
        Asserts.assertEquals(report.rounds().stream()
                        .mapToLong(round -> round.effectCount("ReplaceCall",
                                "jeandle.array_store_check")).sum(),
                1L, target + ": store check folded by a ReplaceCall effect");
        report.assertFinalTransformIdle();
        assertVerifierShape(run, report, target);
    }

    private static void assertVerifierShape(PEATestUtils.RunResult run,
                                            PEATestUtils.PEAReport report,
                                            Method target) throws Exception {
        for (PEATestUtils.PEARound round : report.rounds()) {
            round.after().assertAbsent("poison");
            PEATestUtils.assertCompletePhis(round.after(), target.toString());
        }
        PEATestUtils.IRBody finalIR = run.finalIR(target);
        finalIR.assertAbsent("poison");
        PEATestUtils.assertCompletePhis(finalIR, target.toString());
    }

    public static class TestWrapper {
        private static final String EXPECTED_DIGEST = "ea2ff2c689b66145";

        public static void main(String[] args) throws Exception {
            // The targets are compiled before their first execution; classes
            // they allocate must be initialized by then, or Jeandle compiles
            // the allocations to initialization traps instead of real code.
            Object initNumber = new Number[0];
            Object initInteger = new Integer[0];
            Object initDouble = new Double[0];
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x9E3779B97F4A7C15L;
            digest = mix(digest, castIntoNumberArray(11));
            digest = mix(digest, castIntoNumberArray(2.5));
            digest = mix(digest, castIntoIntegerArray(7));
            digest = mix(digest, castFailure(2.5));
            digest = mix(digest, castFailure(7));

            String payload = Long.toUnsignedString(digest, 16);
            if (EXPECTED_DIGEST != null) {
                Asserts.assertEquals(payload, EXPECTED_DIGEST, "behavior digest");
            }
            System.out.println("PEA-RESULT:" + payload);
        }

        public static int castIntoNumberArray(Object o) {
            Number n = (Number) o;
            Number[] a = new Number[1];
            a[0] = n;
            return (a[0] == n) ? 1 : 0;
        }

        public static int castIntoIntegerArray(Object o) {
            Integer n = (Integer) o;
            Integer[] a = new Integer[1];
            a[0] = n;
            return (a[0] == n) ? 1 : 0;
        }

        // The failing cast must still throw from compiled code; the value
        // never reaches the store on that path.
        public static int castFailure(Object o) {
            try {
                return castIntoIntegerArray(o);
            } catch (ClassCastException expected) {
                return 100;
            }
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ Integer.toUnsignedLong(value), 17)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
