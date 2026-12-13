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
 * Targeted microbenchmarks for PEA JavaOp folds:
 *   - jeandle.memcmp on virtual byte/char array payloads, virtual against
 *     virtual and virtual against a concrete operand
 *   - validated arraycopy from a virtual primitive array to a concrete array
 *   - jeandle.unsafe_copy_memory with one or two virtual primitive arrays
 *   - one-sided aastore predicates (jeandle.array_store_check)
 *   - jeandle.reference_refers_to with a fresh referent argument
 *   - getClass / arraylength on merges of fresh allocations, including
 *     loop-carried merges
 *
 * Every workload returns a value so JMH's Blackhole consumes it. Inputs are
 * volatile fields so the computation cannot be hoisted out of the measurement
 * loop or folded by the compiler. Arrays are written by explicit element
 * stores in the benchmark itself: a helper, or a fill loop whose trip count
 * is not a compile-time constant, would leave the payload unknown to the
 * folds.
 */
package org.openjdk.bench.jeandle;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import jdk.internal.misc.Unsafe;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "-XX:CompileCommand=inline,jdk.internal.misc.Unsafe::*",
        "-XX:CompileCommand=inline,java.lang.ref.Reference::refersTo*",
        "-XX:CompileCommand=dontinline,org.openjdk.bench.jeandle.PEAJavaOpFolds::eqArg*"})
public class PEAJavaOpFolds {

    static final Unsafe U = Unsafe.getUnsafe();
    static final long BYTE_BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
    static final long INT_BASE = Unsafe.ARRAY_INT_BASE_OFFSET;
    static final long LONG_BASE = Unsafe.ARRAY_LONG_BASE_OFFSET;
    static final long DOUBLE_BASE = Unsafe.ARRAY_DOUBLE_BASE_OFFSET;

    // Volatile inputs: a reload per call keeps each benchmark honest.
    volatile byte bx, by, bz, bw;
    volatile char cx, cy;
    volatile int ix, iy, iz;
    volatile long lx, ly;
    volatile double dx, dy;
    volatile boolean flag;
    volatile Object arg;

    // Alternating branch selector. Unlike a constant profiled flag, a mutable
    // counter keeps both arms of a merge live through compilation.
    int toggle;
    volatile int trips = 3;
    static volatile Object published;

    // Concrete arrays (static fields always escape).
    static int[] destInt = new int[160];   // holds the largest copy of this file
    static long[] destLong = new long[9];
    static double[] destDouble = new double[9];
    static byte[] destByte = new byte[40];
    static byte[] concreteBytes16 = new byte[16];
    static byte[] concreteBytes8 = new byte[8];
    static byte[] concreteBytes3 = new byte[3];
    static byte[] concreteBytes33 = new byte[33];
    static byte[] concreteBytes64 = new byte[64];
    static Object[] concreteObjects = new Object[4];

    static final ReferenceQueue<Object> QUEUE = new ReferenceQueue<>();
    static final Object REFERENT = new Object();
    static final WeakReference<Object> WEAK = new WeakReference<>(REFERENT, QUEUE);

    interface Op { int apply(int x); }
    static final class Plus implements Op {
        final int c;
        Plus(int c) { this.c = c; }
        public int apply(int x) { return x + c; }
    }
    static int helper(Op o, int x) { return o.apply(x); }

