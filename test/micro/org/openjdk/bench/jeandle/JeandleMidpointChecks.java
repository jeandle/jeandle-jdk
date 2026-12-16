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
public class JeandleMidpointChecks {
    @Param({"1", "8", "64", "4096"})
    public int size;

    @Param({"true", "false"})
    public boolean valid;

    private int[] values;
    private int low;
    private int high;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        values = new int[size];
        for (int i = 0; i < size; ++i) values[i] = i * 37 + 11;
        low = size / 3;
        high = valid ? size - 1 : size;
        int expected = values[low + (high - low) / 2];
        JeandleBenchmarkSupport.check(checkedKernel(values, low, high) == expected, "checked midpoint");
        JeandleBenchmarkSupport.check(averageKernel(values, low, high) == (valid ? expected : 0), "average");
        JeandleBenchmarkSupport.check(differenceKernel(values, low, high) == (valid ? expected : 0), "difference");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int averageKernel(int[] array, int low, int high) {
        if (low < 0 || high < low || high >= array.length) return 0;
        return array[(low + high) >>> 1];
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int differenceKernel(int[] array, int low, int high) {
        if (low < 0 || high < low || high >= array.length) return 0;
        return array[low + ((high - low) >>> 1)];
    }

    // The midpoint itself is valid even when high is the exclusive end.
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int checkedKernel(int[] array, int low, int high) {
        return array[(low + high) >>> 1];
    }

    @Benchmark
    public int checkedMidpoint() {
        return checkedKernel(values, low, high);
    }

    @Benchmark
    public int average() {
        return averageKernel(values, low, high);
    }

    @Benchmark
    public int difference() {
        return differenceKernel(values, low, high);
    }
}
