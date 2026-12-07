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
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Private Unsafe add/exchange preserves witnesses, loops, publication
 *          and cyclic object identity across GC and deoptimization
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xmx256m -XX:+UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicRMWPEA
 * @run main/othervm -Xmx256m -XX:-UseCompressedOops -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestUnsafeAtomicRMWPEA
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.Arrays;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicRMWPEA {
    private static final String WRAPPER = TestWrapper.class.getName();

    public static void main(String[] args) throws Exception {
        Method[] local = {
                TestWrapper.class.getMethod("testAdd", int.class, int.class),
                TestWrapper.class.getMethod("testExchange", long.class, long.class),
                TestWrapper.class.getMethod("testNarrow", int.class),
                TestWrapper.class.getMethod("testReference"),
                TestWrapper.class.getMethod("testCapturedReference", TestWrapper.Source.class),
                TestWrapper.class.getMethod("testArray", long.class),
                TestWrapper.class.getMethod("testAddLoop", int.class, int.class, int.class),
                TestWrapper.class.getMethod("testExchangeLoop", int.class, int.class)
        };
        Method deopt = TestWrapper.class.getMethod("testDeopt");
        Method publish = TestWrapper.class.getMethod("testPublish");
        Method requestDeopt = TestWrapper.class.getDeclaredMethod("requestDeopt");
        Method sink = TestWrapper.class.getDeclaredMethod("sink", TestWrapper.Box.class);
        Method[] targets = Arrays.copyOf(local, local.length + 2);
        targets[local.length] = deopt;
        targets[local.length + 1] = publish;
        String compressed = PEATestUtils.useCompressedOops()
                ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops";
        PEATestUtils.behaviorRun(WRAPPER, targets)
                .extraFlags("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xmx256m", compressed)
                .dontinline(requestDeopt).dontinline(sink)
                .runPEAOnOffEquivalent();
        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, targets)
                .peaIterations(4)
                .extraFlags("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xmx256m", compressed)
                .dontinline(requestDeopt).dontinline(sink).run()) {
            for (Method target : targets) {
                PEATestUtils.PEAReport report = run.report(target);
                report.round0Before().assertPresent("atomicrmw");
                report.finalAfter().assertAbsent("atomicrmw");
                report.assertFinalTransformIdle();
                report.assertStoppedAtFixpoint();
            }
            for (Method target : local) {
                Asserts.assertEquals(run.report(target).finalAfter().peaAllocCount(), 0,
                        target + ": private RMW state eliminated");
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0);
            }
            PEATestUtils.DeoptBundle bundle = run.report(deopt).finalAfter()
                    .deoptBundleAtCall(PEATestUtils.MethodId.of(requestDeopt).llvmFunctionName(), 0);
            bundle.assertVirtualObjectIds(0, 1);
            int ref = Math.toIntExact(TestWrapper.REF);
            Asserts.assertEquals(bundle.virtualObject(0).fields().get(ref).value().virtualObjectId(), 1);
            Asserts.assertEquals(bundle.virtualObject(1).fields().get(ref).value().virtualObjectId(), 0);
            Asserts.assertEquals(run.report(publish).finalAfter().peaAllocCount(), 2,
                    "publication retains the original cyclic identities");
        }
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long VALUE = U.objectFieldOffset(Box.class, "value");
        private static final long WIDE = U.objectFieldOffset(Box.class, "wide");
        private static final long BYTE = U.objectFieldOffset(Box.class, "small");
        private static final long SHORT = U.objectFieldOffset(Box.class, "medium");
        private static final long REF = U.objectFieldOffset(Box.class, "ref");
        private static final long ELEMENT = Unsafe.ARRAY_LONG_BASE_OFFSET
                + Unsafe.ARRAY_LONG_INDEX_SCALE;
        private static volatile Box published;
        private static int gcEvents;
        private static int deoptEvents;
        private static final Method DEOPT_TARGET = deoptTarget();

        public static class Box {
            int value;
            long wide;
            byte small;
            short medium;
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
            for (int initial : new int[] {0, -1, 127, 32767, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                for (int delta : new int[] {-17, 0, 1, Integer.MAX_VALUE}) {
                    Asserts.assertEquals(testAdd(initial, delta), pack(initial, initial + delta));
                    for (int n : new int[] {0, 1, 2, 17, 64}) {
                        int sum = 0;
                        int current = initial;
                        int setSum = 0;
                        int setCurrent = initial;
                        for (int i = 0; i < n; i++) {
                            sum = sum * 31 + current;
                            current += delta;
                            setSum = setSum * 31 + setCurrent;
                            setCurrent = initial + i;
                        }
                        Asserts.assertEquals(testAddLoop(initial, delta, n), pack(sum, current));
                        Asserts.assertEquals(testExchangeLoop(initial, n), pack(setSum, setCurrent));
                    }
                }
                long a = 0x123456789ABCDEFL + initial;
                long b = Long.MAX_VALUE - initial;
                Asserts.assertEquals(testExchange(a, b), a ^ b);
                byte small = (byte) initial;
                short medium = (short) initial;
                int narrow = small + (byte) (small + 1) + medium + (short) (medium + 1);
                Asserts.assertEquals(testNarrow(initial), narrow);
                Asserts.assertTrue(testReference());
                source.first = (initial & 1) == 0 ? first : null;
                source.second = (initial & 2) == 0 ? second : null;
                Asserts.assertTrue(testCapturedReference(source));
                Asserts.assertEquals(testArray(a), a);
            }
            Asserts.assertTrue(testPublish());
            Asserts.assertTrue(testDeopt());
            Asserts.assertEquals(gcEvents, 2);
            Asserts.assertEquals(deoptEvents, 1);
            System.out.println("PEA-RESULT:unsafe-rmw-state-preserved");
        }

        public static long testAdd(int initial, int delta) {
            Box box = new Box();
            box.value = initial;
            int old = U.getAndAddInt(box, VALUE, delta);
            return pack(old, box.value);
        }

        public static long testExchange(long initial, long update) {
            Box box = new Box();
            box.wide = initial;
            return U.getAndSetLong(box, WIDE, update) ^ box.wide;
        }

        public static int testNarrow(int initial) {
            Box box = new Box();
            box.small = (byte) initial;
            box.medium = (short) initial;
            byte a = U.getAndAddByte(box, BYTE, (byte) 1);
            short b = U.getAndAddShort(box, SHORT, (short) 1);
            return a + box.small + b + box.medium;
        }

        public static boolean testReference() {
            Box box = new Box();
            Box first = new Box();
            Box next = new Box();
            box.ref = first;
            Object old = U.getAndSetReference(box, REF, next);
            Object second = U.getAndSetReference(box, REF, null);
            return old == first && second == next && box.ref == null;
        }

        public static boolean testCapturedReference(Source source) {
            Object current = source.first;
            Object update = source.second;
            Box box = new Box();
            box.ref = current;
            Object old = U.getAndSetReference(box, REF, update);
            return old == current && box.ref == update;
        }

        public static long testArray(long value) {
            long[] array = new long[3];
            long old = U.getAndAddLong(array, ELEMENT, value);
            return old + array[1];
        }

        public static long testAddLoop(int initial, int delta, int limit) {
            Box box = new Box();
            box.value = initial;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                sum = sum * 31 + U.getAndAddInt(box, VALUE, delta);
            }
            return pack(sum, box.value);
        }

        public static long testExchangeLoop(int initial, int limit) {
            Box box = new Box();
            box.value = initial;
            int sum = 0;
            for (int i = 0; i < limit; i++) {
                sum = sum * 31 + U.getAndSetInt(box, VALUE, initial + i);
            }
            return pack(sum, box.value);
        }

        public static boolean testPublish() {
            Box box = new Box();
            Box child = new Box();
            child.value = 71;
            child.ref = box;
            int old = U.getAndAddInt(box, VALUE, 42);
            Object ref = U.getAndSetReference(box, REF, child);
            sink(box);
            return old == 0 && ref == null && published == box && box.value == 42
                    && box.ref == child && child.ref == box && child.value == 71;
        }

        public static boolean testDeopt() {
            Box box = new Box();
            Box child = new Box();
            box.value = Integer.MAX_VALUE;
            box.ref = box;
            child.value = 71;
            child.ref = box;
            Object ref = U.getAndSetReference(box, REF, child);
            int old = U.getAndAddInt(box, VALUE, 1);
            requestDeopt();
            published = box;
            return old == Integer.MAX_VALUE && ref == box && box.value == Integer.MIN_VALUE
                    && box.ref == child && child.ref == box && child.value == 71;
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
