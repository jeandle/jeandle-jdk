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
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary PEAReport keeps the last complete transcript sequence of a method
 *          whose compilation ran PEA more than once, and still validates it exactly
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAReportSequences
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.test.lib.Asserts;

/**
 * With the inline driver's PEA refinement enabled, one compilation emits two
 * complete {@code -jeandle-trace-pea} sequences for the root: the driver's
 * single round ({@code stop=iteration-cap}) and the final PEA's sequence. The
 * report must describe the final PEA only.
 */
public class TestPEAReportSequences {
    private static final PEATestUtils.MethodId SUBJECT = PEATestUtils.MethodId.rootOf(subjectMethod());
    private static final String ALLOCATED = function(
            "%obj = call ptr addrspace(1) @jeandle.new_instance(i64 16)", "ret i32 1");
    private static final String REFINED = function("ret i32 2");
    private static final String FINAL = function("ret i32 3");

    public static void main(String[] args) {
        // Driver refinement: an allocation is eliminated in one capped round, then
        // the final PEA reaches a fixpoint without changing anything.
        PEATestUtils.PEAReport report = parse(
                before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                summary(1, "iteration-cap"),
                before(0), REFINED, stats(0, 0, 0), after(0, true), REFINED,
                summary(1, "fixpoint"));
        Asserts.assertEquals(report.methodId(), SUBJECT, "report target");
        Asserts.assertEquals(report.roundCount(), 1, "only the final sequence is reported");
        Asserts.assertEquals(report.stopReason(), PEATestUtils.PEAStopReason.FIXPOINT,
                "the final sequence's stop reason");
        Asserts.assertEquals(report.maxNeverEscapes(), 0, "the final sequence's stats");
        report.round0Before().assertAbsent("jeandle.new_instance");
        report.finalAfter().assertPresent("ret i32 2");
        report.assertFinalTransformIdle();

        // The last sequence keeps its full round structure.
        PEATestUtils.PEAReport twoRounds = parse(
                before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                summary(1, "iteration-cap"),
                before(0), REFINED, stats(0, 1, 0), after(0, false), FINAL,
                before(1), FINAL, after(1, true), FINAL,
                summary(2, "fixpoint"));
        Asserts.assertEquals(twoRounds.roundCount(), 2, "both final rounds are reported");
        Asserts.assertEquals(twoRounds.round(0).partiallyEscapes(), 1, "round-0 stats");
        twoRounds.round0Before().assertPresent("ret i32 2");
        twoRounds.finalAfter().assertPresent("ret i32 3");
        twoRounds.assertFinalTransformIdle();

        // The last sequence is still validated exactly.
        expectFailureContains("after marker after summary", "PEA marker after summary",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"), after(0, true), REFINED));
        expectFailureContains("non-first round after summary", "PEA marker after summary",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"), before(1), REFINED));
        expectFailureContains("last sequence round count", "round count mismatch",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"),
                        before(0), REFINED, stats(0, 0, 0), after(0, true), REFINED,
                        summary(2, "fixpoint")));
        expectFailureContains("last sequence fixpoint body", "unchanged complete final round",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"),
                        before(0), REFINED, stats(0, 0, 0), after(0, true), FINAL,
                        summary(1, "fixpoint")));
        expectFailureContains("last sequence idle fixpoint", "idle final transform",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"),
                        before(0), REFINED, stats(0, 0, 0), after(0, false), FINAL,
                        summary(1, "fixpoint")));
        expectFailureContains("last sequence missing summary", "missing PEA summary",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        summary(1, "iteration-cap"),
                        before(0), REFINED, stats(0, 0, 0), after(0, true), REFINED));
        // An unsummarized earlier sequence is not a sequence boundary.
        expectFailureContains("unsummarized earlier sequence", "gapped or duplicate before marker",
                () -> parse(before(0), ALLOCATED, stats(1, 0, 0), after(0, false), REFINED,
                        before(0), REFINED, stats(0, 0, 0), after(0, true), REFINED,
                        summary(1, "fixpoint")));
        System.out.println("PEA-REPORT-SEQUENCES-PASSED");
    }

    private static PEATestUtils.PEAReport parse(String... lines) {
        return PEATestUtils.PEAReport.parse(String.join("\n", lines), SUBJECT).report(SUBJECT);
    }

    private static String before(int round) {
        return ";; PEA-DUMP before iter=" + round + " function " + SUBJECT.llvmFunctionName();
    }

    private static String after(int round, boolean transformIdle) {
        return ";; PEA-DUMP after iter=" + round + " function " + SUBJECT.llvmFunctionName()
                + " transform_idle=" + transformIdle;
    }

    private static String summary(int rounds, String stop) {
        return ";; PEA-SUMMARY function " + SUBJECT.llvmFunctionName()
                + " rounds=" + rounds + " stop=" + stop;
    }

    private static String stats(int never, int partial, int always) {
        return ";; PEA stats @" + SUBJECT.llvmFunctionName() + ": NeverEscapes=" + never
                + " PartiallyEscapes=" + partial + " AlwaysEscapes=" + always;
    }

    private static String function(String... instructions) {
        return "define hotspotcc i32 @\"" + SUBJECT.llvmFunctionName() + "\"() {\nentry:\n  "
                + String.join("\n  ", instructions) + "\n}";
    }

    private static void expectFailureContains(String label, String expectedText,
                                              ThrowingRunnable action) {
        String message = null;
        try {
            action.run();
        } catch (IllegalArgumentException | IllegalStateException expected) {
            message = expected.getMessage();
        } catch (Exception unexpected) {
            throw new RuntimeException("Wrong exception for " + label, unexpected);
        }
        Asserts.assertNotNull(message, "Expected failure: " + label);
        Asserts.assertTrue(message.contains(expectedText),
                label + ": failure message must contain '" + expectedText + "', got: " + message);
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    static int subject() {
        return 0;
    }

    private static Method subjectMethod() {
        try {
            return TestPEAReportSequences.class.getDeclaredMethod("subject");
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }
}
