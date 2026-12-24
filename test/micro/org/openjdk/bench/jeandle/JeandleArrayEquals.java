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
 *
 */
package org.openjdk.bench.jeandle;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * Benchmark for the {@code _equalsB} / {@code _equalsC} intrinsics
 * ({@code java.util.Arrays.equals(byte[], byte[])} and
 * {@code Arrays.equals(char[], char[])}) under Jeandle, compared against C2.
 *
 * Jeandle lowers both intrinsics to {@code jeandle.memcmp} (the hand
 * vectorized template in templatemodule/template.ll, bcmp semantics: 32-byte
 * vector loop with overlapping tail, 8-byte path, byte loop under 8). C2
 * expands the same
 * intrinsics with its own vectorized-mismatch-style code. This harness
 * exercises every dispatch path and both early-exit extremes.
 *
 * Jeandle replaces C2 in the tier-4 compiler slot, so an A/B is just the
 * -XX:+/-UseJeandleCompiler flag on otherwise identical runs. Run the
 * benchmarks.jar twice and diff, e.g.:
 *
 *   $JDK/bin/java -jar benchmarks.jar JeandleArrayEquals \
 *       -jvmArgsAppend "-XX:+UseJeandleCompiler"
 *   $JDK/bin/java -jar benchmarks.jar JeandleArrayEquals \
 *       -jvmArgsAppend "-XX:-UseJeandleCompiler"
 *
 * or through the build:
 *
 *   make CONF=release test TEST='micro:org.openjdk.bench.jeandle.JeandleArrayEquals' \
 *       MICRO_VM_OPTIONS="-XX:-UseJeandleCompiler"
 *
 * The default sizes cover the memcmp template dispatch on byte length
 * (7 &lt; 8: byte loop; 11: qword loop; &gt;= 32: vector loop),
 * a typical small-array case, and large arrays where the vector loop
 * dominates. char[] doubles the byte length. Quick runs can subset with
 * {@code -p size=80} / {@code -f 1}.
 *
 * Both compilers run with the same compressed-oop setting: Jeandle keeps
 * {@code UseCompressedOops} as configured and adds a narrow-oop address
 * space to its data layout accordingly.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3)
public class JeandleArrayEquals {

    @Param({"7", "11", "80", "1024", "8192"})
    int size;

    // volatile: without it, LLVM hoists the readnone memcmp out of the JMH
    // stub loop (nothing in the loop writes the arrays once the blackhole
    // stores are scalar-replaced), and the benchmark measures nothing. A
    // volatile load must stay in the loop. C2 does not perform the hoist,
    // so this affects both compilers symmetrically and adds ~1 cycle/op.
    volatile byte[] bytesA;
    volatile byte[] bytesEqual;
    volatile byte[] bytesDiffFirst;
    volatile byte[] bytesDiffMid;
    volatile byte[] bytesDiffLast;

    volatile char[] charsA;
    volatile char[] charsEqual;
    volatile char[] charsDiffFirst;
    volatile char[] charsDiffMid;
    volatile char[] charsDiffLast;

    @Setup
    public void setup() {
        Random r = new Random(42);

        bytesA = new byte[size];
        r.nextBytes(bytesA);

        // Distinct arrays with equal content: the a == b pointer-equality
        // fast path of the intrinsic must not trivially win.
        bytesEqual = bytesA.clone();
        bytesDiffFirst = bytesA.clone();
        bytesDiffFirst[0] ^= 1;
        bytesDiffMid = bytesA.clone();
        bytesDiffMid[size / 2] ^= 1;
        bytesDiffLast = bytesA.clone();
        bytesDiffLast[size - 1] ^= 1;

        charsA = new char[size];
        for (int i = 0; i < size; i++) {
            charsA[i] = (char) ('a' + r.nextInt(26));
        }

        charsEqual = charsA.clone();
        charsDiffFirst = charsA.clone();
        charsDiffFirst[0] ^= 1;
        charsDiffMid = charsA.clone();
        charsDiffMid[size / 2] ^= 1;
        charsDiffLast = charsA.clone();
        charsDiffLast[size - 1] ^= 1;
    }

    // ---- byte[]: _equalsB ----

    @Benchmark
    public boolean byteEqual() {
        return Arrays.equals(bytesA, bytesEqual);
    }

    @Benchmark
    public boolean byteDifferFirst() {
        return Arrays.equals(bytesA, bytesDiffFirst);
    }

    @Benchmark
    public boolean byteDifferMid() {
        return Arrays.equals(bytesA, bytesDiffMid);
    }

    @Benchmark
    public boolean byteDifferLast() {
        return Arrays.equals(bytesA, bytesDiffLast);
    }

    // ---- char[]: _equalsC ----

    @Benchmark
    public boolean charEqual() {
        return Arrays.equals(charsA, charsEqual);
    }

    @Benchmark
    public boolean charDifferFirst() {
        return Arrays.equals(charsA, charsDiffFirst);
    }

    @Benchmark
    public boolean charDifferMid() {
        return Arrays.equals(charsA, charsDiffMid);
    }

    @Benchmark
    public boolean charDifferLast() {
        return Arrays.equals(charsA, charsDiffLast);
    }

