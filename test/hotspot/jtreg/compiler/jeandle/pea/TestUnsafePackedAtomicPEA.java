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
 * @summary Wide private byte-array atomics preserve grouped state at deopt and publication
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xmx256m -XX:-UseJeandleCompiler compiler.jeandle.pea.TestUnsafePackedAtomicPEA
 */
package compiler.jeandle.pea;

import java.lang.reflect.Method;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

public class TestUnsafePackedAtomicPEA {
    public static void main(String[] args) throws Exception {
        Class<?> wrapper = TestWrapper.class;
        Method[] local = {
            wrapper.getMethod("testCax", long.class, long.class, long.class),
            wrapper.getMethod("testCas", long.class, long.class, long.class),
            wrapper.getMethod("testAdd", long.class, long.class),
            wrapper.getMethod("testExchange", long.class, long.class),
            wrapper.getMethod("testDefault", long.class),
            wrapper.getMethod("testDeopt", long.class)
        };
        Method publish = wrapper.getMethod("testPublish", long.class);
        Method overlap = wrapper.getMethod("testOverlap", int.class);
        Method[] targets = java.util.Arrays.copyOf(local, local.length + 2);
        targets[local.length] = publish;
        targets[local.length + 1] = overlap;
        Method deopt = wrapper.getDeclaredMethod("requestDeopt");
        Method sink = wrapper.getDeclaredMethod("sink", byte[].class);
        String export = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED";
        PEATestUtils.behaviorRun(wrapper.getName(), targets).extraFlags(export)
                .dontinline(deopt).dontinline(sink).runPEAOnOffEquivalent();
        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(wrapper.getName(), targets)
                .extraFlags(export).dontinline(deopt).dontinline(sink).run()) {
            for (Method target : local) {
                PEATestUtils.PEAReport report = run.report(target);
                String op = target.getName().equals("testAdd")
                        || target.getName().equals("testExchange")
                        || target.getName().equals("testDefault") ? "atomicrmw" : "cmpxchg";
                report.round0Before().assertPresent(op);
                report.finalAfter().assertAbsent(op);
                Asserts.assertEquals(report.finalAfter().peaAllocCount(), 0,
                        target + ": private packed allocation eliminated");
                report.assertFinalTransformIdle();
            }
            run.report(publish).round0Before().assertPresent("atomicrmw");
            run.report(publish).finalAfter().assertAbsent("atomicrmw");
            Asserts.assertEquals(run.report(publish).finalAfter().peaAllocCount(), 1,
                    "publication materializes the updated byte array");
            run.report(overlap).round0Before().assertPresent("cmpxchg");
            run.report(overlap).finalAfter().assertPresent("cmpxchg");
            run.report(local[5]).finalAfter().deoptBundleAtCall(
                    PEATestUtils.MethodId.of(deopt).llvmFunctionName(), 0).assertVirtualObjectIds(0);
        }
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
        private static final Method DEOPT_TARGET = deoptTarget();
        private static byte[] published;
        private static int deopts;

        public static long testCax(long value, long expected, long update) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            long witness = U.compareAndExchangeLong(bytes, BASE, expected, update);
            return witness ^ U.getLong(bytes, BASE);
        }

        public static long testCas(long value, long expected, long update) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            boolean success = U.compareAndSetLong(bytes, BASE, expected, update);
            return U.getLong(bytes, BASE) ^ (success ? 1L : 0L);
        }

        public static long testAdd(long value, long delta) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            long witness = U.getAndAddLong(bytes, BASE, delta);
            return witness ^ U.getLong(bytes, BASE);
        }

        public static long testExchange(long value, long update) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            long witness = U.getAndSetLong(bytes, BASE, update);
            return witness ^ U.getLong(bytes, BASE);
        }

        public static long testDefault(long update) {
            byte[] bytes = new byte[8];
            return U.getAndSetLong(bytes, BASE, update) ^ U.getLong(bytes, BASE);
        }

        public static long testPublish(long value) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            long witness = U.getAndAddLong(bytes, BASE, 17L);
            sink(bytes);
            return witness ^ U.getLong(published, BASE);
        }

        public static long testDeopt(long value) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, value);
            U.compareAndExchangeLong(bytes, BASE, value, value + 17L);
            requestDeopt();
            return U.getLong(bytes, BASE);
        }

        public static int testOverlap(int value) {
            byte[] bytes = new byte[8];
            U.putLong(bytes, BASE, -1L);
            U.compareAndSetInt(bytes, BASE, -1, value);
            return U.getInt(bytes, BASE);
        }

        private static void sink(byte[] bytes) { published = bytes; }

        private static void requestDeopt() {
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(DEOPT_TARGET, 2);
            Asserts.assertTrue(evidence.frameDeoptimized());
            Asserts.assertEquals(evidence.markedNMethods(), 1);
            deopts++;
        }

        private static Method deoptTarget() {
            try {
                return TestWrapper.class.getMethod("testDeopt", long.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        public static void main(String[] args) throws Exception {
            PEATestUtils.compileConfiguredTargetsAtLevel4();
            for (long value : new long[] {0L, 1L, -1L, Long.MAX_VALUE, Long.MIN_VALUE,
                    0x0123456789abcdefL}) {
                long update = value + 17L;
                Asserts.assertEquals(testCax(value, value, update), value ^ update);
                Asserts.assertEquals(testCax(value, update, 7L), 0L);
                Asserts.assertEquals(testCas(value, value, update), update ^ 1L);
                Asserts.assertEquals(testCas(value, update, 7L), value);
                Asserts.assertEquals(testAdd(value, 17L), value ^ update);
                Asserts.assertEquals(testExchange(value, update), value ^ update);
                Asserts.assertEquals(testDefault(value), value);
                Asserts.assertEquals(testPublish(value), value ^ update);
                Asserts.assertEquals(testOverlap((int) value), (int) value);
            }
            Asserts.assertEquals(testDeopt(0x0123456789abcdefL), 0x0123456789abce00L);
            Asserts.assertEquals(deopts, 1);
            System.out.println("PEA-RESULT:packed-atomic-state-preserved");
        }
    }
}
