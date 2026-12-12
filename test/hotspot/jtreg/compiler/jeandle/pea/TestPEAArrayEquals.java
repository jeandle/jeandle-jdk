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
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:+UseCompressedOops
 *      -XX:+UseCompressedClassPointers compiler.jeandle.pea.TestPEAArrayEquals
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:-UseCompressedOops
 *      -XX:-UseCompressedClassPointers compiler.jeandle.pea.TestPEAArrayEquals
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
        Method window = Workload.class.getMethod("window", byte.class, byte[].class);
        Method empty = Workload.class.getMethod("empty", byte[].class);
        Method fromStatic = Workload.class.getMethod("fromStatic", byte.class, byte.class);
        Method fromField = Workload.class.getMethod("fromField", Workload.Holder.class,
                byte.class, byte.class);
        Method fromMerge = Workload.class.getMethod("fromMerge", Workload.Holder.class,
                boolean.class, byte.class, byte.class);
        Method[] targets = {bytes, chars, mixed, window, empty, fromStatic, fromField, fromMerge};
        // A child VM inherits neither this VM's heap size nor its compressed
        // reference layout; both decide whether the loaded operand is narrow.
        String[] layout = {
            "-Xmx256m",
            PEATestUtils.useCompressedOops() ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops",
            PEATestUtils.useCompressedClassPointers()
                    ? "-XX:+UseCompressedClassPointers" : "-XX:-UseCompressedClassPointers"};
        PEATestUtils.behaviorRun(Workload.class.getName(), targets)
                .extraFlags(layout).runPEAOnOffEquivalent();
        try (var run = PEATestUtils.shapeRun(Workload.class.getName(), targets)
                .extraFlags(layout).run()) {
            for (Method target : targets) {
                var report = run.report(target);
                var before = report.round0Before();
                before.assertPresent("@jeandle.memcmp(");
                int allocations = target == bytes || target == chars ? 2 : 1;
                Asserts.assertEquals(before.peaAllocCount(), allocations, target.toString());
                var after = report.finalAfter();
                if (target == fromMerge) {
                    // The operand is a merge of two loads, not one heap object:
                    // the comparison stays a call and keeps its allocation.
                    after.assertPresent("@jeandle.memcmp(");
                    Asserts.assertEquals(after.peaAllocCount(), 1, target.toString());
                    Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 1,
                            target.toString());
                    continue;
                }
                after.assertAbsent("@jeandle.memcmp(");
                if (target == window) {
                    after.assertLineCount("load i64, ptr addrspace(1)", 3);
                    Asserts.assertFalse(after.lines().stream().anyMatch(line ->
                            line.contains("select i1") && line.contains("ptr addrspace(1)")),
                            "checked loads must be independent of earlier comparisons");
                }
                Asserts.assertEquals(after.peaAllocCount(), 0, target.toString());
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0, target.toString());
            }
        }
    }

    public static class Workload {
        static byte[] stat = new byte[3];

        static class Holder {
            byte[] f = new byte[3];
        }

        public static boolean bytes(byte x, byte y) {
            return Arrays.equals(new byte[] {0, x}, new byte[] {0, y});
        }

        public static boolean chars(char x, char y) {
            return Arrays.equals(new char[] {x, 257}, new char[] {y, 257});
        }

        public static boolean mixed(byte x, byte[] other) {
            return Arrays.equals(new byte[] {x, 0, 42}, other);
        }

        public static boolean window(byte x, byte[] other) {
            return Arrays.equals(new byte[] {x, 1, 2, 3, 4, 5, 6, 7, 8,
                                             9, 10, 11, 12, 13, 14, 15, x}, other);
        }

        public static boolean empty(byte[] other) {
            return Arrays.equals(new byte[0], other);
        }

        // The concrete operand is a heap reference loaded from a static or an
        // instance field; with compressed oops it reaches the comparison as a
        // decoded narrow reference.
        public static boolean fromStatic(byte x, byte y) {
            return Arrays.equals(new byte[] {x, y, 42}, stat);
        }

        public static boolean fromField(Holder h, byte x, byte y) {
            return Arrays.equals(new byte[] {x, y, 42}, h.f);
        }

        // The concrete operand is a merge of two field loads. A merge names
        // no single heap object, so the comparison must stay a call.
        public static boolean fromMerge(Holder h, boolean fromField, byte x, byte y) {
            byte[] other = fromField ? h.f : stat;
            return Arrays.equals(new byte[] {x, y, 42}, other);
        }

        public static void main(String[] args) throws Exception {
            byte[] other = {0, 0, 42};
            byte[] payload = new byte[17];
            for (int i = 1; i < 16; i++) {
                payload[i] = (byte) i;
            }
            window((byte) 0, payload);
            byte[] zeroLength = {};
            Holder holder = new Holder();
            bytes((byte) 0, (byte) 0);
            chars((char) 256, (char) 256);
            mixed((byte) 0, other);
            empty(zeroLength);
            fromStatic((byte) 0, (byte) 0);
            fromField(holder, (byte) 0, (byte) 0);
            fromMerge(holder, true, (byte) 0, (byte) 0);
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
                stat = new byte[] {x, y, same ? (byte) 42 : (byte) 43};
                holder.f = new byte[] {x, y, same ? (byte) 42 : (byte) 43};
                Asserts.assertEquals(fromStatic(x, y), same);
                Asserts.assertEquals(fromField(holder, x, y), same);
                Asserts.assertEquals(fromMerge(holder, same, x, y), same);
            }
            payload[0] = payload[16] = -1;
            Asserts.assertTrue(window((byte) -1, payload));
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= 1;
                Asserts.assertFalse(window((byte) -1, payload));
                payload[i] ^= 1;
            }
            Asserts.assertFalse(window((byte) -1, new byte[16]));
            Asserts.assertFalse(window((byte) -1, null));
            Asserts.assertFalse(mixed((byte) 0, zeroLength));
            Asserts.assertFalse(mixed((byte) 0, null));
            Asserts.assertTrue(empty(zeroLength));
            Asserts.assertFalse(empty(other));
            Asserts.assertFalse(empty(null));
            stat = new byte[4];
            holder.f = new byte[4];
            Asserts.assertFalse(fromStatic((byte) 0, (byte) 0));
            Asserts.assertFalse(fromField(holder, (byte) 0, (byte) 0));
            // The two loads differ, so the comparison must use the selected one.
            holder.f = new byte[] {1, 2, 42};
            stat = new byte[] {3, 2, 42};
            Asserts.assertTrue(fromMerge(holder, true, (byte) 1, (byte) 2));
            Asserts.assertFalse(fromMerge(holder, false, (byte) 1, (byte) 2));
            Asserts.assertTrue(fromMerge(holder, false, (byte) 3, (byte) 2));
            Asserts.assertFalse(fromMerge(holder, true, (byte) 3, (byte) 2));
            stat = null;
            holder.f = null;
            Asserts.assertFalse(fromStatic((byte) 0, (byte) 0));
            Asserts.assertFalse(fromField(holder, (byte) 0, (byte) 0));
            Asserts.assertFalse(fromMerge(holder, false, (byte) 0, (byte) 0));
            Asserts.assertFalse(fromMerge(holder, true, (byte) 0, (byte) 0));
            System.out.println("PEA-RESULT:array-equals-passed");
        }
    }
}