    static class P { final int v; P(int v) { this.v = v; } }
    static final class A { final int v; A(int v) { this.v = v; } }
    static final class B { final int v; B(int v) { this.v = v; } }

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        bx = 3; by = 5; bz = (byte) 200; bw = (byte) 255;
        cx = 0x8001; cy = 0x1234;
        ix = 7; iy = 11; iz = -13;
        lx = 0x0102030405060708L; ly = 0x1122334455667788L;
        dx = 1.5; dy = -2.25;
        flag = true;
        arg = "arg";
        byte[] pattern = {3, 5, (byte) 200, (byte) 255};
        for (int i = 0; i < concreteBytes3.length; i++) concreteBytes3[i] = pattern[i % 4];
        for (int i = 0; i < concreteBytes8.length; i++) concreteBytes8[i] = pattern[i % 4];
        for (int i = 0; i < concreteBytes16.length; i++) concreteBytes16[i] = pattern[i % 4];
        for (int i = 0; i < 33; i++) concreteBytes33[i] = pattern[i % 4];
        for (int i = 0; i < 64; i++) concreteBytes64[i] = pattern[i % 4];
    }

    // ---------------- A. Arrays.equals: virtual vs virtual ----------------

    @Benchmark public boolean equalsVirtualInts() {
        return Arrays.equals(new int[] {ix, iy, iz, ix}, new int[] {ix, iy, iz, ix});
    }

    @Benchmark public boolean equalsVirtualDoubles() {
        return Arrays.equals(new double[] {dx, dy}, new double[] {dx, dy});
    }

    @Benchmark public boolean equalsVirtualBytes2() {
        byte[] a = {bx, by}, b = {bx, by};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes8() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw}, b = {bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes16() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        byte[] b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes17() {   // beyond two compared words
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx};
        byte[] b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes8LastDiffers() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw}, b = {bx, by, bz, bw, bx, by, bz, bx};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualChars4() {    // 8 bytes
        char[] a = {cx, cy, cx, cy}, b = {cx, cy, cx, cy};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualChars8() {    // 16 bytes
        char[] a = {cx, cy, cx, cy, cx, cy, cx, cy}, b = {cx, cy, cx, cy, cx, cy, cx, cy};
        return Arrays.equals(a, b);
    }

    // ---------------- A2. Arrays.equals: virtual vs concrete ----------------

    @Benchmark public boolean equalsVirtualConcrete3() {
        byte[] a = {bx, by, bz};
        return Arrays.equals(a, concreteBytes3);
    }

    @Benchmark public boolean equalsVirtualConcrete8() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, concreteBytes8);
    }

    @Benchmark public boolean equalsVirtualConcrete16() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, concreteBytes16);
    }

    @Benchmark public boolean equalsConcreteVirtual8() {
        byte[] b = {bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(concreteBytes8, b);
    }

    // The concrete operand as a method argument. The helper stays out of line
    // so the array keeps its parameter form inside the compiled body.
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static boolean eqArg3(byte[] other, byte x, byte y, byte z) {
        byte[] a = {x, y, z};
        return Arrays.equals(a, other);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static boolean eqArg8(byte[] other, byte w, byte x, byte y, byte z) {
        byte[] a = {w, x, y, z, w, x, y, z};
        return Arrays.equals(a, other);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static boolean eqArg16(byte[] other, byte w, byte x, byte y, byte z) {
        byte[] a = {w, x, y, z, w, x, y, z, w, x, y, z, w, x, y, z};
        return Arrays.equals(a, other);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static boolean eqArgCallOnly(byte[] other, byte x, byte y) {   // control: call overhead only
        return other != null && other.length == 8 && x == y;
    }

    @Benchmark public boolean equalsVirtualConcreteArg3() {
        return eqArg3(concreteBytes3, bx, by, bz);
    }

    @Benchmark public boolean equalsVirtualConcreteArg8() {
        return eqArg8(concreteBytes8, bx, by, bz, bw);
    }

    @Benchmark public boolean equalsVirtualConcreteArg16() {
        return eqArg16(concreteBytes16, bx, by, bz, bw);
    }

    @Benchmark public boolean equalsVirtualConcreteArgCallOnly() {
        return eqArgCallOnly(concreteBytes8, bx, by);
    }

    // ---------------- B. System.arraycopy: virtual source, concrete destination ----------------

    @Benchmark public int arraycopyVirtualToConcreteInt2() {
        int[] s = {ix, iy};
        System.arraycopy(s, 0, destInt, 0, 2);
        return destInt[1];
    }

    @Benchmark public int arraycopyVirtualToConcreteInt4() {
        int[] s = {ix, iy, iz, ix};
        System.arraycopy(s, 0, destInt, 2, 4);
        return destInt[5];
    }

    @Benchmark public int arraycopyVirtualToConcreteInt8() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy};
        System.arraycopy(s, 0, destInt, 0, 8);
        return destInt[7];
    }

    @Benchmark public int arraycopyVirtualToConcreteInt9() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy, iz};
        System.arraycopy(s, 0, destInt, 0, 9);
        return destInt[8];
    }

    @Benchmark public long arraycopyVirtualToConcreteLong4() {
        long[] s = {lx, ly, lx, ly};
        System.arraycopy(s, 0, destLong, 0, 4);
        return destLong[3];
    }

    @Benchmark public double arraycopyVirtualToConcreteDouble4() {
        double[] s = {dx, dy, dx, dy};
        System.arraycopy(s, 0, destDouble, 0, 4);
        return destDouble[3];
    }

    // ---------------- C. Unsafe.copyMemory ----------------

    @Benchmark public int unsafeCopyVirtualBytes4() {
        byte[] s = {bx, by, bz, bw}, d = new byte[4];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 4);
        return d[0] + d[3];
    }

    @Benchmark public int unsafeCopyVirtualBytes8() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw}, d = new byte[8];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 8);
        return d[0] + d[7];
    }

    @Benchmark public int unsafeCopyVirtualBytes16() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw}, d = new byte[16];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 16);
        return d[0] + d[15];
    }

    @Benchmark public int unsafeCopyVirtualBytes32() {
        byte[] s = new byte[32], d = new byte[32];
        for (int i = 0; i < 32; i++) s[i] = (byte) (bx + i);
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 32);
        return d[0] + d[31];
    }

    @Benchmark public int unsafeCopyVirtualOverlap() {
        int[] s = {ix, iy, iz, ix};
        U.copyMemory(s, INT_BASE + 1, s, INT_BASE + 5, 8);
        return s[1] + s[2];
    }

    @Benchmark public int unsafeCopyConcreteToVirtual8() {
        byte[] d = new byte[8];
        U.copyMemory(concreteBytes8, BYTE_BASE, d, BYTE_BASE, 8);
        return d[0] + d[7];
    }

    // A null base denotes a native address. Guard the same reference used
    // by copyMemory so this path remains heap-only after caller inlining.
    @Benchmark public int unsafeCopyNonNullConcreteToVirtual8() {
        byte[] s = concreteBytes8;
        if (s == null) {
            return 0;
        }
        byte[] d = new byte[8];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 8);
        return d[0] + d[7];
    }

    @Benchmark public int unsafeCopyDynamicLength() {
        byte[] d = new byte[8];
        U.copyMemory(concreteBytes8, BYTE_BASE, d, BYTE_BASE, ix & 7);
        return d[0] + d[6];
    }

    @Benchmark public int unsafeCopyVirtualToConcrete8() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw};
        U.copyMemory(s, BYTE_BASE, destByte, BYTE_BASE, 8);
        return destByte[0] + destByte[7];
    }

    @Benchmark public int unsafeCopyVirtualToNonNullConcrete8() {
        byte[] d = destByte;
        if (d == null) {
            return 0;
        }
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw};
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 8);
        return d[0] + d[7];
    }

    // ---------------- D. aastore predicates ----------------

    // An Object[] takes any reference, so the check folds to true.
    @Benchmark public Object aastoreVirtualArrayUnknownValue() {
        Object[] a = new Object[2];
        a[0] = arg; a[1] = arg;
        return a[0];
    }

    // Control: the value's class is checked against the component class.
    @Benchmark public Object aastoreVirtualStringArrayUnknownValue() {
        Object[] a = new String[2];
        a[0] = arg; a[1] = "k";
        return a[0];
    }

    @Benchmark public Object aastoreVirtualArrayNullValue() {    // a null value always passes
        Object[] a = new String[2];
        a[0] = null; a[1] = null;
        return a[1];
    }

    // The stored P is returned, so it escapes and stays allocated.
    @Benchmark public Object aastoreVirtualArrayVirtualValue() {
        Object[] a = new Object[2];
        P p = new P(ix);
        a[0] = p; a[1] = p;
        return a[0];
    }

    @Benchmark public int aastoreConcreteArrayVirtualValue() {   // control: array is a static field
        concreteObjects[0] = new P(ix);
        return ((P) concreteObjects[0]).v;
    }

    // String constants into an Object[].
    @Benchmark public Object aastoreVirtualArrayKnownCompatible() {
        Object[] a = new Object[2];
        a[0] = "s"; a[1] = "t";
        return a[1];
    }

    static final class Tag {
        final int v;
        Tag(int v) { this.v = v; }
    }

    static final Tag HELD_TAG = new Tag(1);
    static volatile Tag NULL_TAG;

    // The value merges null with an instance of a final class that is
    // unrelated to the component class, and the store is reached only for
    // null: its check reduces to a null test.
    // Its fail path is never taken, so it shows code size, not time.
    @Benchmark public Object aastoreVirtualArrayDisjointExactValue() {
        boolean nonNull = (++toggle & 1) != 0;
        Object merged = nonNull ? HELD_TAG : NULL_TAG;
        Tag value = (Tag) merged;
        Object[] a = new String[2];
        if (nonNull) {
            return a[0];
        }
        a[0] = "s";
        a[1] = value;
        return a[0];
    }

    // ---------------- E. Reference.refersTo ----------------

    @Benchmark public boolean refersToFresh() {
        return WEAK.refersTo(new Object());
    }

    @Benchmark public boolean refersToConcrete() {              // control: no allocation involved
        return WEAK.refersTo(arg);
    }

    // ---------------- F. getClass / arraylength on merges of fresh allocations ----------------

    @Benchmark public int arrayLengthPhi() {
        boolean f = (++toggle & 1) != 0;
        int[] a = f ? new int[3] : new int[7];
        return a.length;
    }

    @Benchmark public int arrayLengthPhiSelect3() {
        int t = ++toggle & 3;                                   // lengths 5, 11, 11, 2
        int[] a = t == 0 ? new int[2] : (t == 1 ? new int[5] : new int[11]);
        return a.length;
    }

    @Benchmark public int arrayLengthSamePhi() {                // control: identical lengths
        boolean f = (++toggle & 1) != 0;
        int[] a = f ? new int[3] : new int[3];
        return a.length;
    }

    @Benchmark public Class<?> getClassPhi() {
        boolean f = (++toggle & 1) != 0;
        Object o = f ? new A(ix) : new B(ix);
        return o.getClass();
    }

    @Benchmark public boolean instanceOfPhi() {
        boolean f = (++toggle & 1) != 0;
        Object o = f ? new A(ix) : new B(ix);
        return o instanceof B;
    }

    @Benchmark public Class<?> getClassSamePhi() {              // control: identical classes
        boolean f = (++toggle & 1) != 0;
        Object o = f ? new A(ix) : new A(iy);
        return o.getClass();
    }

    // Each bit decides whether to replace the receiver or carry it over
    // the backedge. The zero mask keeps the initial allocation throughout.
    @CompilerControl(CompilerControl.Mode.INLINE)
    private int loopLength(boolean publish) {
        int mask = ++toggle;
        int[] a = new int[5];
        for (int i = 0; i < trips; i++) {
            if ((mask & (1 << i)) != 0) {
                a = new int[3];
            }
        }
        if (publish) {
            published = a;
        }
        return a.length;
    }

    @Benchmark public int arrayLengthLoopPhi() {
        return loopLength(false);
    }

    @Benchmark public int arrayLengthLoopPhiPublished() {
        return loopLength(true);
    }

    @CompilerControl(CompilerControl.Mode.INLINE)
    private Class<?> loopClass(boolean publish) {
        int mask = ++toggle;
        Object o = new A(ix);
        for (int i = 0; i < trips; i++) {
            if ((mask & (1 << i)) != 0) {
                o = new B(iy);
            }
        }
        if (publish) {
            published = o;
        }
        return o.getClass();
    }

    @Benchmark public Class<?> getClassLoopPhi() {
        return loopClass(false);
    }

    @Benchmark public Class<?> getClassLoopPhiPublished() {
        return loopClass(true);
    }

    @Benchmark public int arrayLengthUniformLoopPublished() {
        int[] a = new int[4];
        int[] b = new int[4];
        a[0] = ix;
        b[0] = iy;
        int mask = ++toggle;
        for (int i = 0; i < trips; i++) {
            a = (mask & (1 << i)) != 0 ? b : a;
        }
        published = a;
        return a.length;
    }

    @Benchmark public boolean equalsPackedWords() {
        byte[] a = new byte[16];
        byte[] b = new byte[16];
        U.putLong(a, BYTE_BASE, lx);
        U.putLong(a, BYTE_BASE + 8, ly);
        U.putLong(b, BYTE_BASE, lx);
        U.putLong(b, BYTE_BASE + 8, ly);
        return Arrays.equals(a, b);
    }

    @Benchmark public int arraycopyToPrivateArray() {
        int x = ix;
        int[] src = {x, x, x, x, x, x, x, x};
        int[] dst = new int[256];
        System.arraycopy(src, 0, dst, 0, src.length);
        return dst[++toggle & 15];
    }

    // ------------- I. Wide windows, at the virtualization cap and just beyond it -------------

    @Benchmark public boolean equalsVirtualBytes24() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw},
                 b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes33() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx},
                 b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx};
        return Arrays.equals(a, b);
    }

    @Benchmark public boolean equalsVirtualBytes64() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw},
                 b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, b);
    }

    // The concrete operand is a static field, which reaches the comparison as
    // a decoded narrow reference under compressed oops.
    @Benchmark public boolean equalsVirtualConcrete33() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx};
        return Arrays.equals(a, concreteBytes33);
    }

    @State(Scope.Thread)
    public static class Keys {
        @Param({"equal", "first", "last"})
        public String position;
        final byte[][] keys = new byte[2][64];

        @Setup
        public void setup() {
            for (int k = 0; k < keys.length; k++) {
                for (int j = 0; j < keys[k].length; j++) {
                    keys[k][j] = (byte) (k + (j & 7));
                }
                if (!position.equals("equal")) {
                    keys[k][position.equals("first") ? 0 : 63] ^= 1;
                }
            }
        }
    }

    // A temporary lookup key with eight reusable runtime bytes.
    @Benchmark public boolean equalsRepeatedKey64(Keys state) {
        int p = toggle++ & 1;
        byte a = (byte) p, b = (byte) (p + 1), c = (byte) (p + 2), d = (byte) (p + 3);
        byte e = (byte) (p + 4), f = (byte) (p + 5), g = (byte) (p + 6), h = (byte) (p + 7);
        byte[] query = {a, b, c, d, e, f, g, h, a, b, c, d, e, f, g, h,
                        a, b, c, d, e, f, g, h, a, b, c, d, e, f, g, h,
                        a, b, c, d, e, f, g, h, a, b, c, d, e, f, g, h,
                        a, b, c, d, e, f, g, h, a, b, c, d, e, f, g, h};
        return Arrays.equals(query, state.keys[p]);
    }

    @Benchmark public boolean equalsVirtualConcrete64() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, concreteBytes64);
    }

    @Benchmark public int arraycopyVirtualToConcreteInt16() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix};
        System.arraycopy(s, 0, destInt, 0, 16);
        return destInt[15];
    }

    @Benchmark public int arraycopyVirtualToConcreteInt32() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix,
                   ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix, iy, iz, ix};
        System.arraycopy(s, 0, destInt, 0, 32);
        return destInt[31];
    }

    // At the virtualization cap of 128 elements.
    @Benchmark public boolean equalsVirtualBytes128() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw},
                 b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw};
        return Arrays.equals(a, b);
    }

    // One element past the cap, so the arrays are not fold candidates (control).
    @Benchmark public boolean equalsVirtualBytes129() {
        byte[] a = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx},
                 b = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx};
        return Arrays.equals(a, b);
    }

    // At the virtualization cap of 128 elements.
    @Benchmark public int arraycopyVirtualToConcreteInt128() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy};
        System.arraycopy(s, 0, destInt, 0, 128);
        return destInt[127];
    }

    // One element past the cap, so the source array is not a fold candidate (control).
    @Benchmark public int arraycopyVirtualToConcreteInt129() {
        int[] s = {ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy,
                   iz, ix, iy, iz, ix, iy, iz, ix,
                   iy, iz, ix, iy, iz, ix, iy, iz,
                   ix, iy, iz, ix, iy, iz, ix, iy, iz};
        System.arraycopy(s, 0, destInt, 0, 129);
        return destInt[128];
    }

    // One element past the cap, so the arrays are not fold candidates (control).
    @Benchmark public int unsafeCopyVirtualBytes129() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx},
                 d = new byte[129];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 129);
        return d[0] + d[128];
    }

    @Benchmark public int unsafeCopyVirtualBytes64() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw},
                 d = new byte[64];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 64);
        return d[0] + d[63];
    }

    // At the virtualization cap of 128 elements: the last size that can fold.
    @Benchmark public int unsafeCopyVirtualBytes128() {
        byte[] s = {bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw,
                    bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw, bx, by, bz, bw},
                 d = new byte[128];
        U.copyMemory(s, BYTE_BASE, d, BYTE_BASE, 128);
        return d[0] + d[127];
    }

    // ---------------- G. virtual call on a merge of fresh allocations ----------------
    // The merged receiver keeps an exact Klass, so the call devirtualizes by
    // type and needs no jeandle.assume_java_type narrowing.

    @Benchmark public int callOnMergedReceiver() {
        boolean f = (++toggle & 1) != 0;
        Op o = f ? new Plus(ix) : new Plus(iy);
        return helper(o, iz);
    }
}
