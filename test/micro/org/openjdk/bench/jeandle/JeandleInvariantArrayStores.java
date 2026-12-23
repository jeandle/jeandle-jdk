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
public class JeandleInvariantArrayStores {
    interface Marker { }
    static class Value implements Marker { }
    static class SubValue extends Value { }
    private static volatile Object trainingSink;

    @State(Scope.Thread)
    public static class Input {
        @Param({"0", "1", "8", "4096"})
        public int count;

        @Param({"object", "value", "marker", "string"})
        public String kind;

        Object[] array;
        Object value;

        @Setup(Level.Trial)
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            Value base = new Value();
            Value sub = new SubValue();
            Object[][] arrays = {new Object[4096], new Value[4096],
                                 new Marker[4096], new String[4096]};
            for (int r = 0; r < 20_000; r++) {
                for (int k = 0; k < arrays.length; k++) {
                    Object element = k == 3 ? "train" : ((r & 1) == 0 ? base : sub);
                    storeKernel(arrays[k], element, 64);
                    trainingSink = arrays[k][63];
                }
            }
            int index = switch (kind) {
                case "object" -> 0;
                case "value" -> 1;
                case "marker" -> 2;
                case "string" -> 3;
                default -> throw new IllegalArgumentException(kind);
            };
            array = arrays[index];
            value = index == 3 ? "measure" : sub;
        }
    }

    @State(Scope.Thread)
    public static class ExactInput {
        String[] array = new String[128];
        String[] values = new String[128];
        int sequence;

        @Setup(Level.Trial)
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            for (int i = 0; i < values.length; i++) values[i] = "s" + i;
            JeandleBenchmarkSupport.check(exactKernel(array, 5, values[5]) == values[5]
                    && array[5] == values[5], "exact store");
        }
    }

    @State(Scope.Thread)
    public static class SiblingInput {
        @Param({"8", "4096"})
        public int count;

        int calls = 4;
        Object[] array;
        Integer[] source;
        int[] numbers;
        Object value = 42;

        @Setup(Level.Trial)
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            array = new Number[count];
            source = new Integer[count];
            numbers = new int[count];
            for (int i = 0; i < count; i++) source[i] = numbers[i] = i;
            JeandleBenchmarkSupport.check(siblingKernel(array, value, count, calls) == calls
                    && array[count - 1] == value, "invariant store");
            JeandleBenchmarkSupport.check(copySiblingKernel(array, source, count, calls) == calls
                    && array[count - 1] == source[count - 1], "covariant copy");
            JeandleBenchmarkSupport.check(rangeSiblingKernel(numbers, count, calls)
                    == count * (count - 1) / 2 + calls, "checked sum");
        }
    }

    @State(Scope.Thread)
    public static class RejectedInput {
        final Object[] array = new String[1];
        final Object value = new Value();
        int sequence;

        @Setup(Level.Trial)
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            for (int i = 0; i < 20_000; i++) {
                int count = i & 1;
                JeandleBenchmarkSupport.check(rejectedKernel(array, value, count) == (count != 0),
                        "incompatible store");
            }
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static void storeKernel(Object[] array, Object value, int count) {
        for (int i = 0; i < count; i++) array[i] = value;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static boolean rejectedKernel(Object[] array, Object value, int count) {
        try {
            for (int i = 0; i < count; i++) array[i] = value;
            return false;
        } catch (ArrayStoreException expected) {
            return true;
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static String exactKernel(String[] array, int i, String value) {
        array[i] = value;
        return array[i];
    }

    // The second loop contains a real call site that must not be duplicated.
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int increment(int value) {
        return value + 1;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int siblingKernel(Object[] array, Object value, int count, int calls) {
        for (int i = 0; i < count; i++) array[i] = value;
        int result = 0;
        for (int i = 0; i < calls; i++) result = increment(result);
        return result;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int copySiblingKernel(Object[] array, Integer[] source, int count, int calls) {
        for (int i = 0; i < count; i++) array[i] = source[i];
        int result = 0;
        for (int i = 0; i < calls; i++) result = increment(result);
        return result;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int rangeSiblingKernel(int[] numbers, int count, int calls) {
        int result = 0;
        for (int i = 0; i < count; i++) result += numbers[i];
        for (int i = 0; i < calls; i++) result = increment(result);
        return result;
    }

    @Benchmark
    public String exact(ExactInput input) {
        int i = input.sequence++;
        return exactKernel(input.array, i & 127, input.values[(i >>> 3) & 127]);
    }

    @Benchmark
    public int sibling(SiblingInput input) {
        return siblingKernel(input.array, input.value, input.count, input.calls);
    }

    @Benchmark
    public int copySibling(SiblingInput input) {
        return copySiblingKernel(input.array, input.source, input.count, input.calls);
    }

    @Benchmark
    public int rangeSibling(SiblingInput input) {
        return rangeSiblingKernel(input.numbers, input.count, input.calls);
    }

    @Benchmark
    public Object[] compatible(Input input) {
        storeKernel(input.array, input.value, input.count);
        return input.array;
    }

    @Benchmark
    public boolean rejected(RejectedInput input) {
        return rejectedKernel(input.array, input.value, input.sequence++ & 1);
    }
}
