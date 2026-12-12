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
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleConstrainedMainChecks {
    private static volatile int trainingSink;

    @State(Scope.Thread)
    public static class Input {
        @Param({"2", "64"})
        public int trainingCount;

        @Param({"0", "1", "2", "8", "64", "4096"})
        public int count;

        @Param({"valid", "short"})
        public String shape;

        int[] source;
        int[] readSource;
        int[] destination;

        @Setup(Level.Trial)
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            int[] a = new int[4096];
            int[] b = new int[4096];
            for (int i = 0; i < a.length; i++) a[i] = i + 17;
            for (int r = 0; r < 20_000; r++) {
                trainingSink = readKernel(a, trainingCount);
                copyKernel(a, b, trainingCount);
                trainingSink = b[trainingCount - 1];
            }
            source = a;
            destination = shape.equals("short")
                    ? new int[Math.max(0, count - 1)] : b;
            readSource = shape.equals("short")
                    ? new int[Math.max(0, count - 1)] : source;
            for (int i = 0; i < readSource.length; i++) readSource[i] = i + 17;
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int readKernel(int[] array, int count) {
        int sum = 0;
        for (int i = 0; i < count; i++) sum += array[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static void copyKernel(int[] source, int[] destination, int count) {
        for (int i = 0; i < count; i++) destination[i] = source[i] + 3;
    }

    @Benchmark
    public int read(Input input) {
        try {
            return readKernel(input.readSource, input.count);
        } catch (ArrayIndexOutOfBoundsException expected) {
            return -1;
        }
    }

    @Benchmark
    public int copy(Input input) {
        try {
            copyKernel(input.source, input.destination, input.count);
            return input.count == 0 ? 0 : input.destination[input.count - 1];
        } catch (ArrayIndexOutOfBoundsException expected) {
            return input.destination.length == 0 ? -1
                    : input.destination[input.destination.length - 1];
        }
    }
}
