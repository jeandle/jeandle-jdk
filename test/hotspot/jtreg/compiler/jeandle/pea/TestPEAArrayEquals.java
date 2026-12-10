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
 * @summary Compare bounded virtual byte and char array payloads without allocating
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler compiler.jeandle.pea.TestPEAArrayEquals
 */
package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.Arrays;

import jdk.test.lib.Asserts;

public class TestPEAArrayEquals {
    public static void main(String[] args) throws Exception {
        Method bytes = Workload.class.getMethod("bytes", byte.class, byte.class);
        Method chars = Workload.class.getMethod("chars", char.class, char.class);
        Method mixed = Workload.class.getMethod("mixed", byte.class, byte[].class);
        Method empty = Workload.class.getMethod("empty", byte[].class);
        Method[] targets = {bytes, chars, mixed, empty};
        PEATestUtils.behaviorRun(Workload.class.getName(), targets).runPEAOnOffEquivalent();
        try (var run = PEATestUtils.shapeRun(Workload.class.getName(), targets).run()) {
            for (Method target : targets) {
                var report = run.report(target);
                var before = report.round0Before();
                before.assertPresent("@jeandle.memcmp(");
                int allocations = target == bytes || target == chars ? 2 : 1;
                Asserts.assertEquals(before.peaAllocCount(), allocations, target.toString());
                var after = report.finalAfter();
                after.assertAbsent("@jeandle.memcmp(");
                Asserts.assertEquals(after.peaAllocCount(), 0, target.toString());
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0, target.toString());
            }
        }
    }

    public static class Workload {
        public static boolean bytes(byte x, byte y) {
            return Arrays.equals(new byte[] {0, x}, new byte[] {0, y});
        }

        public static boolean chars(char x, char y) {
            return Arrays.equals(new char[] {x, 257}, new char[] {y, 257});
        }

        public static boolean mixed(byte x, byte[] other) {
            return Arrays.equals(new byte[] {x, 0, 42}, other);
        }

        public static boolean empty(byte[] other) {
            return Arrays.equals(new byte[0], other);
        }

        public static void main(String[] args) throws Exception {
            byte[] other = {0, 0, 42};
            byte[] zeroLength = {};
            bytes((byte) 0, (byte) 0);
            chars((char) 256, (char) 256);
            mixed((byte) 0, other);
            empty(zeroLength);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            for (int i = 0; i < 512; ++i) {
                byte x = (byte) i;
                char c = (char) (i * 257);
                boolean same = (i & 1) == 0;
                byte y = same ? x : (byte) ~x;
                char d = same ? c : (char) (c ^ 0x8000);
                Asserts.assertEquals(bytes(x, y), same);
                Asserts.assertEquals(chars(c, d), same);
                other[0] = y;
                other[2] = 42;
                Asserts.assertEquals(mixed(x, other), same);
                other[2] = -1;
                Asserts.assertFalse(mixed(y, other));
            }
            Asserts.assertFalse(mixed((byte) 0, zeroLength));
            Asserts.assertFalse(mixed((byte) 0, null));
            Asserts.assertTrue(empty(zeroLength));
            Asserts.assertFalse(empty(other));
            Asserts.assertFalse(empty(null));
            System.out.println("PEA-RESULT:array-equals-passed");
        }
    }
}