    /**
     * Arrays allocated, filled and compared inside the benchmark method, so
     * PEA (and C2's escape analysis) see the whole lifetime. Every method
     * uses one literal length, which scalar replacement requires (a
     * {@code @Param} length would force a merge of distinct allocations),
     * and takes the first element from a local read of a state field once,
     * so both arrays share that SSA value and the comparison is not a
     * compile-time constant. {@code escapedByteEqual*} has the same shape
     * but publishes one array through the blackhole before comparing: the
     * unchanged allocate-and-memcmp path, and the control for the local
     * variants.
     */
    // A nested benchmark class is a class of its own to JMH: the enclosing
    // class's mode and time unit do not carry over, so they are restated
    // here to keep every result in the file in ns/op.
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @State(Scope.Thread)
    @Warmup(iterations = 5, time = 1)
    @Measurement(iterations = 5, time = 1)
    @Fork(value = 3)
    public static class LocalArrays {

        int seed;

        @Setup
        public void setup() {
            seed = 0x5E3779B9;
        }

        @Benchmark
        public boolean localByteEqual4() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4};
            byte[] b = new byte[] {s, 2, 3, 4};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localByteDifferLast4() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4};
            byte[] b = new byte[] {s, 2, 3, (byte) (4 ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharEqual4() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'z'};
            char[] b = new char[] {s, 'a', 'b', 'z'};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharDifferLast4() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'z'};
            char[] b = new char[] {s, 'a', 'b', (char) ('z' ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean escapedByteEqual4(Blackhole bh) {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4};
            byte[] b = new byte[] {s, 2, 3, 4};
            bh.consume(a);
            return Arrays.equals(a, b);
        }
        @Benchmark
        public boolean localByteEqual16() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localByteDifferLast16() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, (byte) (16 ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharEqual16() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'z'};
            char[] b = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'z'};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharDifferLast16() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'z'};
            char[] b = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', (char) ('z' ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean escapedByteEqual16(Blackhole bh) {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            bh.consume(a);
            return Arrays.equals(a, b);
        }
        @Benchmark
        public boolean localByteEqual64() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localByteDifferLast64() {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, (byte) (64 ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharEqual64() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'z'};
            char[] b = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'z'};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localCharDifferLast64() {
            char s = (char) seed;
            char[] a = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'z'};
            char[] b = new char[] {s, 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', 'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't', 'u', 'v', 'w', 'x', 'y', 'z', 'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j', (char) ('z' ^ 1)};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean escapedByteEqual64(Blackhole bh) {
            byte s = (byte) seed;
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            byte[] b = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            bh.consume(a);
            return Arrays.equals(a, b);
        }

        // The first cells hold two different runtime bytes, so nothing is
        // provable there; the last cells are distinct constants, which decides
        // the comparison as "not equal" on its own.
        @Benchmark
        public boolean localByteDifferAfterUnknown4() {
            byte s = (byte) seed;
            byte t = (byte) (seed + 1);
            byte[] a = new byte[] {s, 2, 3, 4};
            byte[] b = new byte[] {t, 2, 3, 5};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localByteDifferAfterUnknown16() {
            byte s = (byte) seed;
            byte t = (byte) (seed + 1);
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
            byte[] b = new byte[] {t, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 17};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean localByteDifferAfterUnknown64() {
            byte s = (byte) seed;
            byte t = (byte) (seed + 1);
            byte[] a = new byte[] {s, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 64};
            byte[] b = new byte[] {t, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60, 61, 62, 63, 65};
            return Arrays.equals(a, b);
        }

        @Benchmark
        public boolean escapedByteDifferAfterUnknown4(Blackhole bh) {
            byte s = (byte) seed;
            byte t = (byte) (seed + 1);
            byte[] a = new byte[] {s, 2, 3, 4};
            byte[] b = new byte[] {t, 2, 3, 5};
            bh.consume(a);
            return Arrays.equals(a, b);
        }
    }

    /**
     * {@code String.equals} over two Strings built from 20-char Latin-1
     * {@code char[]} literals inside the benchmark method. The value arrays
     * exceed the former 16-cell scalar limit of the PEA string folds, and the
     * comparison goes through the inlined compressing constructor and the
     * {@code _equalsL} intrinsic rather than {@code Arrays.equals}. The
     * {@code escaped*} twin publishes one String first and keeps the
     * allocate-and-compare path as the control.
     */
    @BenchmarkMode(Mode.AverageTime)
    @OutputTimeUnit(TimeUnit.NANOSECONDS)
    @State(Scope.Thread)
    @Warmup(iterations = 5, time = 1)
    @Measurement(iterations = 5, time = 1)
    @Fork(value = 3)
    public static class LocalStrings {

        @Benchmark
        public boolean localStringEqual20() {
            String a = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            String b = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            return a.equals(b);
        }

        @Benchmark
        public boolean localStringDifferLast20() {
            String a = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            String b = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 'u'});
            return a.equals(b);
        }

        @Benchmark
        public boolean escapedStringEqual20(Blackhole bh) {
            String a = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            String b = new String(new char[] {
                'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'i', 'j',
                'k', 'l', 'm', 'n', 'o', 'p', 'q', 'r', 's', 't'});
            bh.consume(a);
            return a.equals(b);
        }
    }
}
