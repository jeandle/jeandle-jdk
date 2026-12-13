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
 * @summary Fold windows are bounded by the virtual arrays, not by a fixed
 *          byte or element count. A comparison folds up to the array
 *          virtualization cap and stays a call one byte past it.
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:-UseCompressedOops
 *      compiler.jeandle.pea.TestPEAFoldWindows
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:+UseCompressedOops
 *      -XX:+UseCompressedClassPointers compiler.jeandle.pea.TestPEAFoldWindows
 */

package compiler.jeandle.pea;

import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.Arrays;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

public class TestPEAFoldWindows {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestPEAFoldWindows$TestWrapper";
    private static final String ADD_EXPORTS =
            "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED";

    public static void main(String[] args) throws Exception {
        Method equals = TestWrapper.class.getMethod("testEquals");
        Method equalsAtCap = TestWrapper.class.getMethod("testEqualsAtCap");
        Method equalsBeyondCap = TestWrapper.class.getMethod("testEqualsBeyondCap");
        Method packed = TestWrapper.class.getMethod("testPacked", long.class, long.class,
                long.class, long.class, byte.class);
        Method local = TestWrapper.class.getMethod("testLocalCopy", int.class);
        Method copy = TestWrapper.class.getMethod("testCopy", int.class);
        Method unsafe = TestWrapper.class.getMethod("testUnsafeCopy", int.class);
        Method[] targets = {equals, equalsAtCap, equalsBeyondCap, packed, local, copy, unsafe};
        // A child VM inherits neither this VM's heap size nor its compressed
        // reference layout; both decide whether a loaded heap reference is
        // narrow, as the static array of the copy target is.
        String[] layout = {
                "-Xmx256m",
                PEATestUtils.useCompressedOops() ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops",
                PEATestUtils.useCompressedClassPointers()
                        ? "-XX:+UseCompressedClassPointers" : "-XX:-UseCompressedClassPointers"};
        // Unsafe.copyMemory is inlined as its checks and the copy. The checks
        // are calls of their own; one that takes an array as an argument makes
        // the array escape, so the whole chain is inlined.
        Executable[] unsafeCopyChain = {
                Unsafe.class.getDeclaredMethod("copyMemory", Object.class, long.class,
                        Object.class, long.class, long.class),
                Unsafe.class.getDeclaredMethod("copyMemoryChecks", Object.class, long.class,
                        Object.class, long.class, long.class),
                Unsafe.class.getDeclaredMethod("checkSize", long.class),
                Unsafe.class.getDeclaredMethod("checkPrimitivePointer", Object.class,
                        long.class),
                Unsafe.class.getDeclaredMethod("checkPointer", Object.class, long.class),
                Unsafe.class.getDeclaredMethod("checkPrimitiveArray", Class.class),
                Unsafe.class.getDeclaredMethod("checkOffset", Object.class, long.class)};

        PEATestUtils.RunBuilder behaviour = PEATestUtils.behaviorRun(WRAPPER, targets)
                .extraFlags(ADD_EXPORTS).extraFlags(layout);
        PEATestUtils.RunBuilder shape = PEATestUtils.shapeRun(WRAPPER, targets)
                .extraFlags(ADD_EXPORTS).extraFlags(layout);
        for (Executable executable : unsafeCopyChain) {
            behaviour.inline(executable);
            shape.inline(executable);
        }
        behaviour.runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run = shape.run()) {
            assertFolded(run, equals, 2, "@jeandle.memcmp(");
            assertFolded(run, equalsAtCap, 2, "@jeandle.memcmp(");
            assertNotFolded(run, equalsBeyondCap, 2, "@jeandle.memcmp(");
            assertFolded(run, packed, 2, "@jeandle.memcmp(");
            var privateCopy = run.report(local);
            privateCopy.round0Before().assertPresent("@jeandle.copy(");
            privateCopy.finalAfter().assertAbsent("@jeandle.copy(");
            Asserts.assertEquals(privateCopy.finalAfter().peaAllocCount(), 1, "concrete destination");
            privateCopy.finalAfter().assertLineCount("store atomic i32 ", 8);
            assertFolded(run, copy, 1, "@jeandle.copy(");
            run.report(copy).finalAfter().assertLineCount("store atomic i32 ", 12);
            // The copied payload cannot change the static reference to sink.
            run.finalIR(copy).assertLineCount("load atomic ptr addrspace(", 1);
            assertFolded(run, unsafe, 2, "@jeandle.unsafe_copy_memory(");
        }
    }

    private static void assertFolded(PEATestUtils.RunResult run, Method target,
                                     int allocations, String operation) throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), allocations,
                target + ": source allocations");
        before.assertPresent(operation);
        PEATestUtils.IRBody after = report.finalAfter();
        after.assertAbsent(operation);
        Asserts.assertEquals(after.peaAllocCount(), 0, target + ": PEA-final allocations");
        // The final dump is lowered code and names no JavaOp; only the
        // allocation can be told apart there.
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), 0,
                target + ": final dump allocation");
    }

    // The operands are longer than the virtualization cap: PEA does not
    // analyze them, the comparison stays a call and both arrays are
    // allocated for it.
    private static void assertNotFolded(PEATestUtils.RunResult run, Method target,
                                        int allocations, String operation) throws Exception {
        PEATestUtils.PEAReport report = run.report(target);
        PEATestUtils.IRBody before = report.round0Before();
        Asserts.assertEquals(before.peaAllocCount(), allocations,
                target + ": source allocations");
        before.assertPresent(operation);
        PEATestUtils.PEARound first = report.round(0);
        Asserts.assertEquals(first.neverEscapes() + first.partiallyEscapes()
                + first.alwaysEscapes(), 0, target + ": allocations PEA classifies");
        PEATestUtils.IRBody after = report.finalAfter();
        after.assertPresent(operation);
        Asserts.assertEquals(after.peaAllocCount(), allocations,
                target + ": PEA-final allocations");
        // The final dump is lowered code and names no JavaOp; only the
        // allocation can be told apart there.
        Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), allocations,
                target + ": final dump allocation");
    }

    public static class TestWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final long BYTE_BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
        private static int[] sink = new int[16];

        private static volatile byte b0, b1, b2, b3, tail;

        public static void main(String[] args) throws Exception {
            // Each target runs once so that the classes and methods it uses
            // are resolved in the wrapper's constant pool before the level-4
            // compile; an unresolved entry compiles to a deoptimization stub.
            testEquals();
            testEqualsAtCap();
            testEqualsBeyondCap();
            testPacked(0, 0, 0, 0, (byte) 0);
            testLocalCopy(1);
            testCopy(1);
            testUnsafeCopy(1);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x13198A2E03707344L;
            for (int i = 0; i < 512; ++i) {
                b0 = (byte) i;
                b1 = (byte) (i + 1);
                b2 = (byte) (i + 2);
                b3 = (byte) (i + 3);
                tail = b0;
                int equal = testEquals() ? 1 : 0;
                Asserts.assertEquals(equal, 1, "equal payloads " + i);
                int equalAtCap = testEqualsAtCap() ? 1 : 0;
                Asserts.assertEquals(equalAtCap, 1, "equal payloads at the cap " + i);
                int equalBeyondCap = testEqualsBeyondCap() ? 1 : 0;
                Asserts.assertEquals(equalBeyondCap, 1, "equal payloads past the cap " + i);
                tail = b3;
                int differing = testEquals() ? 1 : 0;
                Asserts.assertEquals(differing, 0, "last byte differs " + i);
                int differingAtCap = testEqualsAtCap() ? 1 : 0;
                Asserts.assertEquals(differingAtCap, 0, "last byte differs at the cap " + i);
                int differingBeyondCap = testEqualsBeyondCap() ? 1 : 0;
                Asserts.assertEquals(differingBeyondCap, 0, "last byte differs past the cap " + i);
                long x = 0x0123456789ABCDEFL * i;
                long y = Long.reverse(x);
                long bit = 1L << (i & 63);
                Asserts.assertTrue(testPacked(x, y, x, y, (byte) 0));
                Asserts.assertFalse(testPacked(x, y, x ^ bit, y, (byte) 0));
                Asserts.assertFalse(testPacked(x, y, x, y ^ bit, (byte) 0));
                Asserts.assertFalse(testPacked(x, y, x, y, (byte) 1));
                Asserts.assertEquals(testLocalCopy(i), (i & 15) < 8 ? i : 0);
                int copied = testCopy(i);
                Asserts.assertEquals(copied, i + 11, "copied tail " + i);
                int moved = testUnsafeCopy(i);
                Asserts.assertEquals(moved, (byte) i + (byte) (i + 32), "copied window " + i);
                digest = 31 * digest + equal;
                digest = 31 * digest + equalAtCap;
                digest = 31 * digest + equalBeyondCap;
                digest = 31 * digest + differing;
                digest = 31 * digest + differingAtCap;
                digest = 31 * digest + differingBeyondCap;
                digest = 31 * digest + copied;
                digest = 31 * digest + moved;
            }
            System.out.println("PEA-RESULT:" + Long.toUnsignedString(digest, 16));
        }

        // The arrays are written by explicit stores: a fill loop would not be
        // expanded before PEA and its stores would keep the payload unknown.
        public static boolean testEquals() {
            byte[] left = {b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0};
            byte[] right = {b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, tail};
            return Arrays.equals(left, right);
        }

        // 128 bytes is the longest array PEA virtualizes: its length cap.
        public static boolean testEqualsAtCap() {
            byte[] left = {b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0};
            byte[] right = {b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, tail};
            return Arrays.equals(left, right);
        }

        // 129 bytes is one element past the virtualization cap.
        public static boolean testEqualsBeyondCap() {
            byte[] left = {b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b0};
            byte[] right = {b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0, b1, b2, b3, b0,
                    tail};
            return Arrays.equals(left, right);
        }

        public static boolean testPacked(long x, long y, long u, long v, byte last) {
            byte[] left = new byte[17];
            byte[] right = new byte[17];
            U.putLong(left, BYTE_BASE, x);
            U.putLong(left, BYTE_BASE + 8, y);
            U.putLong(right, BYTE_BASE, u);
            U.putLong(right, BYTE_BASE + 8, v);
            right[16] = last;
            return Arrays.equals(left, right);
        }

        public static int testLocalCopy(int x) {
            int[] source = {x, x, x, x, x, x, x, x};
            int[] target = new int[256];
            System.arraycopy(source, 0, target, 0, source.length);
            return target[x & 15];
        }

        public static int testCopy(int x) {
            int[] source = {x, x + 1, x + 2, x + 3, x + 4, x + 5, x + 6, x + 7,
                    x + 8, x + 9, x + 10, x + 11};
            System.arraycopy(source, 0, sink, 0, 12);
            return sink[11];
        }

        public static int testUnsafeCopy(int x) {
            byte[] source = {(byte) x, (byte) (x + 1), (byte) (x + 2), (byte) (x + 3),
                    (byte) (x + 4), (byte) (x + 5), (byte) (x + 6), (byte) (x + 7),
                    (byte) (x + 8), (byte) (x + 9), (byte) (x + 10), (byte) (x + 11),
                    (byte) (x + 12), (byte) (x + 13), (byte) (x + 14), (byte) (x + 15),
                    (byte) (x + 16), (byte) (x + 17), (byte) (x + 18), (byte) (x + 19),
                    (byte) (x + 20), (byte) (x + 21), (byte) (x + 22), (byte) (x + 23),
                    (byte) (x + 24), (byte) (x + 25), (byte) (x + 26), (byte) (x + 27),
                    (byte) (x + 28), (byte) (x + 29), (byte) (x + 30), (byte) (x + 31),
                    (byte) (x + 32)};
            byte[] target = new byte[33];
            U.copyMemory(source, BYTE_BASE, target, BYTE_BASE, 33);
            return target[0] + target[32];
        }
    }
}
