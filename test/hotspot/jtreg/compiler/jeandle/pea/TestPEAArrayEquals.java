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
 * @summary PEA folds Arrays.equals over local byte[] and char[] arrays: the
 *          jeandle.memcmp emitted by the Arrays.equals lowering folds against
 *          the two virtual payloads without materializing them, for equal,
 *          differing and shared-cell contents. A length mismatch is resolved
 *          before PEA reaches the comparison. A cell holding a runtime
 *          parameter keeps the real comparison and both allocations
 *          (conservative). A deopt between the stores and the comparison
 *          reconstructs both arrays for the interpreter.
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAArrayEquals
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.Arrays;

import jdk.test.lib.Asserts;

public class TestPEAArrayEquals {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAArrayEquals$TestWrapper";

    public static void main(String[] args) throws Exception {
        PEATestUtils.assertPhiParserContracts();

        Method byteEqual = TestWrapper.class.getMethod("byteEqual");
        Method byteDiffer = TestWrapper.class.getMethod("byteDiffer");
        Method charEqual = TestWrapper.class.getMethod("charEqual");
        Method sameCells = TestWrapper.class.getMethod("sameCells", byte.class);
        Method paramCell = TestWrapper.class.getMethod("paramCell", byte.class, byte.class);
        Method paramCellDistinct = TestWrapper.class.getMethod("paramCellDistinct", byte.class, byte.class);
        Method lengthMismatch = TestWrapper.class.getMethod("lengthMismatch");
        Method deoptReconstruct = TestWrapper.class.getMethod("deoptReconstruct");
        Method[] allTargets = {byteEqual, byteDiffer, charEqual, sameCells,
                paramCell, paramCellDistinct, lengthMismatch, deoptReconstruct};

        PEATestUtils.behaviorRun(WRAPPER, allTargets).runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run =
                PEATestUtils.shapeRun(WRAPPER, allTargets).run()) {
            assertFolded(run, byteEqual, true);
            assertFolded(run, byteDiffer, true);
            assertFolded(run, charEqual, true);
            assertFolded(run, sameCells, true);
            // The length check folds before PEA and the comparison block is
            // gone, so there is no memcmp left for PEA to fold.
            assertFolded(run, lengthMismatch, false);
            // Both arrays stay virtual across the call carrying the deopt
            // state and still fold the comparison after it.
            assertFolded(run, deoptReconstruct, true);
            // Two runtime first cells decide nothing, but the constant second
            // cells differ, which settles the comparison as not equal.
            assertFolded(run, paramCellDistinct, true);
            assertConservative(run, paramCell);
        }
    }

    private static void assertFolded(PEATestUtils.RunResult run, Method target,
                                     boolean expectReplaceCall) throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertEquals(before.peaAllocCount(), 2,
                target + ": two source arrays before PEA");
        Asserts.assertTrue(after.allocationBCIs().isEmpty(),
                target + ": both arrays eliminated");
        after.assertAbsent("jeandle.memcmp");
        after.assertAbsent("jeandle.new_array");
        after.assertAbsent("poison");
        Asserts.assertTrue(report.maxNeverEscapes() >= 2,
                target + ": both arrays NeverEscape in some round");
        // Bind the fold to its callee: the comparison is replaced exactly once
        // by PEA (a length mismatch resolved before PEA leaves no memcmp to
        // fold), and no arraylength or null-check replacement counts for it.
        Asserts.assertEquals(replaceCallCount(report, "jeandle.memcmp"),
                expectReplaceCall ? 1L : 0L,
                target + ": jeandle.memcmp folds by a ReplaceCall effect");
        report.assertFinalTransformIdle();
        assertVerifierShape(run, report, target);
    }

    /** ReplaceCall effects over the whole report whose target calls {@code callee}. */
    private static long replaceCallCount(PEATestUtils.PEAReport report, String callee) {
        return report.rounds().stream()
                .mapToLong(round -> round.effectCount("ReplaceCall", callee))
                .sum();
    }

    private static void assertConservative(PEATestUtils.RunResult run, Method target)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertEquals(before.peaAllocCount(), 2,
                target + ": two source arrays before PEA");
        // The comparison reached PEA with virtual operands and was kept.
        after.assertPresent("jeandle.memcmp");
        after.assertPresent("jeandle.new_array");
        after.assertAbsent("poison");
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
        private static final String EXPECTED_DIGEST = "328a13941f7f3821";

        private static final Method DEOPT_TARGET = target();

        public static void main(String[] args) throws Exception {
            // The targets are compiled before their first execution; classes
            // they reference must be initialized by then, or Jeandle compiles
            // the references to initialization traps instead of real code.
            Arrays.equals(new byte[0], new byte[0]);
            Arrays.equals(new char[0], new char[0]);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x9E3779B97F4A7C15L;
            digest = mix(digest, byteEqual() ? 1 : 0);
            digest = mix(digest, byteDiffer() ? 1 : 0);
            digest = mix(digest, charEqual() ? 1 : 0);
            digest = mix(digest, sameCells((byte) 5) ? 1 : 0);
            digest = mix(digest, paramCell((byte) 3, (byte) 4) ? 1 : 0);
            digest = mix(digest, paramCell((byte) 3, (byte) 3) ? 1 : 0);
            digest = mix(digest, paramCellDistinct((byte) 3, (byte) 4) ? 1 : 0);
            digest = mix(digest, lengthMismatch() ? 1 : 0);
            digest = mix(digest, deoptReconstruct() ? 1 : 0);

            String payload = Long.toUnsignedString(digest, 16);
            if (EXPECTED_DIGEST != null) {
                Asserts.assertEquals(payload, EXPECTED_DIGEST, "behavior digest");
            }
            System.out.println("PEA-RESULT:" + payload);
        }

        public static boolean byteEqual() {
            byte[] a = new byte[] {1, 2, 3, 4};
            byte[] b = new byte[] {1, 2, 3, 4};
            return Arrays.equals(a, b);
        }

        public static boolean byteDiffer() {
            byte[] a = new byte[] {1, 2, 3, 4};
            byte[] b = new byte[] {1, 2, 3, 9};
            return Arrays.equals(a, b);
        }

        public static boolean charEqual() {
            char[] a = new char[] {'j', 'e', 'a', 'n'};
            char[] b = new char[] {'j', 'e', 'a', 'n'};
            return Arrays.equals(a, b);
        }

        public static boolean sameCells(byte v) {
            byte[] a = new byte[4];
            byte[] b = new byte[4];
            a[0] = v;
            b[0] = a[0];
            return Arrays.equals(a, b);
        }

        public static boolean paramCell(byte v, byte w) {
            byte[] a = new byte[4];
            byte[] b = new byte[4];
            a[0] = v;
            b[0] = w;
            return Arrays.equals(a, b);
        }

        public static boolean paramCellDistinct(byte v, byte w) {
            byte[] a = new byte[4];
            byte[] b = new byte[4];
            a[0] = v;
            b[0] = w;
            a[1] = 1;
            b[1] = 5;
            return Arrays.equals(a, b);
        }

        public static boolean lengthMismatch() {
            byte[] a = new byte[4];
            byte[] b = new byte[8];
            return Arrays.equals(a, b);
        }

        public static boolean deoptReconstruct() {
            byte[] a = new byte[4];
            byte[] b = new byte[4];
            a[0] = 1;
            a[1] = 2;
            b[0] = 1;
            b[1] = 2;
            requestDeopt();
            return Arrays.equals(a, b);
        }

        private static void requestDeopt() {
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(DEOPT_TARGET, 2);
            if (!evidence.frameDeoptimized()
                    || evidence.compilationLevel() != 4
                    || evidence.markedNMethods() != 1) {
                throw new AssertionError("exact active-frame deopt evidence");
            }
        }

        private static Method target() {
            try {
                return TestWrapper.class.getMethod("deoptReconstruct");
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ Integer.toUnsignedLong(value), 17)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
