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
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class JeandleNonNullFacts {
    @Param({"64", "1024"})
    public int size;

    private int[] values;
    private Object[] nullable;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        values = new int[size];
        nullable = new Object[size];
        Object present = new Object();
        for (int i = 0; i < size; i++) {
            values[i] = i * 17 + 1;
            nullable[i] = (i & 3) == 0 ? null : present;
        }
    }

    @Benchmark
    public int currentThread() {
        return threadSource(values);
    }

    @Benchmark
    public int classConstant() {
        return constantSource(values);
    }

    @Benchmark
    public int checkedArray() {
        return checkedSource(values);
    }

    @Benchmark
    public int nullableValues() {
        return nullableSource(nullable);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int threadSource(int[] input) {
        int sum = 0;
        for (int value : input) {
            sum += Thread.currentThread() == null ? -value : value;
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int constantSource(int[] input) {
        int sum = 0;
        for (int value : input) {
            sum += JeandleNonNullFacts.class == null ? -value : value;
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int checkedSource(int[] input) {
        int sum = 0;
        for (int value : input) {
            sum += value;
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int nullableSource(Object[] input) {
        int sum = 0;
        for (Object value : input) {
            sum += value == null ? 0 : 1;
        }
        return sum;
    }
}
