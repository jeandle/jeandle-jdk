/*
 * Copyright (c) 2026, The Jeandle-JDK Authors. All Rights Reserved.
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
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA
 */
package org.openjdk.bench.jeandle;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * Loops whose induction variable is bounded below the array length by the latch test and the loop
 * entry guard, with an index that is the induction variable or a right shift of it.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleHeaderPhiChecks {
    @Param({"4096", "262144"})
    public int size;
    private int[] values;
    private int[] exact;
    private int from;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        // The limit of every loop with a parameter is below the array length, so each guard holds.
        values = new int[size + 64];
        for (int i = 0; i < values.length; i++) {
            values[i] = (i * 17 + 3) | 1;
        }
        exact = new int[size];
        System.arraycopy(values, 0, exact, 0, size);
        from = 1;
        int shifted = 0;
        int strided = 0;
        int shiftedStrided = 0;
        for (int i = 0; i < size; i++) {
            shifted += values[i >>> 1];
        }
        for (int i = 0; i < size; i += 2) {
            strided += values[i];
            shiftedStrided += values[i >>> 1];
        }
        int shiftedFrom = 0;
        int stridedFrom = 0;
        for (int j = from; j < size; j++) {
            shiftedFrom += values[j >>> 1];
        }
        for (int j = from; j < size; j += 2) {
            stridedFrom += values[j];
        }
        JeandleBenchmarkSupport.check(shiftedKernel(values, size) == shifted, "shifted index");
        JeandleBenchmarkSupport.check(shiftedLengthKernel(exact) == shifted, "shifted index, array length");
        JeandleBenchmarkSupport.check(stridedKernel(values, size) == strided, "stride two");
        JeandleBenchmarkSupport.check(shiftedStridedKernel(values, size) == shiftedStrided, "stride two, shifted index");
        JeandleBenchmarkSupport.check(shiftedFromKernel(values, from, size) == shiftedFrom, "shifted index, variable start");
        JeandleBenchmarkSupport.check(stridedFromKernel(values, from, size) == stridedFrom, "stride two, variable start");
    }

    @Benchmark
    public int shifted() {
        return shiftedKernel(values, size);
    }

    @Benchmark
    public int shiftedLength() {
        return shiftedLengthKernel(exact);
    }

    @Benchmark
    public int strided() {
        return stridedKernel(values, size);
    }

    @Benchmark
    public int shiftedStrided() {
        return shiftedStridedKernel(values, size);
    }

    @Benchmark
    public int shiftedFrom() {
        return shiftedFromKernel(values, from, size);
    }

    @Benchmark
    public int stridedFrom() {
        return stridedFromKernel(values, from, size);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int shiftedKernel(int[] a, int n) {
        if (n > a.length) return -1;
        int s = 0;
        for (int i = 0; i < n; i++) s += a[i >>> 1];
        return s;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int shiftedLengthKernel(int[] a) {
        int s = 0;
        for (int i = 0; i != a.length; i++) s += a[i >>> 1];
        return s;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int stridedKernel(int[] a, int n) {
        if (n >= a.length) return -1;
        int s = 0;
        for (int i = 0; i < n; i += 2) s += a[i];
        return s;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int shiftedStridedKernel(int[] a, int n) {
        if (n >= a.length) return -1;
        int s = 0;
        for (int i = 0; i < n; i += 2) s += a[i >>> 1];
        return s;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int shiftedFromKernel(int[] a, int start, int end) {
        if (end > a.length) return -1;
        int s = 0;
        for (int j = start; j < end; j++) s += a[j >>> 1];
        return s;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int stridedFromKernel(int[] a, int start, int end) {
        if (end > a.length) return -1;
        int s = 0;
        for (int j = start; j < end; j += 2) s += a[j];
        return s;
    }
}
