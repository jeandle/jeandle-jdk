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
 */

package org.openjdk.bench.jeandle;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

import jdk.internal.misc.Unsafe;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 2)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
public class JeandleUnsafeCopyMemory {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;

    @State(Scope.Thread)
    public static class CopyState {
        @Param({"0", "64", "8192", "65536"})
        public int size;

        @Param({"0", "3"})
        public int offset;

        byte[] source;
        byte[] destination;
        Object sourceObject;
        Object destinationObject;
        long sourceAllocation;
        long destinationAllocation;
        long sourceAddress;
        long destinationAddress;
        boolean copyToHeap;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            int capacity = size + 8192;
            source = new byte[capacity];
            destination = new byte[capacity];
            sourceObject = source;
            destinationObject = destination;
            sourceAllocation = U.allocateMemory(capacity);
            try {
                destinationAllocation = U.allocateMemory(capacity);
                sourceAddress = (sourceAllocation + 4095) & -4096L;
                destinationAddress = (destinationAllocation + 4095) & -4096L;
                for (int i = 0; i < capacity; i++) source[i] = (byte) (i * 37 + 11);
                Arrays.fill(destination, (byte) 0x5a);
                U.setMemory(sourceAllocation, capacity, (byte) 0x5a);
                U.setMemory(destinationAllocation, capacity, (byte) 0x5a);
                for (int i = 0; i < size; i++) U.putByte(sourceAddress + offset + i, source[offset + i]);
            } catch (Throwable failure) {
                if (destinationAllocation != 0) U.freeMemory(destinationAllocation);
                U.freeMemory(sourceAllocation);
                throw failure;
            }
        }

        @Setup(Level.Iteration)
        public void resetDestination(BenchmarkParams benchmark) {
            // Require each iteration to copy data before its payload check can pass.
            copyToHeap = switch (benchmark.getBenchmark().substring(benchmark.getBenchmark().lastIndexOf('.') + 1)) {
                case "heap", "object", "nativeToHeap" -> true;
                case "nativeCopy", "heapToNative" -> false;
                default -> throw new AssertionError("unexpected copy benchmark");
            };
            Arrays.fill(destination, (byte) 0x5a);
            U.setMemory(destinationAllocation, size + 8192L, (byte) 0x5a);
        }

        @TearDown(Level.Iteration)
        public void verifyIteration() {
            verifyDestination(copyToHeap, !copyToHeap);
        }

        private void verifyDestination(boolean heapCopied, boolean nativeCopied) {
            for (int i = 0; i < size + 8; i++) {
                boolean payload = i >= offset && i < offset + size;
                byte heapExpected = heapCopied && payload ? source[i] : (byte) 0x5a;
                byte nativeExpected = nativeCopied && payload ? source[i] : (byte) 0x5a;
                if (destination[i] != heapExpected || U.getByte(destinationAddress + i) != nativeExpected) {
                    throw new AssertionError("copy payload/guard at " + i);
                }
                if (source[i] != (byte) (i * 37 + 11)
                        || U.getByte(sourceAddress + i) != (payload ? source[i] : (byte) 0x5a)) {
                    throw new AssertionError("source payload/guard at " + i);
                }
            }
        }

        @TearDown
        public void teardown() {
            try {
                verifyIteration();
            } finally {
                U.freeMemory(destinationAllocation);
                U.freeMemory(sourceAllocation);
            }
        }
    }

    @State(Scope.Thread)
    public static class FreshState {
        int value;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
        }

        @TearDown
        public void verify() {
            JeandleUnsafeCopyMemory benchmark = new JeandleUnsafeCopyMemory();
            for (int input : new int[]{0, 1, 127, 128, 255, 1000}) {
                int expected = (byte) input + (byte) (input + 1);
                value = input;
                if (benchmark.fresh(this) != expected) throw new AssertionError("fresh copy");
                value = input;
                if (benchmark.locked(this) != expected) throw new AssertionError("locked copy");
            }
        }
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int heap(CopyState state) {
        U.copyMemory(state.source, BASE + state.offset, state.destination, BASE + state.offset, state.size);
        return state.destination[state.offset];
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public byte object(CopyState state) {
        U.copyMemory(state.sourceObject, BASE + state.offset, state.destinationObject,
                BASE + state.offset, state.size);
        return state.destination[state.offset];
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public byte nativeCopy(CopyState state) {
        U.copyMemory(null, state.sourceAddress + state.offset, null,
                state.destinationAddress + state.offset, state.size);
        return U.getByte(state.destinationAddress + state.offset);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public byte heapToNative(CopyState state) {
        U.copyMemory(state.source, BASE + state.offset, null,
                state.destinationAddress + state.offset, state.size);
        return U.getByte(state.destinationAddress + state.offset);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int nativeToHeap(CopyState state) {
        U.copyMemory(null, state.sourceAddress + state.offset,
                state.destination, BASE + state.offset, state.size);
        return state.destination[state.offset];
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int fresh(FreshState state) {
        byte[] src = new byte[32];
        byte[] dst = new byte[32];
        int value = state.value++;
        src[0] = (byte) value;
        src[17] = (byte) (value + 1);
        U.copyMemory(src, BASE, dst, BASE, 32);
        return dst[0] + dst[17];
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int locked(FreshState state) {
        byte[] src = new byte[32];
        byte[] dst = new byte[32];
        int value = state.value++;
        synchronized (src) {
            src[0] = (byte) value;
            src[17] = (byte) (value + 1);
            U.copyMemory(src, BASE, dst, BASE, 32);
        }
        return dst[0] + dst[17];
    }
}
