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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.math.BigInteger;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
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
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class BigIntegerIntrinsicEdges {
    @State(Scope.Thread)
    public static class ShiftState {
        @Param({"16", "32", "64", "128", "1024"})
        public int bits;

        private BigInteger[] values;
        private int cursor;

        @Setup
        public void setup() {
            Random random = new Random(0x5eed);
            values = new BigInteger[16];
            for (int i = 0; i < values.length; i++) {
                values[i] = new BigInteger(bits, random).setBit(bits - 1);
            }
        }
    }

    @Benchmark
    public int shiftLeftInt(ShiftState state) {
        return state.values[state.cursor++ & 15].shiftLeft(17).intValue();
    }

    @Benchmark
    public int shiftRightInt(ShiftState state) {
        return state.values[state.cursor++ & 15].shiftRight(17).intValue();
    }

    @State(Scope.Thread)
    public static class MulAddState {
        // The checked wrapper supplies the private worker's intrinsic call site.
        // Running this benchmark requires --add-opens=java.base/java.math=ALL-UNNAMED.
        private static final MethodHandle MUL_ADD;
        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(BigInteger.class, MethodHandles.lookup());
                MUL_ADD = lookup.findStatic(BigInteger.class, "mulAdd",
                        MethodType.methodType(int.class, int[].class, int[].class, int.class, int.class, int.class));
            } catch (ReflectiveOperationException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        @Param({"0", "1", "2", "32", "128", "514"})
        public int len;
        private int[] in;
        private int[] out;
        private int k;

        @Setup
        public void setup() {
            Random random = new Random(0x5eed);
            in = random.ints(len).toArray();
            out = random.ints(len + 2).toArray();
            k = random.nextInt();
        }
    }

    @Benchmark
    public int mulAdd(MulAddState state) throws Throwable {
        return (int) MulAddState.MUL_ADD.invokeExact(state.out, state.in, 0, state.len, state.k);
    }
}
