/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this work).
 *
 * Any additional copyright or warranty disclaimers.
 */

/*
 * @test
 * @summary PEA folds an integer comparison over a virtual object's known
 *          field within the round. The branch on it becomes a folded
 *          terminator, the escape arm dies, and the surviving safepoint's
 *          deopt bundle — whose merged value is computed in the dead arm —
 *          is not rejected by the final deopt audit: both allocations are
 *          eliminated in one productive round and the next round is idle.
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAGuardComparisonFoldsInRound
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.test.lib.Asserts;

public class TestPEAGuardComparisonFoldsInRound {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAGuardComparisonFoldsInRound$TestWrapper";

    public static void main(String[] args) throws Exception {
        PEATestUtils.assertPhiParserContracts();

        Method intGuard = TestWrapper.class.getMethod("intGuard", int.class);
        Method escape = TestWrapper.class.getDeclaredMethod("deadEscape",
                TestWrapper.Node.class);
        Method[] targets = {intGuard};

        PEATestUtils.behaviorRun(WRAPPER, targets).dontinline(escape)
                .runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run =
                PEATestUtils.shapeRun(WRAPPER, targets).dontinline(escape)
                        .peaIterations(4).run()) {
            assertFoldsInRound(run, intGuard, escape);
        }
    }

    private static void assertFoldsInRound(PEATestUtils.RunResult run,
                                           Method target, Method escape)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        Asserts.assertEquals(report.roundCount(), 2,
                target + ": one productive round plus one unchanged complete round");
        Asserts.assertFalse(report.round(0).transformIdle(),
                target + ": first round eliminates both allocations");
        Asserts.assertTrue(report.round(1).transformIdle(),
                target + ": unchanged complete round reaches the fixpoint");
        report.assertStoppedAtFixpoint();

        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), 2,
                target + ": guard and candidate allocations before PEA");
        before.assertPresent("icmp eq i32");
        Asserts.assertEquals(report.round(0).effectCount("ReplaceLoad", "icmp eq i32"),
                1L, target + ": the guard comparison is replaced by a constant");
        Asserts.assertEquals(report.round(0).effectCount("Materialize"),
                0L, target + ": nothing is materialized once the escape arm is dead");

        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertTrue(after.allocationBCIs().isEmpty(),
                target + ": every allocation eliminated");
        after.assertAbsent("icmp eq i32");
        after.assertAbsent(PEATestUtils.MethodId.of(escape).llvmFunctionName());
        after.assertAbsent("poison");
        Asserts.assertTrue(report.maxNeverEscapes() >= 2,
                target + ": both objects NeverEscape in the first round");
        report.assertFinalTransformIdle();

        PEATestUtils.IRBody finalIR = run.finalIR(target);
        finalIR.assertAbsent("jeandle.new_instance");
        finalIR.assertAbsent("poison");
        PEATestUtils.assertCompletePhis(finalIR, target.toString());
        for (PEATestUtils.PEARound round : report.rounds()) {
            PEATestUtils.assertStructuralSoundness(round.before(),
                    target + ": round " + round.iteration() + " before");
            PEATestUtils.assertStructuralSoundness(round.after(),
                    target + ": round " + round.iteration() + " after");
        }
    }

    public static class TestWrapper {
        private static final String EXPECTED_DIGEST = "38d066fc85ac1cd2";

        public static class Node {
            int value;
            Node right;

            Node(int value) {
                this.value = value;
            }
        }

        static Node escaped;

        public static void main(String[] args) throws Exception {
            // The target is compiled before its first execution; the class it
            // allocates must be initialized by then, or Jeandle compiles the
            // allocations to initialization traps instead of real code.
            new Node(0);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x9E3779B97F4A7C15L;
            digest = mix(digest, intGuard(17));
            digest = mix(digest, intGuard(0));
            digest = mix(digest, escaped == null ? 0 : 1);

            String payload = Long.toUnsignedString(digest, 16);
            System.out.println("PEA-RESULT:" + payload);
            Asserts.assertEquals(payload, EXPECTED_DIGEST, "behavior digest");
        }

        // The guard's field is a known constant, so the comparison folds and
        // the escape arm is dead; the merged result is computed in both arms.
        public static int intGuard(int value) {
            Node guard = new Node(0);
            Node candidate = new Node(value);
            candidate.right = guard;
            if (guard.value != 0) {
                deadEscape(candidate);
            }
            return candidate.value + (candidate.right == guard ? 1 : 0);
        }

        public static void deadEscape(Node value) {
            escaped = value;
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ Integer.toUnsignedLong(value), 17)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
