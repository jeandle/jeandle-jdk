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
        Object[] incompatible;
        Object rejectedValue;

        @Setup(Level.Trial)
        public void setup() {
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
            incompatible = new String[4096];
            rejectedValue = base;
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

    @Benchmark
    public Object[] compatible(Input input) {
        storeKernel(input.array, input.value, input.count);
        return input.array;
    }

    @Benchmark
    public boolean rejected(Input input) {
        // The same compiled method receives both zero-trip and failing uses.
        return rejectedKernel(input.incompatible, input.rejectedValue, input.count);
    }
}
