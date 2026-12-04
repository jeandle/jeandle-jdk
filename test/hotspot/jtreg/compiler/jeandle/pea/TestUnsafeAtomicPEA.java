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
 * @summary Private Unsafe CAS/CAX virtualizes fields and constant array elements,
 *          preserving witnesses, deoptimization graphs, publication and GC roots
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xmx256m -XX:+UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicPEA
 * @run main/othervm -Xmx256m -XX:-UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicPEA
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicPEA {
    private static final String WRAPPER = TestWrapper.class.getName();

    public static void main(String[] args) throws Exception {
        Method[] local = {
                TestWrapper.class.getMethod("testLocalCas", int.class),
                TestWrapper.class.getMethod("testLocalCax", int.class, int.class, int.class),
                TestWrapper.class.getMethod("testLocalReference"),
                TestWrapper.class.getMethod("testCapturedReference", TestWrapper.Source.class),
                TestWrapper.class.getMethod("testPrimitiveArray", long.class),
                TestWrapper.class.getMethod("testReferenceArray")
        };
        Method deopt = TestWrapper.class.getMethod("testDeopt");
        Method publish = TestWrapper.class.getMethod("testPublish");
        Method requestDeopt = TestWrapper.class.getDeclaredMethod("requestDeopt");
        Method sink = TestWrapper.class.getDeclaredMethod("sink", TestWrapper.Box.class);
        Method[] targets = java.util.Arrays.copyOf(local, local.length + 2);
        targets[local.length] = deopt;
        targets[local.length + 1] = publish;

        PEATestUtils.behaviorRun(WRAPPER, targets)
                .extraFlags("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xmx256m", PEATestUtils.useCompressedOops()
                                ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops")
                .dontinline(requestDeopt).dontinline(sink)
                .runPEAOnOffEquivalent();
        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, targets)
                .extraFlags("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xmx256m", PEATestUtils.useCompressedOops()
                                ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops")
                .dontinline(requestDeopt).dontinline(sink).run()) {
            for (Method target : targets) {
                PEATestUtils.PEAReport report = run.report(target);
                report.round0Before().assertPresent("cmpxchg");
                report.finalAfter().assertAbsent("cmpxchg");
                report.assertFinalTransformIdle();
            }
            for (Method target : local) {
                Asserts.assertEquals(run.report(target).finalAfter().peaAllocCount(), 0,
                        target + ": private atomic receiver and identities eliminated");
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0);
            }
            Method captured = TestWrapper.class.getMethod(
                    "testCapturedReference", TestWrapper.Source.class);
            assertRawReferenceInputs(run.report(captured).round0Before());
            PEATestUtils.DeoptBundle bundle = run.report(deopt).finalAfter()
                    .deoptBundleAtCall(PEATestUtils.MethodId.of(requestDeopt).llvmFunctionName(), 0);
            bundle.assertVirtualObjectIds(0, 1);
            int refOffset = Math.toIntExact(TestWrapper.REF_OFFSET);
            Asserts.assertEquals(bundle.virtualObject(0).fields().get(refOffset).value().kind(),
                    PEATestUtils.DeoptValueKind.VO_REF);
            Asserts.assertEquals(run.report(publish).finalAfter().peaAllocCount(), 2,
                    "publication retains the two original identities");
        }
    }

    private static void assertRawReferenceInputs(PEATestUtils.IRBody before) {
        String type = PEATestUtils.referencePointerType();
        java.util.List<String> loads = before.lines().stream()
                .filter(line -> line.contains(" = load atomic " + type + ","))
                .map(line -> line.substring(0, line.indexOf(" = ")).trim())
                .toList();
        Asserts.assertTrue(loads.size() >= 2, "real source reference loads reach PEA");
        boolean rawExpected = before.lines().stream()
                .filter(line -> line.contains("cmpxchg"))
                .anyMatch(line -> loads.stream()
                        .anyMatch(value -> line.contains(", " + type + " " + value + ",")));
        boolean rawUpdate = before.lines().stream()
                .filter(line -> line.contains("cmpxchg"))
                .anyMatch(line -> loads.stream()
                        .anyMatch(value -> line.contains(", " + type + " " + value + " ")));
        Asserts.assertTrue(rawExpected && rawUpdate,
                "raw reference loads directly supply expected and update operands");
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long INT_OFFSET = U.objectFieldOffset(Box.class, "value");
        private static final long REF_OFFSET = U.objectFieldOffset(Box.class, "ref");
        private static final long LONG_ELEMENT = Unsafe.ARRAY_LONG_BASE_OFFSET
                + Unsafe.ARRAY_LONG_INDEX_SCALE;
        private static final long REF_ELEMENT = Unsafe.ARRAY_OBJECT_BASE_OFFSET
                + Unsafe.ARRAY_OBJECT_INDEX_SCALE;
        private static volatile Box published;
        private static int gcEvents;
        private static int deoptEvents;
        private static final Method DEOPT_TARGET = deoptTarget();

        public static class Box {
            int value;
            Object ref;
        }

        public static class Source {
            Object first;
            Object second;
        }

        public static void main(String[] args) throws Exception {
            new Box();
            Source source = new Source();
            Box first = new Box();
            Box second = new Box();
            PEATestUtils.compileConfiguredTargetsAtLevel4();
            for (int i = -10; i <= 10; i++) {
                Asserts.assertEquals(testLocalCas(i), i + 1);
                Asserts.assertEquals(testLocalCax(i, i, 93), pack(i, 93));
                Asserts.assertEquals(testLocalCax(i, i + 1, 93), pack(i, i));
                Asserts.assertTrue(testLocalReference());
                source.first = (i & 1) == 0 ? first : null;
                source.second = (i & 2) == 0 ? second : null;
                Asserts.assertTrue(testCapturedReference(source));
                Asserts.assertEquals(testPrimitiveArray(0x123456789ABCDEFL + i),
                        0x123456789ABCDEFL + i);
                Asserts.assertTrue(testReferenceArray());
            }
            Asserts.assertTrue(testPublish());
            Asserts.assertEquals(published.value, 42);
            Asserts.assertEquals(((Box) published.ref).value, 71);
            Asserts.assertTrue(testDeopt());
            Asserts.assertEquals(gcEvents, 2);
            Asserts.assertEquals(deoptEvents, 1);
            System.out.println("PEA-RESULT:unsafe-atomic-state-preserved");
        }

        public static int testLocalCas(int value) {
            Box box = new Box();
            box.value = value;
            if (!U.compareAndSetInt(box, INT_OFFSET, value, value + 1)) {
                return Integer.MIN_VALUE;
            }
            return box.value;
        }

        public static long testLocalCax(int value, int expected, int update) {
            Box box = new Box();
            box.value = value;
            int witness = U.compareAndExchangeInt(box, INT_OFFSET, expected, update);
            return ((long) witness << 32) ^ (box.value & 0xFFFFFFFFL);
        }

        public static boolean testLocalReference() {
            Box box = new Box();
            Box first = new Box();
            Box next = new Box();
            Box deadUpdate = new Box();
            box.ref = first;
            Object success = U.compareAndExchangeReference(box, REF_OFFSET, first, next);
            Object failure = U.compareAndExchangeReference(box, REF_OFFSET, first, deadUpdate);
            return success == first && failure == next && box.ref == next;
        }

        public static boolean testCapturedReference(Source source) {
            Object current = source.first;
            Object next = source.second;
            Box box = new Box();
            box.ref = current;
            Object witness = U.compareAndExchangeReference(box, REF_OFFSET, current, next);
            return witness == current && box.ref == next;
        }

        public static long testPrimitiveArray(long value) {
            long[] array = new long[3];
            long witness = U.compareAndExchangeLong(array, LONG_ELEMENT, 0L, value);
            return witness + array[1];
        }

        public static boolean testReferenceArray() {
            Object[] array = new Object[2];
            Box value = new Box();
            Object witness = U.compareAndExchangeReference(array, REF_ELEMENT, null, value);
            return witness == null && array[1] == value;
        }

        public static boolean testPublish() {
            Box box = new Box();
            Box child = new Box();
            child.value = 71;
            U.compareAndSetInt(box, INT_OFFSET, 0, 42);
            U.compareAndExchangeReference(box, REF_OFFSET, null, child);
            sink(box);
            return published == box && box.value == 42 && box.ref == child
                    && child.value == 71;
        }

        public static boolean testDeopt() {
            Box box = new Box();
            Box child = new Box();
            child.value = 71;
            U.compareAndSetInt(box, INT_OFFSET, 0, 42);
            Object witness = U.compareAndExchangeReference(box, REF_OFFSET, null, child);
            requestDeopt();
            published = box;
            return witness == null && box.value == 42 && box.ref == child
                    && child.value == 71;
        }

        private static void sink(Box box) {
            published = box;
            WhiteBox.getWhiteBox().fullGC();
            gcEvents++;
        }

        private static void requestDeopt() {
            WhiteBox.getWhiteBox().fullGC();
            gcEvents++;
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(DEOPT_TARGET, 2);
            Asserts.assertTrue(evidence.frameDeoptimized());
            Asserts.assertEquals(evidence.markedNMethods(), 1);
            deoptEvents++;
        }

        private static long pack(int high, int low) {
            return ((long) high << 32) ^ (low & 0xFFFFFFFFL);
        }

        private static Method deoptTarget() {
            try {
                return TestWrapper.class.getMethod("testDeopt");
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
