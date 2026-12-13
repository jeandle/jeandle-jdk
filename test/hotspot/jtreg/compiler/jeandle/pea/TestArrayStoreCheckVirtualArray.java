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
 * @summary PEA specializes aastore predicates while preserving the failure BCI and array contents
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:-UseCompressedOops
 *      compiler.jeandle.pea.TestArrayStoreCheckVirtualArray
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:+UseCompressedOops
 *      -XX:+UseCompressedClassPointers compiler.jeandle.pea.TestArrayStoreCheckVirtualArray
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;

public class TestArrayStoreCheckVirtualArray {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestArrayStoreCheckVirtualArray$TestWrapper";
    private static final String ARRAY_STORE_CHECK = "@jeandle.array_store_check";
    private static final String NEW_ARRAY = "@jeandle.new_array";
    private static final String NEW_INSTANCE = "@jeandle.new_instance";
    private static final String LOWERED_NEW_ARRAY = "@new_array";
    private static final String LOWERED_NEW_INSTANCE = "@new_instance";
    private static final Pattern DEOPT_BCI = Pattern.compile(
            "\\\"deopt\\\"\\(i64 0, i32 (-?\\d+), i32 \\1,");
    private static final Pattern ARRAY_CHECK_PASS_BCI = Pattern.compile(
            "label %bci_(\\d+)_array_store_check_pass");
    private static final Pattern CONDITIONAL_BRANCH = Pattern.compile(
            "^br i1 (%[-A-Za-z$._0-9]+|\"[^\"]*\"), label %(\\S+), label %(\\S+)");
    // The fold compares the decoded reference, which is wide in every layout.
    private static final Pattern NULL_TEST = Pattern.compile(
            "^%([-A-Za-z$._0-9]+|\"[^\"]*\") = icmp eq ptr addrspace\\(1\\) \\S+, null$");

