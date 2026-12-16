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
package org.openjdk.bench.jeandle;

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
public class JeandleBatchLimits {
    @Param({"8", "999", "1000", "1001", "8192"})
    public int size;

    private int[] a;
    private int[] b;
    private int n;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        n = size;
        a = new int[n];
        b = new int[n];
        int expected = 0;
        int product = 0;
        int middle = 0;
        int strided = 0;
        for (int i = 0; i < n; ++i) {
            a[i] = i * 37 + 11;
            b[i] = i ^ 71;
            expected += a[i];
            product += a[i] * b[i];
            if (i % 3 == 0) strided += a[i];
        }
        for (int i = 0; i < n; ++i) middle += a[(int) (((long) n + i) / 2)];
        JeandleBenchmarkSupport.check(sum() == expected && longIv() == expected, "sum");
        JeandleBenchmarkSupport.check(pair() == product, "product");
        JeandleBenchmarkSupport.check(mid() == middle && guardedMid(a, n) == middle, "midpoint");
        JeandleBenchmarkSupport.check(stride() == strided, "stride");
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int sum() {
        int sum = 0;
        for (int i = 0; i < n; ++i) sum += a[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int longIv() {
        int sum = 0;
        for (long i = 0; i < n; ++i) sum += a[(int) i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int pair() {
        int sum = 0;
        for (int i = 0; i < n; ++i) sum += a[i] * b[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int stride() {
        int sum = 0;
        for (int i = 0; i < n; i += 3) sum += a[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int mid() {
        int sum = 0;
        for (int i = 0; i < n; ++i) sum += a[(i + n) >>> 1];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int guardedMid(int[] values, int end) {
        if (end > values.length) return 0;
        int sum = 0;
        for (int i = 0; i < end; ++i) sum += values[(i + end) >>> 1];
        return sum;
    }

    @Benchmark
    public int guarded() {
        return guardedMid(a, n);
    }
}
