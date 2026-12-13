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
 * @summary Compare virtual primitive array payloads without allocating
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
        Method bools = Workload.class.getMethod("bools", boolean.class, boolean.class);
        Method shorts = Workload.class.getMethod("shorts", short.class, short[].class);
        Method ints = Workload.class.getMethod("ints", int.class, int.class);
        Method longs = Workload.class.getMethod("longs", long.class, long[].class);
        Method floats = Workload.class.getMethod("floats", float.class, float.class);
        Method doubles = Workload.class.getMethod("doubles", double.class, double[].class);
        Method mixed = Workload.class.getMethod("mixed", byte.class, byte[].class);
        Method repeated = Workload.class.getMethod("repeated", byte.class, byte.class, byte[].class);
        Method window = Workload.class.getMethod("window", byte.class, byte[].class);
        Method empty = Workload.class.getMethod("empty", byte[].class);
        Method fromStatic = Workload.class.getMethod("fromStatic", byte.class, byte.class);
        Method fromField = Workload.class.getMethod("fromField", Workload.Holder.class,
                byte.class, byte.class);
        Method fromMerge = Workload.class.getMethod("fromMerge", Workload.Holder.class,
                boolean.class, byte.class, byte.class);
        Method[] targets = {bytes, chars, bools, shorts, ints, longs, floats, doubles,
                            mixed, repeated, window, empty, fromStatic, fromField, fromMerge};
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
                String op = target == floats ? "@jeandle.array_equals_float("
                        : target == doubles ? "@jeandle.array_equals_double(" : "@jeandle.memcmp(";
                before.assertPresent(op);
                int allocations = target == bytes || target == chars || target == bools
                        || target == ints || target == floats ? 2 : 1;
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
                after.assertAbsent(op);
                if (target == repeated) {
                    after.assertLineCount("load <16 x i8>, ptr addrspace(1)", 1);
                    after.assertPresent("shufflevector");
                }
                if (target == window) {
                    after.assertLineCount("load i8, ptr addrspace(1)", 17);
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

        public static boolean bools(boolean x, boolean y) {
            return Arrays.equals(new boolean[] {true, x}, new boolean[] {true, y});
        }

        public static boolean shorts(short x, short[] other) {
            return Arrays.equals(new short[] {x, -1, 257}, other);
        }

        public static boolean ints(int x, int y) {
            return Arrays.equals(new int[] {1, x, -1}, new int[] {1, y, -1});
        }

        public static boolean longs(long x, long[] other) {
            return Arrays.equals(new long[] {x, 1L << 40}, other);
        }

        public static boolean floats(float x, float y) {
            return Arrays.equals(new float[] {x, -0.0f}, new float[] {y, -0.0f});
        }

        public static boolean doubles(double x, double[] other) {
            return Arrays.equals(new double[] {Double.NaN, x}, other);
        }

        public static boolean mixed(byte x, byte[] other) {
            return Arrays.equals(new byte[] {x, 0, 42}, other);
        }

        public static boolean repeated(byte x, byte y, byte[] other) {
            return Arrays.equals(new byte[] {x, y, x, y, x, y, x, y, x, y, x, y, x, y, x, y}, other);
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
            byte[] key = new byte[16];
            repeated((byte) 0, (byte) 0, key);
            empty(zeroLength);
            fromStatic((byte) 0, (byte) 0);
            fromField(holder, (byte) 0, (byte) 0);
            fromMerge(holder, true, (byte) 0, (byte) 0);
            bools(true, true);
            shorts((short) 0, new short[] {0, -1, 257});
            ints(0, 0);
            longs(0L, new long[] {0L, 1L << 40});
            floats(0.0f, 0.0f);
            doubles(0.0, new double[] {Double.NaN, 0.0});
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            Asserts.assertTrue(bools(false, false));
            Asserts.assertFalse(bools(true, false));
            Asserts.assertTrue(shorts(Short.MIN_VALUE, new short[] {Short.MIN_VALUE, -1, 257}));
            Asserts.assertFalse(shorts((short) 0, new short[] {0, -1, 1}));
            Asserts.assertTrue(ints(Integer.MIN_VALUE, Integer.MIN_VALUE));
            Asserts.assertFalse(ints(Integer.MIN_VALUE, 0));
            Asserts.assertTrue(longs(Long.MIN_VALUE, new long[] {Long.MIN_VALUE, 1L << 40}));
            Asserts.assertFalse(longs(0L, new long[] {0L, 0L}));
            Asserts.assertTrue(floats(Float.intBitsToFloat(0xff800001), Float.NaN));
            Asserts.assertFalse(floats(-0.0f, +0.0f));
            Asserts.assertTrue(floats(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY));
            Asserts.assertFalse(floats(Float.NaN, Float.POSITIVE_INFINITY));
            double nan = Double.longBitsToDouble(0xfff0000000000001L);
            Asserts.assertTrue(doubles(Double.NaN, new double[] {nan, nan}));
            Asserts.assertTrue(doubles(1.0, new double[] {nan, 1.0}));
            Asserts.assertFalse(doubles(0.0, new double[] {nan, -0.0}));
            Asserts.assertFalse(doubles(1.0, new double[] {Double.POSITIVE_INFINITY, 1.0}));
            Asserts.assertFalse(doubles(nan, new double[] {nan}));
            Asserts.assertFalse(doubles(nan, null));

            for (int i = 0; i < 512; ++i) {
                byte x = (byte) i;
                char c = (char) (i * 257);
                boolean same = (i & 1) == 0;
                byte y = same ? x : (byte) ~x;
                char d = same ? c : (char) (c ^ 0x8000);
                Asserts.assertEquals(bytes(x, y), same);
                Asserts.assertEquals(chars(c, d), same);
                for (int j = 0; j < key.length; j += 2) {
                    key[j] = x;
                    key[j + 1] = y;
                }
                Asserts.assertTrue(repeated(x, y, key));
                key[i % key.length] ^= 1;
                Asserts.assertFalse(repeated(x, y, key));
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
