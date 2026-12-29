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
 * Any additional copyright or license notices pertaining to this file
 * may be found at http://openjdk.org/legal.html.
 */

/*
 * @test
 * @summary PEA folds String.equals over two local Latin-1 Strings built from
 *          char[] literals longer than the former 16-cell scalar limit. The
 *          compressing constructor (jeandle.string_compress into the virtual
 *          value array), its length-guard icmp and PHI, and the
 *          jeandle.string_equals emitted for StringLatin1.equals with its
 *          select-guarded count all resolve within the default PEA rounds:
 *          equal contents fold to true, a differing last cell folds to false,
 *          and the Strings, their char[] sources and both value arrays are
 *          eliminated.
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAStringEquals
 */

package compiler.jeandle.pea;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;

import jdk.test.lib.Asserts;

public class TestPEAStringEquals {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAStringEquals$TestWrapper";

    public static void main(String[] args) throws Exception {
        PEATestUtils.assertPhiParserContracts();

        Method equal20 = TestWrapper.class.getMethod("latin1Equal20");
        Method differLast20 = TestWrapper.class.getMethod("latin1DifferLast20");
        Method[] allTargets = {equal20, differLast20};

        // The targets compile before their first execution, so without a
        // profile every JDK call site is cold and the default size heuristics
        // leave String.equals and the compressing String constructor as real
        // calls. A hot String.equals is inlined in practice; force the same
        // here so the frontend's jeandle.string_equals reaches PEA.
        Class<?> utf16 = Class.forName("java.lang.StringUTF16");
        Class<?> latin1 = Class.forName("java.lang.StringLatin1");
        Executable[] inlined = {
            String.class.getMethod("equals", Object.class),
            utf16.getDeclaredMethod("compress", char[].class, int.class, int.class),
            utf16.getDeclaredMethod("compress", char[].class, int.class,
                    byte[].class, int.class, int.class),
            latin1.getDeclaredMethod("equals", byte[].class, byte[].class)};

        PEATestUtils.RunBuilder behavior = PEATestUtils.behaviorRun(WRAPPER, allTargets);
        PEATestUtils.RunBuilder shape = PEATestUtils.shapeRun(WRAPPER, allTargets);
        for (Executable executable : inlined) {
            behavior.inline(executable);
            shape.inline(executable);
        }
        behavior.runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run = shape.run()) {
            assertFolded(run, equal20);
            assertFolded(run, differLast20);
        }
    }

    private static void assertFolded(PEATestUtils.RunResult run, Method target)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        PEATestUtils.IRBody after = report.finalAfter();
        // Two Strings, their two char[] sources and the two compressed value
        // arrays (the UTF-16 fallback arrays sit on the dead side of the
        // constructor's null check).
        Asserts.assertTrue(before.peaAllocCount() >= 6,
                target + ": two Strings, two char[] sources and two value arrays before PEA (got "
                        + before.peaAllocCount() + ")");
        before.assertPresent("jeandle.string_equals");
        before.assertPresent("jeandle.string_compress");
        Asserts.assertTrue(after.allocationBCIs().isEmpty(),
                target + ": every allocation eliminated");
        after.assertAbsent("jeandle.string_equals");
        after.assertAbsent("jeandle.string_compress");
        after.assertAbsent("jeandle.new_instance");
        after.assertAbsent("jeandle.new_array");
        after.assertAbsent("poison");
        Asserts.assertTrue(report.maxNeverEscapes() >= 6,
                target + ": all six objects NeverEscape in some round");
        // Bind each fold to its callee: the two compress results and the
        // comparison are each replaced exactly once across the rounds, and no
        // arraylength or null-check replacement counts for them.
        Asserts.assertEquals(replaceCallCount(report, "jeandle.string_compress"), 2L,
                target + ": both compress results fold by ReplaceCall effects");
        Asserts.assertEquals(replaceCallCount(report, "jeandle.string_equals"), 1L,
                target + ": the comparison folds by a ReplaceCall effect");
        report.assertFinalTransformIdle();
        assertVerifierShape(run, report, target);
    }

    /** ReplaceCall effects over the whole report whose target calls {@code callee}. */
    private static long replaceCallCount(PEATestUtils.PEAReport report, String callee) {
        return report.rounds().stream()
                .mapToLong(round -> round.effectCount("ReplaceCall", callee))
                .sum();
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
        private static final String EXPECTED_DIGEST = "2df03da90d20724f";

        public static void main(String[] args) throws Exception {
            // The targets are compiled before their first execution; classes
            // they reference must be initialized by then, or Jeandle compiles
            // the references to initialization traps instead of real code.
            new String(new char[] {'x'}).equals(new String(new char[] {'x'}));
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x9E3779B97F4A7C15L;
            digest = mix(digest, latin1Equal20() ? 1 : 0);
            digest = mix(digest, latin1DifferLast20() ? 1 : 0);

            String payload = Long.toUnsignedString(digest, 16);
            System.out.println("PEA-RESULT:" + payload);
            Asserts.assertEquals(payload, EXPECTED_DIGEST, "behavior digest");
        }

        public static boolean latin1Equal20() {
            String a = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            String b = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            return a.equals(b);
        }

        public static boolean latin1DifferLast20() {
            String a = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            String b = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 'u'});
            return a.equals(b);
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ Integer.toUnsignedLong(value), 17)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
