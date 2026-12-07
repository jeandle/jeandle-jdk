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
 * @summary Private CAS/CAX loops preserve loop-carried fields, witnesses,
 *          reference roots and deoptimization state without allocation
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xmx256m -XX:+UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicLoopPEA
 * @run main/othervm -Xmx256m -XX:-UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicLoopPEA
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicLoopPEA {
    public static void main(String[] args) throws Exception {
        Class<TestWrapper> wrapper = TestWrapper.class;
        Method[] targets = {
                wrapper.getMethod("testLoopCax", int.class, int.class, int.class),
                wrapper.getMethod("testLoopCas", int.class, int.class, int.class),
                wrapper.getMethod("testNested", int.class, int.class),
                wrapper.getMethod("testReferenceLoop", TestWrapper.Source.class, int.class),
                wrapper.getMethod("testDeoptLoop", int.class, int.class),
                wrapper.getMethod("testReferenceDeopt", TestWrapper.Source.class, int.class)
        };
        Method gc = wrapper.getDeclaredMethod("collect");
        Method deopt = wrapper.getDeclaredMethod("requestDeopt");
        Method referenceDeopt = wrapper.getDeclaredMethod("requestReferenceDeopt");
        String[] flags = {
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED", "-Xmx256m",
                PEATestUtils.useCompressedOops() ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops"
        };
        PEATestUtils.behaviorRun(wrapper.getName(), targets).extraFlags(flags)
                .dontinline(gc).dontinline(deopt).dontinline(referenceDeopt).runPEAOnOffEquivalent();
        // The peeled reference loop needs CFG cleanup after scalar replacement
        // before the transform can report an idle round.
        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(wrapper.getName(), targets)
                .extraFlags(flags).dontinline(gc).dontinline(deopt).dontinline(referenceDeopt)
                .peaIterations(4).run()) {
            for (Method target : targets) {
                PEATestUtils.PEAReport report = run.report(target);
                report.round0Before().assertPresent("cmpxchg");
                report.finalAfter().assertAbsent("cmpxchg");
                Asserts.assertEquals(report.finalAfter().peaAllocCount(), 0,
                        target + ": loop receiver eliminated");
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0);
                report.assertFinalTransformIdle();
                PEATestUtils.assertCompletePhis(report.finalAfter(), target.toString());
            }
        }
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long VALUE = U.objectFieldOffset(Box.class, "value");
        private static final long REF = U.objectFieldOffset(Box.class, "ref");
        private static final Method DEOPT_TARGET = deoptTarget();
        private static final Method REFERENCE_DEOPT_TARGET = referenceDeoptTarget();
        private static int gcEvents;
        private static int deoptEvents;

        public static class Box {
            int value;
            Object ref;
        }

        public static class Source {
            Object initial;
            Object expected;
            Object update;
        }

        public static void main(String[] args) throws Exception {
            new Box();
            Source source = new Source();
            Object first = new Object();
            Object second = new Object();
            PEATestUtils.compileConfiguredTargetsAtLevel4();
            for (int initial : new int[] {-7, 0, 1, 19}) {
                for (int limit : new int[] {0, 1, 2, 7, 64, 512}) {
                    for (int expected : new int[] {initial, initial + 1, 0, 3}) {
                        long reference = intOracle(initial, limit, expected);
                        Asserts.assertEquals(testLoopCax(initial, limit, expected), reference);
                        Asserts.assertEquals(testLoopCas(initial, limit, expected), reference);
                    }
                }
            }
            for (int limit : new int[] {0, 1, 3, 9}) {
                for (int expected : new int[] {0, 1, 7}) {
                    Asserts.assertEquals(testNested(limit, expected), nestedOracle(limit, expected));
                }
            }
            for (int mode = 0; mode < 6; mode++) {
                source.initial = (mode & 1) == 0 ? first : null;
                source.expected = mode < 3 ? source.initial : second;
                source.update = (mode & 2) == 0 ? second : null;
                for (int limit : new int[] {0, 1, 7}) {
                    Asserts.assertTrue(testReferenceLoop(source, limit));
                }
            }
            Asserts.assertEquals(gcEvents, 6);
            Asserts.assertEquals(testDeoptLoop(11, 17), intOracle(11, 17, 11));
            Asserts.assertEquals(deoptEvents, 1);
            Asserts.assertEquals(gcEvents, 7);
            source.initial = first;
            source.expected = first;
            source.update = second;
            Asserts.assertTrue(testReferenceDeopt(source, 17));
            Asserts.assertEquals(deoptEvents, 2);
            Asserts.assertEquals(gcEvents, 8);
            System.out.println("PEA-RESULT:unsafe-atomic-loop-state-preserved:gc="
                    + gcEvents + ":deopt=" + deoptEvents);
        }

        public static long testLoopCax(int initial, int limit, int expected) {
            Box box = new Box();
            box.value = initial;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                int compare = (i & 1) == 0 ? expected : i - 1;
                int old = U.compareAndExchangeInt(box, VALUE, compare, i);
                sum = sum * 31 + old;
                sum += old == compare ? 13 : 29;
            }
            return pack(sum, box.value);
        }

        public static long testLoopCas(int initial, int limit, int expected) {
            Box box = new Box();
            box.value = initial;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                int compare = (i & 1) == 0 ? expected : i - 1;
                int old = box.value;
                boolean success = U.compareAndSetInt(box, VALUE, compare, i);
                sum = sum * 31 + old;
                sum += success ? 13 : 29;
            }
            return pack(sum, box.value);
        }

        public static int testNested(int limit, int expected) {
            Box box = new Box();
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                for (int j = 0; j < limit; j++) {
                    int compare = (j & 1) == 0 ? expected : i + j - 1;
                    int old = U.compareAndExchangeInt(box, VALUE, compare, i + j);
                    sum = sum * 7 + old;
                }
            }
            return sum ^ box.value;
        }

        public static boolean testReferenceLoop(Source source, int limit) {
            Object initial = source.initial;
            Object expected = source.expected;
            Object update = source.update;
            Object current = initial;
            Box box = new Box();
            box.ref = initial;
            for (int i = 0; i < limit; i++) {
                Object compare = (i & 1) == 0 ? expected : update;
                Object next = (i & 2) == 0 ? update : initial;
                Object old = U.compareAndExchangeReference(box, REF, compare, next);
                if (old != current) {
                    return false;
                }
                if (current == compare) {
                    current = next;
                }
                if (i == 2) {
                    collect();
                }
                if (box.ref != current) {
                    return false;
                }
            }
            return box.ref == current;
        }

        public static long testDeoptLoop(int initial, int limit) {
            Box box = new Box();
            box.value = initial;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                int compare = (i & 1) == 0 ? initial : i - 1;
                int old = U.compareAndExchangeInt(box, VALUE, compare, i);
                sum = sum * 31 + old;
                sum += old == compare ? 13 : 29;
            }
            requestDeopt();
            return pack(sum, box.value);
        }

        public static boolean testReferenceDeopt(Source source, int limit) {
            Object initial = source.initial;
            Object expected = source.expected;
            Object update = source.update;
            Object current = initial;
            Box box = new Box();
            box.ref = initial;
            for (int i = 0; i < limit; i++) {
                Object compare = (i & 1) == 0 ? expected : update;
                Object next = (i & 2) == 0 ? update : initial;
                Object old = U.compareAndExchangeReference(box, REF, compare, next);
                if (old != current) {
                    return false;
                }
                if (current == compare) {
                    current = next;
                }
            }
            requestReferenceDeopt();
            return box.ref == current;
        }

        private static long intOracle(int current, int limit, int expected) {
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                int compare = (i & 1) == 0 ? expected : i - 1;
                int old = current;
                if (old == compare) {
                    current = i;
                }
                sum = sum * 31 + old;
                sum += old == compare ? 13 : 29;
            }
            return pack(sum, current);
        }

        private static int nestedOracle(int limit, int expected) {
            int current = 0;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                for (int j = 0; j < limit; j++) {
                    int compare = (j & 1) == 0 ? expected : i + j - 1;
                    int old = current;
                    if (old == compare) {
                        current = i + j;
                    }
                    sum = sum * 7 + old;
                }
            }
            return sum ^ current;
        }

        private static long pack(int high, int low) {
            return ((long) high << 32) ^ (low & 0xFFFFFFFFL);
        }

        private static void collect() {
            WhiteBox.getWhiteBox().fullGC();
            gcEvents++;
        }

        private static void requestDeopt() {
            collect();
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(DEOPT_TARGET, 2);
            Asserts.assertTrue(evidence.frameDeoptimized());
            Asserts.assertEquals(evidence.markedNMethods(), 1);
            deoptEvents++;
        }

        private static void requestReferenceDeopt() {
            collect();
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(REFERENCE_DEOPT_TARGET, 2);
            Asserts.assertTrue(evidence.frameDeoptimized());
            Asserts.assertEquals(evidence.markedNMethods(), 1);
            deoptEvents++;
        }

        private static Method deoptTarget() {
            try {
                return TestWrapper.class.getMethod("testDeoptLoop", int.class, int.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }

        private static Method referenceDeoptTarget() {
            try {
                return TestWrapper.class.getMethod("testReferenceDeopt", Source.class, int.class);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }
    }
}