    public static void main(String[] args) throws Exception {
        Method stringAndNull = TestWrapper.class.getMethod("testStringAndNull");
        Method component = TestWrapper.class.getMethod("testComponentArray",
                TestWrapper.Impl.class);
        Method covariance = TestWrapper.class.getMethod("testCompatibleCovariance",
                String.class);
        Method incompatible = TestWrapper.class.getMethod("testExactIncompatible");
        Method unknown = TestWrapper.class.getMethod("testUnknownValue", Object.class);
        Method materialized = TestWrapper.class.getMethod("testMaterializedArray", Object.class);
        Method primitive = TestWrapper.class.getMethod("testPrimitiveArray");
        Method disjoint = TestWrapper.class.getMethod("testDisjointExactValue", boolean.class);
        Method unrelated = TestWrapper.class.getMethod("testUnrelatedBound", TestWrapper.Box.class);
        Method objectComponent = TestWrapper.class.getMethod("testObjectComponentUnknownValue");
        Method[] targets = {stringAndNull, component, covariance, incompatible,
                unknown, materialized, primitive, disjoint, unrelated, objectComponent};
        // A child VM inherits neither this VM's heap size nor its compressed
        // reference layout; the layout under test is passed to it explicitly.
        String[] layout = {
                "-Xmx256m",
                PEATestUtils.useCompressedOops() ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops",
                PEATestUtils.useCompressedClassPointers()
                        ? "-XX:+UseCompressedClassPointers" : "-XX:-UseCompressedClassPointers"};

        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, targets)
                .extraFlags(layout).run()) {
            assertCompatibleVirtual(run, stringAndNull, 1, 3, 3);
            assertCompatibleVirtual(run, component, 1, 1, 1);
            assertCompatibleVirtual(run, covariance, 1, 2, 2);
            assertVirtualArrayFailure(run, incompatible, 2, false);
            assertVirtualArrayFailure(run, unknown, 1, true);
            assertNullTestPredicate(run, disjoint, 1);
            assertNullTestPredicate(run, unrelated, 0);
            assertObjectComponentUnknownValue(run, objectComponent);
            assertConservative(run, materialized, 1, 2, 1);
            assertPrimitiveControl(run, primitive);
        }

        PEATestUtils.behaviorRun(WRAPPER, targets).extraFlags(layout).runPEAOnOffEquivalent();
    }

    private static void assertCompatibleVirtual(PEATestUtils.RunResult run, Method target,
                                                int allocations, int sourceChecks,
                                                int sourceStores)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.PEARound first = report.round(0);
        assertRound0Stats(report, target, allocations, 0, 0);
        Asserts.assertEquals(first.before().peaAllocCount(), allocations,
                target + ": source allocations");
        first.before().assertLineCount(ARRAY_STORE_CHECK, sourceChecks);
        first.before().assertLineCount("store atomic", sourceStores);
        Asserts.assertEquals(effectCount(first, "EliminateAllocation"), allocations,
                target + ": allocation elimination effects");
        Asserts.assertEquals(effectTargetCount(first, "ReplaceCall", ARRAY_STORE_CHECK),
                sourceChecks,
                target + ": store-check replacement effects");
        Asserts.assertEquals(effectTargetCount(first, "EliminateStore", "store atomic"),
                sourceStores, target + ": element-store effects");
        // GVN legitimately folds simple array-element load-after-store (e.g.
        // array[0]=X; array[0]==X) before PEA runs when no intervening clobber
        // exists, so the element-load count visible to PEA is not fixed by the
        // source shape. Verify PEA replaces every element load that reaches it.
        int sourceLoads = first.before().lineCount("load atomic");
        Asserts.assertEquals(effectTargetCount(first, "ReplaceLoad", "load atomic"),
                sourceLoads, target + ": element-load effects");

        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertEquals(after.peaAllocCount(), 0, target + ": PEA-final allocations");
        after.assertAbsent(ARRAY_STORE_CHECK);
        after.assertAbsent("store atomic");
        after.assertAbsent("load atomic");
        PEATestUtils.IRBody finalIR = run.finalIR(target);
        Asserts.assertEquals(finalIR.loweredAllocCount(), 0,
                target + ": final dump allocations");
        finalIR.assertAbsent("store atomic");
        finalIR.assertAbsent("load atomic");
    }

    private static void assertVirtualArrayFailure(PEATestUtils.RunResult run, Method target,
                                                  int allocations, boolean dynamicValue)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), allocations);
        List<Integer> checks = arrayStoreCheckBCIs(before);
        Asserts.assertEquals(checks.size(), 2);
        PEATestUtils.IRBody after = report.finalAfter();
        after.assertAbsent(ARRAY_STORE_CHECK);
        Asserts.assertEquals(after.peaAllocCount(), 0, target + ": local allocations");
        after.assertLineCount("@jeandle.check_nullable_value", dynamicValue ? 1 : 0);
        Asserts.assertFalse(after.callOccurrencesAtBCI(
                "llvm.experimental.deoptimize.i32", checks.get(1)).isEmpty(),
                target + ": failed aastore resumes at its original BCI");
    }

    // A value type disjoint from the component type leaves only the
    // null test: no Klass is needed to reject every non-null value.
    private static void assertNullTestPredicate(PEATestUtils.RunResult run, Method target,
                                                int valueAllocations)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), valueAllocations + 1, target + ": source allocations");
        before.assertLineCount(ARRAY_STORE_CHECK, 2);
        PEATestUtils.IRBody after = report.finalAfter();
        after.assertAbsent(ARRAY_STORE_CHECK);
        after.assertAbsent("@jeandle.check_nullable_value");
        after.assertAbsent("@jeandle.check_array_component");
        assertNullTestDecidesStoreCheck(after, target);
        // The array stays virtual. A value allocation merged with null is
        // kept alive by the failing state of the store.
        after.assertAbsent("@jeandle.new_array");
        Asserts.assertEquals(after.peaAllocCount(), valueAllocations, target + ": value allocations");
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), valueAllocations,
                target + ": final dump allocation");
    }

    // Only the branch of the store check tells which test replaced it: the
    // source has its own null test of the stored element.
    private static void assertNullTestDecidesStoreCheck(PEATestUtils.IRBody after,
                                                        Method target) {
        List<String> conditions = new ArrayList<>();
        for (String line : after.lines()) {
            Matcher branch = CONDITIONAL_BRANCH.matcher(line.trim());
            if (branch.find() && (branch.group(2).contains("_array_store_check_fail")
                    || branch.group(3).contains("_array_store_check_fail"))) {
                conditions.add(branch.group(1));
            }
        }
        Asserts.assertEquals(conditions.size(), 1, target + ": store-check branches");
        String condition = conditions.get(0);
        String definition = "undefined";
        for (String line : after.lines()) {
            String trimmed = line.trim();
            Matcher test = NULL_TEST.matcher(trimmed);
            if (test.matches() && condition.equals("%" + test.group(1))) {
                return;
            }
            if (trimmed.startsWith(condition + " =")) {
                definition = trimmed;
            }
        }
        Asserts.fail(target + ": the store check must be decided by a null test of the value, "
                + "not by: " + definition);
    }

    // A java.lang.Object component accepts every reference, null included:
    // both checks fold although the type of the value is unknown, and no
    // null test and no component query is left in their place.
    private static void assertObjectComponentUnknownValue(PEATestUtils.RunResult run,
                                                          Method target) throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.PEARound first = report.round(0);
        assertRound0Stats(report, target, 1, 0, 0);
        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), 1, target + ": source allocations");
        before.assertLineCount(ARRAY_STORE_CHECK, 2);
        Asserts.assertEquals(effectTargetCount(first, "ReplaceCall", ARRAY_STORE_CHECK), 2,
                target + ": store-check replacement effects");
        Asserts.assertEquals(effectCount(first, "EliminateAllocation"), 1,
                target + ": allocation elimination effects");
        PEATestUtils.IRBody after = report.finalAfter();
        after.assertAbsent(ARRAY_STORE_CHECK);
        after.assertAbsent("@jeandle.check_nullable_value");
        after.assertAbsent("@jeandle.check_array_component");
        after.assertAbsent("store atomic");
        // The element load gives the stored value back; the two volatile
        // loads of the value remain.
        Asserts.assertEquals(effectTargetCount(first, "ReplaceLoad", "load atomic"), 1,
                target + ": element-load effects");
        after.assertLineCount("load atomic", 2);
        Asserts.assertEquals(after.peaAllocCount(), 0, target + ": PEA-final allocations");
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0,
                target + ": final dump allocation");
    }

    private static void assertConservative(PEATestUtils.RunResult run, Method target,
                                           int allocations, int sourceChecks,
                                           int finalChecks)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.PEARound first = report.round(0);
        Asserts.assertTrue(first.hasStats(), target + ": missing round-0 PEA stats");
        Asserts.assertEquals(first.neverEscapes() + first.partiallyEscapes()
                        + first.alwaysEscapes(), allocations,
                target + ": classified source allocations");
        Asserts.assertEquals(report.round0Before().peaAllocCount(), allocations,
                target + ": source allocations before PEA");
        report.round0Before().assertLineCount(ARRAY_STORE_CHECK, sourceChecks);
        Asserts.assertEquals(effectCount(first, "EliminateAllocation"), allocations,
                target + ": analyzed source allocations");
        Asserts.assertEquals(effectCount(first, "Materialize"), allocations,
                target + ": use-point materializations");
        Asserts.assertEquals(report.finalAfter().peaAllocCount(), allocations,
                target + ": original allocations retained after PEA");
        report.finalAfter().assertLineCount(ARRAY_STORE_CHECK, finalChecks);
        assertOnlyLastSourceCheckRetained(report.round0Before(), report.finalAfter(), target);
        assertOrigAllocationsRetained(run.frontendIR(target), report.finalAfter(),
                allocations, target);
        assertLoweredOrigAllocationsRetained(run.frontendIR(target), run.finalIR(target),
                allocations, target);
    }

    private static void assertPrimitiveControl(PEATestUtils.RunResult run, Method target)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        assertRound0Stats(report, target, 1, 0, 0);
        Asserts.assertEquals(report.round0Before().peaAllocCount(), 1,
                target + ": primitive source allocation");
        report.round0Before().assertAbsent(ARRAY_STORE_CHECK);
        report.round0Before().assertLineCount("store atomic", 3);
        report.round0Before().assertLineCount("load atomic", 0);
        Asserts.assertEquals(effectCount(report.round(0), "EliminateAllocation"), 1,
                target + ": primitive allocation elimination effect");
        Asserts.assertEquals(effectTargetCount(report.round(0), "EliminateStore",
                "store atomic"), 3, target + ": primitive element-store effects");
        Asserts.assertEquals(report.finalAfter().peaAllocCount(), 0,
                target + ": primitive allocation after PEA");
        report.finalAfter().assertAbsent(ARRAY_STORE_CHECK);
        report.finalAfter().assertAbsent("store atomic");
        report.finalAfter().assertAbsent("load atomic");
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0,
                target + ": primitive final dump allocation");
        run.finalIR(target).assertAbsent("store atomic");
        run.finalIR(target).assertAbsent("load atomic");
    }

    private static void assertOrigAllocationsRetained(PEATestUtils.IRBody before,
                                                       PEATestUtils.IRBody after,
                                                       int expected, Method target) {
        List<Integer> sourceBCIs = allocationBCIs(before, NEW_ARRAY, NEW_INSTANCE);
        List<Integer> finalBCIs = allocationBCIs(after, NEW_ARRAY, NEW_INSTANCE);
        Asserts.assertEquals(sourceBCIs.size(), expected,
                target + ": source allocation BCI count");
        Asserts.assertEquals(finalBCIs, sourceBCIs,
                target + ": retained allocations must be the source OrigAllocs in source order");
    }

    private static void assertLoweredOrigAllocationsRetained(PEATestUtils.IRBody before,
                                                              PEATestUtils.IRBody lowered,
                                                              int expected, Method target) {
        List<Integer> sourceBCIs = allocationBCIs(before, NEW_ARRAY, NEW_INSTANCE);
        List<Integer> loweredBCIs = allocationBCIs(lowered,
                LOWERED_NEW_ARRAY, LOWERED_NEW_INSTANCE);
        Asserts.assertEquals(sourceBCIs.size(), expected,
                target + ": source allocation BCI count");
        Asserts.assertEquals(loweredBCIs, sourceBCIs,
                target + ": lowered allocations must preserve source BCI and order");
    }

    private static void assertOnlyLastSourceCheckRetained(PEATestUtils.IRBody before,
                                                           PEATestUtils.IRBody after,
                                                           Method target) {
        List<Integer> sourceBCIs = arrayStoreCheckBCIs(before);
        List<Integer> finalBCIs = arrayStoreCheckBCIs(after);
        Asserts.assertFalse(sourceBCIs.isEmpty(), target + ": missing source store check BCI");
        Asserts.assertEquals(finalBCIs, List.of(sourceBCIs.get(sourceBCIs.size() - 1)),
                target + ": PEA must retain the unknown/incompatible store check, "
                        + "not a prior compatible check");
    }

    private static List<Integer> arrayStoreCheckBCIs(PEATestUtils.IRBody body) {
        ArrayList<Integer> result = new ArrayList<>();
        List<String> lines = body.lines();
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).contains(ARRAY_STORE_CHECK)) {
                continue;
            }
            Integer bci = null;
            for (int j = i; j < Math.min(lines.size(), i + 4); j++) {
                Matcher matcher = ARRAY_CHECK_PASS_BCI.matcher(lines.get(j));
                if (matcher.find()) {
                    bci = Integer.parseInt(matcher.group(1));
                    break;
                }
            }
            if (bci == null) {
                throw new AssertionError(body.methodId()
                        + ": array store check lacks a BCI-labelled pass successor");
            }
            result.add(bci);
        }
        return List.copyOf(result);
    }

    private static List<Integer> allocationBCIs(PEATestUtils.IRBody body, String... callees) {
        ArrayList<Integer> result = new ArrayList<>();
        for (String line : body.lines()) {
            boolean allocation = false;
            for (String callee : callees) {
                allocation |= line.contains(callee);
            }
            if (!allocation) {
                continue;
            }
            Matcher matcher = DEOPT_BCI.matcher(line);
            if (!matcher.find()) {
                throw new AssertionError(body.methodId() + ": allocation lacks a source BCI: "
                        + line);
            }
            result.add(Integer.parseInt(matcher.group(1)));
        }
        return List.copyOf(result);
    }

    private static int effectCount(PEATestUtils.PEARound round, String kind) {
        return (int) round.effects().stream().filter(effect -> effect.kind().equals(kind)).count();
    }

    private static int effectTargetCount(PEATestUtils.PEARound round, String kind,
                                         String targetSubstring) {
        return (int) round.effects().stream()
                .filter(effect -> effect.kind().equals(kind))
                .filter(effect -> effect.detail().contains(targetSubstring))
                .count();
    }

    private static void assertRound0Stats(PEATestUtils.PEAReport report, Method target,
                                          int never, int partial, int always) {
        PEATestUtils.PEARound first = report.round(0);
        Asserts.assertTrue(first.hasStats(), target + ": missing round-0 PEA stats");
        Asserts.assertEquals(first.neverEscapes(), never, target + ": NeverEscapes");
        Asserts.assertEquals(first.partiallyEscapes(), partial, target + ": PartiallyEscapes");
        Asserts.assertEquals(first.alwaysEscapes(), always, target + ": AlwaysEscapes");
    }

    public static class TestWrapper {
        public interface Component {
        }

        public static class Impl implements Component {
        }

        public static class Box {
            public int x;
        }

        public static final class Tag {
            final int id;

            Tag(int id) {
                this.id = id;
            }
        }

        private static String[] published;
        // Read through a volatile field, so nothing is known about its type.
        private static volatile Object pending;

        public static void main(String[] args) throws Exception {
            new Impl();
            new Box();
            new Tag(1);
            published = null;
            pending = null;
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x13198A2E03707344L;
            int stringAndNull = testStringAndNull();
            Impl implementation = new Impl();
            int component = testComponentArray(implementation);
            int covariance = testCompatibleCovariance("covariant");
            int incompatible = testExactIncompatible();
            int unknownCompatible = testUnknownValue("unknown-compatible");
            int unknownNull = testUnknownValue(null);
            int unknownIncompatible = testUnknownValue(new Box());
            int materializedCompatible = testMaterializedArray("materialized-compatible");
            int materializedNull = testMaterializedArray(null);
            int materializedIncompatible = testMaterializedArray(new Box());
            int primitive = testPrimitiveArray();
            int disjointNull = testDisjointExactValue(true);
            int disjointTag = testDisjointExactValue(false);
            Asserts.assertEquals(disjointNull, 84);
            Asserts.assertEquals(disjointTag, 85);
            int unrelatedNull = testUnrelatedBound(null);
            int unrelatedBox = testUnrelatedBound(new Box());
            Asserts.assertEquals(unrelatedNull, 86);
            Asserts.assertEquals(unrelatedBox, 87);
            Object storedNull = testObjectComponentUnknownValue();
            Box box = new Box();
            pending = box;
            Object storedBox = testObjectComponentUnknownValue();
            pending = null;
            Asserts.assertNull(storedNull, "a null value of unknown type");
            Asserts.assertSame(storedBox, box, "a non-null value of unknown type");
            int objectComponent = (storedNull == null ? 1 : 0) + (storedBox == box ? 10 : 0);
            Asserts.assertEquals(objectComponent, 11);

            Asserts.assertEquals(stringAndNull, 6);
            Asserts.assertEquals(component, 17);
            Asserts.assertEquals(covariance, 71);
            Asserts.assertEquals(incompatible, 73);
            Asserts.assertEquals(unknownCompatible, 81);
            Asserts.assertEquals(unknownNull, 82);
            Asserts.assertEquals(unknownIncompatible, 83);
            Asserts.assertEquals(materializedCompatible, 91);
            Asserts.assertEquals(materializedNull, 92);
            Asserts.assertEquals(materializedIncompatible, 93);
            Asserts.assertEquals(primitive, 10);

            for (int value : new int[] {stringAndNull, component, covariance, incompatible,
                    unknownCompatible, unknownNull, unknownIncompatible,
                    materializedCompatible, materializedNull, materializedIncompatible,
                    primitive, disjointNull, disjointTag, unrelatedNull, unrelatedBox, objectComponent}) {
                digest = mix(digest, value);
            }
            System.out.println("PEA-RESULT:" + Long.toUnsignedString(digest, 16));
        }

        public static int testStringAndNull() {
            String[] array = new String[3];
            array[0] = "aa";
            array[1] = null;
            array[2] = "b";
            return array[0].length() + (array[1] == null ? 3 : 0) + array[2].length();
        }

        public static int testComponentArray(Impl value) {
            Component[] array = new Component[1];
            array[0] = value;
            return array[0] == value ? 17 : -17;
        }

        public static int testCompatibleCovariance(String value) {
            Object[] array = new String[1];
            array[0] = "sentinel";
            array[0] = value;
            return array[0] == value ? 71 : -71;
        }

        public static int testExactIncompatible() {
            Object[] array = new String[1];
            Object sentinel = "exact-sentinel";
            array[0] = sentinel;
            Box incompatible = new Box();
            try {
                array[0] = incompatible;
                return -73;
            } catch (ArrayStoreException expected) {
                return array[0] == sentinel ? 73 : -730;
            }
        }

        public static int testUnknownValue(Object value) {
            Object[] array = new String[1];
            Object sentinel = "unknown-sentinel";
            array[0] = sentinel;
            try {
                array[0] = value;
                if (array[0] != value) {
                    return -810;
                }
                return value == null ? 82 : 81;
            } catch (ArrayStoreException expected) {
                return array[0] == sentinel ? 83 : -830;
            }
        }

        public static int testMaterializedArray(Object value) {
            String[] concrete = new String[1];
            Object[] array = concrete;
            Object sentinel = "materialized-sentinel";
            array[0] = sentinel;
            published = concrete;
            try {
                array[0] = value;
                if (published[0] != value) {
                    return -910;
                }
                return value == null ? 92 : 91;
            } catch (ArrayStoreException expected) {
                return published[0] == sentinel ? 93 : -930;
            }
        }

        // Tag is final and unrelated to String: only null can be stored.
        public static int testDisjointExactValue(boolean asNull) {
            String[] strings = new String[1];
            Object[] array = strings;
            Object sentinel = "disjoint-sentinel";
            array[0] = sentinel;
            Tag value = asNull ? null : new Tag(5);
            try {
                array[0] = value;
                return array[0] == null ? 84 : -840;
            } catch (ArrayStoreException expected) {
                return array[0] == sentinel ? 85 : -850;
            }
        }

        // Box need not be exact. No subclass can also be a String.
        public static int testUnrelatedBound(Box value) {
            Object[] array = new String[1];
            Object sentinel = "unrelated-sentinel";
            array[0] = sentinel;
            try {
                array[0] = value;
                return array[0] == null ? 86 : -86;
            } catch (ArrayStoreException expected) {
                return array[0] == sentinel ? 87 : -87;
            }
        }

        // Every reference, null included, is an instance of a java.lang.Object
        // component: both checks fold although the type of the value is unknown.
        public static Object testObjectComponentUnknownValue() {
            Object[] array = new Object[2];
            array[0] = pending;
            array[1] = pending;
            return array[0];
        }

        public static int testPrimitiveArray() {
            int[] array = new int[3];
            array[0] = 2;
            array[1] = 3;
            array[2] = 5;
            return array[0] + array[1] + array[2];
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ (value & 0xFFFF_FFFFL), 7)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
