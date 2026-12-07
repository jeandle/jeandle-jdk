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
 * @summary Inlined short atomics retain alignment proved by the caller for PEA
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler compiler.jeandle.pea.TestUnsafeAtomicInlineAlignment
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

public class TestUnsafeAtomicInlineAlignment {
    public static void main(String[] args) throws Exception {
        Class<TestWrapper> wrapper = TestWrapper.class;
        Method[] targets = {
                wrapper.getMethod("testCas", int.class, int.class, int.class),
                wrapper.getMethod("testCax", int.class, int.class, int.class)
        };
        Method cas = wrapper.getDeclaredMethod("cas", short[].class, long.class,
                short.class, short.class);
        Method cax = wrapper.getDeclaredMethod("cax", short[].class, long.class,
                short.class, short.class);
        String exports = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED";
        PEATestUtils.behaviorRun(wrapper.getName(), targets).extraFlags(exports)
                .inline(cas).inline(cax).runPEAOnOffEquivalent();
        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(wrapper.getName(), targets)
                .extraFlags(exports).inline(cas).inline(cax).run()) {
            for (Method target : targets) {
                PEATestUtils.PEAReport report = run.report(target);
                report.round0Before().assertPresent("cmpxchg");
                report.finalAfter().assertAbsent("cmpxchg");
                Asserts.assertEquals(report.finalAfter().peaAllocCount(), 0,
                        target + ": caller-aligned short receiver eliminated");
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0);
                report.assertFinalTransformIdle();
            }
        }
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long BASE = U.arrayBaseOffset(short[].class);

        public static void main(String[] args) throws Exception {
            PEATestUtils.compileConfiguredTargetsAtLevel4();
            for (int initial : new int[] {Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE}) {
                for (int expected : new int[] {initial, (short) (initial + 1)}) {
                    for (int update : new int[] {Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE}) {
                        int next = initial == expected ? update : initial;
                        Asserts.assertEquals(testCas(initial, expected, update),
                                pack(initial == expected ? 1 : 0, next));
                        Asserts.assertEquals(testCax(initial, expected, update), pack(initial, next));
                    }
                }
            }
            System.out.println("PEA-RESULT:inline-short-alignment-preserved");
        }

        public static long testCas(int initial, int expected, int update) {
            short[] array = new short[1];
            array[0] = (short) initial;
            boolean success = cas(array, BASE, (short) expected, (short) update);
            return pack(success ? 1 : 0, array[0]);
        }

        public static long testCax(int initial, int expected, int update) {
            short[] array = new short[1];
            array[0] = (short) initial;
            short witness = cax(array, BASE, (short) expected, (short) update);
            return pack(witness, array[0]);
        }

        private static boolean cas(short[] array, long offset, short expected, short update) {
            return U.compareAndSetShort(array, offset, expected, update);
        }

        private static short cax(short[] array, long offset, short expected, short update) {
            return U.compareAndExchangeShort(array, offset, expected, update);
        }

        private static long pack(int high, int low) {
            return ((long) high << 32) ^ (low & 0xFFFFFFFFL);
        }
    }
}
