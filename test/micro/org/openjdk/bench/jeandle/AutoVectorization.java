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

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5)
@Measurement(iterations = 5)
@Fork(3)
@State(Scope.Thread)
public class AutoVectorization {
    // Probe the 1000-iteration batch boundary with -p length=999,1000,1001
    // or -p length=1998,2000,2002 for loops that process pairs.
    @Param({"17", "16384"})
    public int length;

    private int[] data;
    private byte[] byteData;
    private float[] floatData;
    private long[] longData;
    private Object[] refs;

    @Setup
    public void setup() {
        data = new int[length];
        byteData = new byte[length];
        floatData = new float[length];
        longData = new long[length];
        refs = new Object[length];
        for (int i = 0; i < length; i++) {
            data[i] = i * 31 + 7;
            byteData[i] = (byte) i;
            floatData[i] = i * 0.75f;
            longData[i] = (long) i << 34;
            refs[i] = i % 3 == 0 ? this : null;
        }
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] update() {
        int[] a = data;
        for (int i = 0; i < a.length; i++) {
            a[i] += 3;
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int sum() {
        int result = 0;
        for (int x : data) {
            result += x;
        }
        return result;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] updatePairs() {
        int[] a = data;
        for (int i = 0; i < (a.length & ~1); i += 2) {
            a[i] += 1;
            a[i + 1] += 2;
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int sumPairs() {
        int[] a = data;
        int result = 0;
        for (int i = 0; i < (a.length & ~1); i += 2) {
            result += a[i] + a[i + 1];
        }
        return result;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public byte[] bytes() {
        byte[] a = byteData;
        for (int i = 0; i < a.length; i++) {
            a[i] ^= 37;
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public float[] floats() {
        float[] a = floatData;
        for (int i = 0; i < a.length; i++) {
            a[i] = a[i] * 0.875f + 3.25f;
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public long longs() {
        long result = 0;
        for (long x : longData) {
            result += x;
        }
        return result;
    }

    @State(Scope.Thread)
    public static class ArrayPair {
        @Param({"false", "true"})
        public boolean alias;

        private int[] destination;
        private int[] source;

        @Setup
        public void setup(AutoVectorization state) {
            // JMH can inject a different instance from the benchmark receiver.
            destination = state.data;
            if (alias) {
                source = destination;
            } else {
                source = new int[state.length];
                for (int i = 0; i < source.length; i++) {
                    source[i] = i + 1;
                }
            }
        }
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] twoArrays(ArrayPair pair) {
        int[] a = pair.destination;
        int[] b = pair.source;
        int n = Math.min(a.length, b.length);
        for (int i = 0; i < n; i++) {
            a[i] += b[i];
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] pack() {
        int[] a = data;
        if (a.length >= 4) {
            a[0] += 1;
            a[1] += 2;
            a[2] += 3;
            a[3] += 4;
        }
        return a;
    }

    // Keep the loop and straight-line updates in the same compilation.
    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] updatePairsAndPack() {
        int[] a = data;
        for (int i = 0; i < (a.length & ~1); i += 2) {
            a[i] += 1;
            a[i + 1] += 2;
        }
        if (a.length >= 4) {
            a[0] += 1;
            a[1] += 2;
            a[2] += 3;
            a[3] += 4;
        }
        return a;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int countNull() {
        int result = 0;
        for (Object x : refs) {
            result += x == null ? 1 : 0;
        }
        return result;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int[] prefixSum() {
        int[] a = data;
        for (int i = 1; i < a.length; i++) {
            a[i] += a[i - 1];
        }
        return a;
    }
}
