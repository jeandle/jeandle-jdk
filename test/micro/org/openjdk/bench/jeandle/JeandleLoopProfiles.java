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

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleLoopProfiles {
    @State(Scope.Thread)
    public static class Reduction {
        @Param({"4096", "65536"})
        public int firstTrip;

        int[] values;
        int limit;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            // Only the first traversal differs. The array capacity and all
            // subsequent traversals are identical across the two trials.
            values = new int[65536];
            limit = 4096;
            Random random = new Random(7531);
            int expectedSum = 0;
            int expectedMidpoint = 0;
            int expectedEven = 0;
            for (int i = 0; i < values.length; i++) {
                values[i] = random.nextInt();
            }
            for (int i = 0; i < firstTrip; i++) {
                expectedSum += values[i];
                expectedMidpoint += values[(i + firstTrip) / 2];
                if ((i & 1) == 0) expectedEven += values[i];
            }
            JeandleBenchmarkSupport.check(reduceKernel(values, firstTrip) == expectedSum, "initial sum");
            JeandleBenchmarkSupport.check(midpointKernel(values, firstTrip) == expectedMidpoint, "initial midpoint");
            JeandleBenchmarkSupport.check(latchKernel(values, firstTrip) == expectedEven, "initial even sum");
        }

        @TearDown
        public void checkResults() {
            int sum = 0;
            int midpoint = 0;
            int even = 0;
            for (int i = 0; i < limit; i++) {
                sum += values[i];
                midpoint += values[(i + limit) / 2];
                if ((i & 1) == 0) even += values[i];
            }
            JeandleBenchmarkSupport.check(reduceKernel(values, limit) == sum, "measured sum");
            JeandleBenchmarkSupport.check(midpointKernel(values, limit) == midpoint, "measured midpoint");
            JeandleBenchmarkSupport.check(latchKernel(values, limit) == even, "measured even sum");
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int reduceKernel(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            sum += a[i];
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int midpointKernel(int[] a, int end) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            sum += a[(i + end) >>> 1];
        }
        return sum;
    }

    @Benchmark
    public int reduce(Reduction input) {
        return reduceKernel(input.values, input.limit);
    }

    @Benchmark
    public int midpoint(Reduction input) {
        return midpointKernel(input.values, input.limit);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int latchKernel(int[] a, int end) {
        int sum = 0;
        int i = 0;
        do {
            if ((i & 1) == 0) sum += a[i];
        } while (++i < end);
        return sum;
    }

    @Benchmark
    public int latch(Reduction input) {
        return latchKernel(input.values, input.limit);
    }

    @State(Scope.Thread)
    public static class TypedReferences {
        @Param({"16", "4096"})
        public int size;
        Integer[] source;
        Object[] field;
        Number[] numbers;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            source = new Integer[size];
            Arrays.setAll(source, i -> i);
            field = new Object[size];
            numbers = new Number[size];
            fieldKernel(this, source, size);
            covariantKernel(numbers, source, size);
        }

        @TearDown(Level.Iteration)
        public void verify() {
            JeandleBenchmarkSupport.check(Arrays.equals(source, field), "field copy");
            JeandleBenchmarkSupport.check(Arrays.equals(source, numbers), "covariant copy");
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static void fieldKernel(TypedReferences holder, Object[] src, int n) {
        Object[] dst = holder.field;
        for (int i = 0; i < n; i++) dst[i] = src[i];
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static void covariantKernel(Number[] dst, Integer[] src, int n) {
        for (int i = 0; i < n; i++) dst[i] = src[i];
    }

    @Benchmark
    public Object[] field(TypedReferences input) {
        fieldKernel(input, input.source, input.size);
        return input.field;
    }

    @Benchmark
    public Number[] covariant(TypedReferences input) {
        covariantKernel(input.numbers, input.source, input.size);
        return input.numbers;
    }

    @State(Scope.Thread)
    public static class References {
        @Param({"objects", "strings", "mixed"})
        public String destination;

        Object[] source;
        Object[][] targets;
        int sequence;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            source = new Object[4096];
            Arrays.setAll(source, i -> i % 5 == 0 ? null : Integer.toString(i));
            Object[] objects = new Object[source.length];
            Object[] strings = new String[source.length];
            targets = switch (destination) {
                case "objects" -> new Object[][] {objects, objects};
                case "strings" -> new Object[][] {strings, strings};
                case "mixed" -> new Object[][] {objects, strings};
                default -> throw new IllegalArgumentException(destination);
            };
        }

        @TearDown(Level.Iteration)
        public void checkCopies() {
            JeandleBenchmarkSupport.check(Arrays.equals(source, targets[0]), "reference copy");
            // A short first warmup iteration may only have used target zero.
            if (sequence != 1 && targets[0] != targets[1]) {
                JeandleBenchmarkSupport.check(Arrays.equals(source, targets[1]), "alternating copy");
            }
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static Object[] copyKernel(Object[] dst, Object[] src, int length) {
        for (int i = 0; i < length; i++) {
            dst[i] = src[i];
        }
        return dst;
    }

    @Benchmark
    public Object[] copy(References input) {
        Object[] dst = input.targets[input.sequence++ & 1];
        return copyKernel(dst, input.source, input.source.length);
    }
}
