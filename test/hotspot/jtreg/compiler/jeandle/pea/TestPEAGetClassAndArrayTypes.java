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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary getClass and arraylength folding: Object.getClass() on a fresh
 *          object folds to the exact Class mirror without materializing, for
 *          instances, subclasses and arrays; field access around getClass still
 *          folds. The Class-mirror identity and array-class exactness match
 *          Java semantics.
 *          Queries after merging distinct fresh objects use their per-path
 *          array lengths and exact classes; the fold runs ahead of PEA, whose
 *          first round receives them.
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestPEAGetClassAndArrayTypes
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;

public class TestPEAGetClassAndArrayTypes {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAGetClassAndArrayTypes$TestWrapper";
    private static final Pattern CLASS_HANDLE = Pattern.compile("@oop_handle_java\\.lang\\.Class_[0-9]+");

    public static void main(String[] args) throws Exception {
        PEATestUtils.assertPhiParserContracts();

        Method exact = TestWrapper.class.getMethod("getClassPojoExact");
        Method sub = TestWrapper.class.getMethod("getClassSubVsSuper");
        Method iface = TestWrapper.class.getMethod("getClassVsInterface");
        Method primArr = TestWrapper.class.getMethod("getClassPrimitiveArray");
        Method objArr = TestWrapper.class.getMethod("getClassObjectArray");
        Method ifaceArr = TestWrapper.class.getMethod("getClassInterfaceArray");
        Method fields = TestWrapper.class.getMethod("fieldsAroundGetClass", boolean.class);
        Method lengthPhi = TestWrapper.class.getMethod("lengthPhi", boolean.class);
        Method classPhi = TestWrapper.class.getMethod("classPhi", boolean.class);
        Method typePhi = TestWrapper.class.getMethod("typePhi", boolean.class);
        Method lengthLoopPhi = TestWrapper.class.getMethod("lengthLoopPhi", boolean.class);
        Method classLoopPhi = TestWrapper.class.getMethod("classLoopPhi", boolean.class);
        Method uniform = TestWrapper.class.getMethod("uniformCycle", int.class);
        Method deoptPhi = TestWrapper.class.getMethod("deoptPhi", boolean.class);
        Method requestDeopt = TestWrapper.class.getDeclaredMethod("requestDeopt");
        Method[] targets = {exact, sub, iface, primArr, objArr, ifaceArr, fields,
                            lengthPhi, classPhi, typePhi, deoptPhi,
                            lengthLoopPhi, classLoopPhi, uniform};

        PEATestUtils.behaviorRun(WRAPPER, targets).dontinline(requestDeopt).runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run =
                PEATestUtils.shapeRun(WRAPPER, targets).dontinline(requestDeopt).run()) {
            assertGetClassFolded(run, exact, 1);
            assertGetClassFolded(run, sub, 1);
            assertGetClassFolded(run, iface, 2);
            assertGetClassFolded(run, primArr, 1);
            assertGetClassFolded(run, objArr, 1);
            assertGetClassFolded(run, ifaceArr, 2);
            assertGetClassFolded(run, fields, 1);
            // The query of a merge of distinct fresh objects is folded ahead
            // of PEA's first round: the length and constant-field folding that
            // run before it hand PEA the per-path lengths and classes in place
            // of the query, so no PEA effect replaces the call. Each merge
            // states that no query reaches the first round, that every
            // per-path property is a value of the merge, and what PEA does
            // with the allocations.
            assertMergeFolded(run, lengthPhi, 0, 0, 0, 0, "10", "20");
            assertMergeFolded(run, classPhi, 2, 2, 0, 0);
            assertMirrorMerge(run, classPhi);
            assertMergeFolded(run, typePhi, 2, 2, 0, 0);
            // A merge that the loop carries across its backedge is not one
            // virtual object: its reference is live in the deoptimization
            // state of the safepoint poll in the loop, so the allocations of
            // the body are materialized again.
            assertMergeFolded(run, lengthLoopPhi, 2, 2, 2, 2, "5", "10", "20");
            assertMergeFolded(run, classLoopPhi, 3, 3, 2, 2);
            assertMirrorMerge(run, classLoopPhi);
            assertMirrorMerge(run, deoptPhi);
            var cycle = run.report(uniform).round0Before();
            cycle.assertAbsent("jeandle.arraylength");
            assertMergedValue(cycle, uniform, "4");
            Asserts.assertEquals(cycle.peaAllocCount(), 2, "both arrays can be published");
            PEATestUtils.IRBody live = run.report(deoptPhi).finalAfter();
            live.assertAbsent("jeandle.get_class");
            Asserts.assertEquals(live.peaAllocCount(), 2, "both returned identities remain available");
        }
    }

    /**
     * The query of a merge of allocations never reaches PEA, so its fold is
     * asserted on what the first round receives: no query, {@code source}
     * allocations, and {@code properties} as values of the merge. PEA then
     * eliminates {@code eliminated} of the allocations, materializes
     * {@code materialized} of them again, and the final IR keeps
     * {@code retained}.
     */
    private static void assertMergeFolded(PEATestUtils.RunResult run, Method target,
                                          int source, long eliminated, long materialized,
                                          int retained, String... properties)
            throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        assertNoQuery(before, target);
        Asserts.assertEquals(before.peaAllocCount(), source,
                target + ": allocations before the first round");
        for (String property : properties) {
            assertMergedValue(before, target, property);
        }
        PEATestUtils.PEARound first = report.round(0);
        Asserts.assertEquals(first.effectCount("EliminateAllocation"), eliminated,
                target + ": allocations PEA eliminates");
        Asserts.assertEquals(first.effectCount("Materialize"), materialized,
                target + ": allocations PEA materializes");
        PEATestUtils.IRBody after = report.finalAfter();
        assertNoQuery(after, target);
        Asserts.assertEquals(after.peaAllocCount(), retained, target + " allocations");
        // The final dump is lowered code and names no JavaOp; only the
        // allocation can be told apart there.
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), retained,
                target + ": final dump allocation");
    }

    private static void assertNoQuery(PEATestUtils.IRBody body, Method target) {
        body.assertAbsent("jeandle.arraylength");
        body.assertAbsent("jeandle.get_class");
        body.assertAbsent("jeandle.load_klass");
        body.assertAbsent("jeandle.instanceof");
        body.assertAbsent("jeandle.check_instanceof");
        body.assertAbsent("poison");
    }

    /**
     * A per-path length or class of the merge, as an incoming value of a PHI
     * or as an arm of a select.
     */
    private static void assertMergedValue(PEATestUtils.IRBody body, Method target,
                                          String property) {
        Pattern value = Pattern.compile(
                "(?<![0-9A-Za-z$._%!?])" + Pattern.quote(property) + "(?![0-9A-Za-z$._])");
        boolean merged = body.lines().stream()
                .filter(line -> line.contains(" = phi ") || line.contains(" = select "))
                .anyMatch(line -> value.matcher(line).find());
        Asserts.assertTrue(merged, target + ": " + property + " is not a value of the merge");
    }

    /** The two possible classes are registered oop slots, including across loop polls. */
    private static void assertMirrorMerge(PEATestUtils.RunResult run, Method target) {
        PEATestUtils.IRBody before = run.report(target).round0Before();
        before.assertAbsent("jeandle.get_class");
        before.assertAbsent("jeandle.klass_mirror");
        Set<String> handles = new HashSet<>();
        for (String line : before.lines()) {
            if (line.contains(" = phi ptr ") || line.contains(" = select ")) {
                Matcher handle = CLASS_HANDLE.matcher(line);
                while (handle.find()) {
                    handles.add(handle.group());
                }
            }
        }
        Asserts.assertEquals(handles.size(), 2, target + ": expected both mirror handles");
    }

    private static void assertGetClassFolded(PEATestUtils.RunResult run, Method target,
                                             int sourceCount) throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        PEATestUtils.IRBody after = report.finalAfter();
        Asserts.assertEquals(before.peaAllocCount(), sourceCount,
                target + ": source allocation count");
        Asserts.assertTrue(after.allocationBCIs().isEmpty(),
                target + ": folded getClass eliminates every allocation");
        after.assertAbsent("jeandle.get_class");
        after.assertAbsent("jeandle.new_instance");
        after.assertAbsent("poison");
        Asserts.assertTrue(report.maxNeverEscapes() >= 1,
                target + ": classified NeverEscape in some round");
        Asserts.assertTrue(report.effects("ReplaceCall").size() >= 1
                        || report.effects("EliminateAllocation").size() >= sourceCount,
                target + ": getClass folded or allocation eliminated by PEA");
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
        private static final String EXPECTED_DIGEST = "228c3dd1ad46d1f2";

        private static Method deoptTarget;
        private static Class<?> observedMirror;
        private static volatile int trips = 2;
        private static volatile int choice;
        private static volatile int[] published;

        public static class Pojo { int x; }
        public static class SubPojo extends Pojo { int y; }
        public static final class Other { }
        public interface Iface2 { }
        public static class Iface2Impl implements Iface2 { }

        public static void main(String[] args) throws Exception {
            new Pojo(); new SubPojo(); new Iface2Impl(); new Other();
            deoptPhi(true);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            for (int i = 0; i <= 8; ++i) {
                choice = i;
                Asserts.assertEquals(uniformCycle(8), 4);
                Asserts.assertEquals(published[0], i < 8 ? 2 : 1);
            }

            long digest = 0x9E3779B97F4A7C15L;
            digest = mix(digest, getClassPojoExact());
            digest = mix(digest, getClassSubVsSuper());
            digest = mix(digest, getClassVsInterface());
            digest = mix(digest, getClassPrimitiveArray());
            digest = mix(digest, getClassObjectArray());
            digest = mix(digest, getClassInterfaceArray());
            for (boolean mutate : new boolean[] {false, true}) {
                digest = mix(digest, fieldsAroundGetClass(mutate));
                Asserts.assertEquals(lengthPhi(mutate), mutate ? 10 : 20);
                Asserts.assertEquals(classPhi(mutate), mutate ? Pojo.class : Other.class);
                Asserts.assertEquals(typePhi(mutate), !mutate);
                Asserts.assertEquals(lengthLoopPhi(mutate), mutate ? 10 : 20);
                Asserts.assertEquals(classLoopPhi(mutate), mutate ? Pojo.class : Other.class);
            }

            Asserts.assertEquals(deoptPhi(true).getClass(), Pojo.class);
            Asserts.assertEquals(observedMirror, Pojo.class);
            deoptTarget = TestWrapper.class.getMethod("deoptPhi", boolean.class);
            Asserts.assertEquals(deoptPhi(false).getClass(), Other.class);
            Asserts.assertEquals(observedMirror, Other.class);
            // Exercise both slots in the installed code again after the collection.
            Asserts.assertEquals(classPhi(true), Pojo.class);
            Asserts.assertEquals(classPhi(false), Other.class);

            String payload = Long.toUnsignedString(digest, 16);
            if (EXPECTED_DIGEST != null) {
                Asserts.assertEquals(payload, EXPECTED_DIGEST, "behavior digest");
            }
            System.out.println("PEA-RESULT:" + payload);
        }

        public static int getClassPojoExact() {
            Pojo p = new Pojo();
            p.x = 1;
            return (p.getClass() == Pojo.class) ? 1 : 0;
        }

        public static int getClassSubVsSuper() {
            SubPojo s = new SubPojo();
            s.x = 1;
            Class<?> c = s.getClass();
            int r = 0;
            r += (c == SubPojo.class) ? 1 : 0;
            r += (c == Pojo.class) ? 10 : 0;
            r += (c == Object.class) ? 100 : 0;
            return r;
        }

        public static int getClassVsInterface() {
            Pojo p = new Pojo();
            p.x = 1;
            Iface2Impl o = new Iface2Impl();
            Class<?> cp = p.getClass();
            Class<?> co = o.getClass();
            int r = 0;
            r += (cp == Iface2.class) ? 1 : 0;
            r += (co == Iface2Impl.class) ? 10 : 0;
            return r;
        }

        public static int getClassPrimitiveArray() {
            int[] a = new int[3];
            Object ao = a;
            Class<?> c = ao.getClass();
            int r = 0;
            r += (c == int[].class) ? 1 : 0;
            r += (c == long[].class) ? 10 : 0;
            r += (c == Object[].class) ? 100 : 0;
            r += (c == Object.class) ? 1000 : 0;
            return r;
        }

        public static int getClassObjectArray() {
            String[] a = new String[2];
            a[0] = "x";
            Object ao = a;
            Class<?> c = ao.getClass();
            int r = 0;
            r += (c == String[].class) ? 1 : 0;
            r += (c == Object[].class) ? 10 : 0;
            r += (c == Cloneable.class) ? 100 : 0;
            return r;
        }

        public static int getClassInterfaceArray() {
            Iface2Impl[] a = new Iface2Impl[1];
            a[0] = new Iface2Impl();
            Object ao = a;
            Class<?> c = ao.getClass();
            int r = 0;
            r += (c == Iface2Impl[].class) ? 1 : 0;
            r += (c == Iface2[].class) ? 10 : 0;
            return r;
        }

        public static int lengthPhi(boolean flag) {
            int[] array = flag ? new int[10] : new int[20];
            return array.length;
        }

        public static Class<?> classPhi(boolean flag) {
            Object object = flag ? new Pojo() : new Other();
            return object.getClass();
        }

        public static boolean typePhi(boolean flag) {
            Object object = flag ? new Pojo() : new Other();
            return object instanceof Other;
        }

        // A conditional reassignment inside the loop: the queried receiver is
        // the merge of the entry allocation and of the body's own merge.
        public static int lengthLoopPhi(boolean flag) {
            int[] array = new int[5];
            for (int i = 0; i < trips; i++) {
                array = flag ? new int[10] : new int[20];
            }
            return array.length;
        }

        public static Class<?> classLoopPhi(boolean flag) {
            Object object = new Pojo();
            for (int i = 0; i < trips; i++) {
                object = flag ? new Pojo() : new Other();
            }
            return object.getClass();
        }

        public static int uniformCycle(int count) {
            int[] a = new int[4];
            int[] b = new int[4];
            a[0] = 1;
            b[0] = 2;
            for (int i = 0; i < count; ++i) {
                a = choice == i ? b : a;
            }
            published = a;
            return a.length;
        }

        public static Object deoptPhi(boolean flag) {
            Object object = flag ? new Pojo() : new Other();
            Class<?> mirror = object.getClass();
            requestDeopt();
            observedMirror = mirror;
            return object;
        }

        private static void requestDeopt() {
            if (deoptTarget != null) {
                // The selected mirror and the receiver are both live in deopt state.
                jdk.test.whitebox.WhiteBox.getWhiteBox().fullGC();
                PEATestUtils.deoptimizeActiveFrame(deoptTarget, 2);
            }
        }

        public static int fieldsAroundGetClass(boolean mutate) {
            Pojo p = new Pojo();
            p.x = 7;
            Class<?> c = p.getClass();
            if (mutate) {
                p.x = 9;
            }
            return (c == Pojo.class ? 100 : 0) + p.x;
        }

        private static long mix(long digest, int value) {
            return Long.rotateLeft(digest ^ Integer.toUnsignedLong(value), 17)
                    * 0x9E3779B97F4A7C15L;
        }
    }
}
