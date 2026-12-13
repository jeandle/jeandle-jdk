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
 * @summary A store check with a concrete array and a new value keeps only the
 *          value's Klass; a failed store leaves the slot untouched and reaches
 *          the handler
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler
 *      compiler.jeandle.pea.TestArrayStoreCheckConcreteArray
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;

import jdk.test.lib.Asserts;

public class TestArrayStoreCheckConcreteArray {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestArrayStoreCheckConcreteArray$TestWrapper";
    private static final String ARRAY_STORE_CHECK = "@jeandle.array_store_check";
    private static final String COMPONENT_CHECK = "@jeandle.check_array_component";

    public static void main(String[] args) throws Exception {
        Method store = TestWrapper.class.getMethod("testNewValue", Object[].class);

        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, store).run()) {
            PEATestUtils.PEAReport report = run.report(store);
            PEATestUtils.PEARound first = report.round(0);
            Asserts.assertTrue(first.hasStats(), "round-0 PEA stats");
            Asserts.assertEquals(first.partiallyEscapes(), 1,
                    "the new value is the one classified allocation, and it is stored");

            PEATestUtils.IRBody before = report.round0Before();
            Asserts.assertEquals(before.peaAllocCount(), 1, "the new value");
            before.assertLineCount(ARRAY_STORE_CHECK, 1);

            PEATestUtils.IRBody after = report.finalAfter();
            after.assertAbsent(ARRAY_STORE_CHECK);
            after.assertLineCount(COMPONENT_CHECK, 1);
            Asserts.assertEquals(after.peaAllocCount(), 1,
                    "the stored value keeps its allocation");

            // The final dump holds lowered code and names no JavaOp, so only
            // the allocation of the stored value can be told apart there.
            PEATestUtils.IRBody finalIR = run.finalIR(store);
            Asserts.assertEquals(finalIR.loweredAllocCount(), 1,
                    "the stored value stays allocated");
        }

        // A failed store is covered by the behaviour run: on every iteration
        // the workload checks the handler's result and that the slot is still
        // null.
        PEATestUtils.assertPEAOnOffEquivalent(WRAPPER, store);
    }

    public static class TestWrapper {
        public static class Impl {
            int value() {
                return 17;
            }
        }

        public static void main(String[] args) throws Exception {
            new Impl();
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            Object[] objects = new Object[2];
            Object[] strings = new String[2];
            int digest = 0;
            for (int i = 0; i < 256; ++i) {
                boolean compatible = (i & 1) == 0;
                int result = testNewValue(compatible ? objects : strings);
                Asserts.assertEquals(result, compatible ? 17 : 23, "store outcome " + i);
                Asserts.assertNotNull(objects[0], "a compatible store lands " + i);
                Asserts.assertNull(strings[0], "a failed store keeps the slot " + i);
                digest = 31 * digest + result;
            }
            System.out.println("PEA-RESULT:" + digest);
        }

        public static int testNewValue(Object[] array) {
            Impl value = new Impl();
            try {
                array[0] = value;
                return array[0] == value ? 17 : -17;
            } catch (ArrayStoreException expected) {
                return array[0] == null ? 23 : -23;
            }
        }
    }
}
