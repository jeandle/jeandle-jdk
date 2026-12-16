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
public class JeandleGuardedLoops {
    interface A {}
    interface B {}
    interface C {}
    interface D {}
    interface E {}
    interface F {}
    interface G {}
    interface H {}
    interface I {}
    static class Both implements C, D, E, F, G, H, I, B, A {}

    @Param({"4", "18", "64", "999", "1000", "1001", "4096"})
    public int size;

    private int[] values;
    private Object array;
    private Object receiver;
    private int step;
    private int offset;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        values = new int[size];
        array = values;
        receiver = new Both();
        step = 3;
        offset = 1;
        long sum = 0;
        long everyThird = 0;
        long tail = 0;
        int expected = 1;
        for (int i = 0; i < size; ++i) {
            int value = i * 701 + 74;
            values[i] = value;
            sum += value;
            if (i % 3 == 0) everyThird += value;
            if (i >= offset + 2) tail += value;
            expected = 31 * expected + value;
        }
        JeandleBenchmarkSupport.check(castArray() == sum && descending() == sum, "array sum");
        JeandleBenchmarkSupport.check(dynamicStride() == everyThird, "stride");
        JeandleBenchmarkSupport.check(endException() == tail - offset - 2, "tail");
        JeandleBenchmarkSupport.check(intHash() == expected, "hash");
        JeandleBenchmarkSupport.check(twoInterfaces() == 3, "interfaces");
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public long castArray() {
        Object a = array;
        long sum = 0;
        for (int i = 0, n = size; i < n; ++i) sum += ((int[]) a)[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public long descending() {
        long sum = 0;
        int[] a = values;
        for (int i = size - 1; i >= 0; --i) sum += a[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public long dynamicStride() {
        long sum = 0;
        int[] a = values;
        for (int i = 0, n = size, p = step; i < n; i += p) sum += a[i];
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public long endException() {
        long sum = 0;
        int[] a = values;
        for (int i = 0, n = size, k = offset; i < n; ++i) {
            try {
                sum += a[i + k + 2];
            } catch (ArrayIndexOutOfBoundsException e) {
                --sum;
            }
        }
        return sum;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int twoInterfaces() {
        Object o = receiver;
        return (o instanceof A ? 1 : 0) | (o instanceof B ? 2 : 0);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int intHash() {
        return java.util.Arrays.hashCode(values);
    }
}
