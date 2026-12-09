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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */
package org.openjdk.bench.jeandle;

import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Small inputs that separate receiver refinement from allocation elimination. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class PEAInlineScheduling {
    private static final int MASK = 255;

    private int[] inputs;
    private int[] salts;
    private Add[] additions;
    private int cursor;

    interface Operation {
        int apply(int value);
    }

    static final class Add implements Operation {
        int salt;

        Add(int salt) {
            this.salt = salt;
        }

        public int apply(int value) {
            return (value + salt) * 31 ^ (value >>> 3);
        }
    }

    static final class Mix implements Operation {
        int salt;

        Mix(int salt) {
            this.salt = salt;
        }

        public int apply(int value) {
            return (value ^ salt) * 17 + (salt >>> 2);
        }
    }

    static final class Box {
        int value;
        int salt;
    }

    static final class Holder {
        Operation operation;
    }

    @Setup
    public void setup() {
        if (Boolean.getBoolean("compilerBlackholesEnabled")) {
            throw new IllegalStateException("Run the JMH control JVM with "
                    + "-Djmh.blackhole.autoDetect=false before -jar");
        }
        inputs = new int[MASK + 1];
        salts = new int[MASK + 1];
        additions = new Add[MASK + 1];
        int random = 0x6d2b79f5;
        for (int i = 0; i <= MASK; i++) {
            random ^= random << 13;
            random ^= random >>> 17;
            random ^= random << 5;
            inputs[i] = random;
            salts[i] = random * 0x9e3779b9 + i;
        }
        int[] boundaryInputs = {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE,
                Integer.MIN_VALUE, Integer.MAX_VALUE};
        int[] boundarySalts = {0, Integer.MAX_VALUE, Integer.MIN_VALUE, -1, 1,
                Integer.MIN_VALUE, Integer.MAX_VALUE};
        System.arraycopy(boundaryInputs, 0, inputs, 0, boundaryInputs.length);
        System.arraycopy(boundarySalts, 0, salts, 0, boundarySalts.length);
        for (int i = 0; i <= MASK; i++) {
            additions[i] = new Add(salts[i]);
        }

        // Train two receiver types at the field-reading call site.
        Holder[] training = {new Holder(), new Holder()};
        training[0].operation = additions[0];
        training[1].operation = new Mix(salts[1]);
        for (int i = 0; i < 4096; i++) {
            int kind = i & 1;
            int value = inputs[i & MASK];
            int expected = kind == 0 ? oracle(value, salts[0])
                    : (int) ((long) (value ^ salts[1]) * 17L + (salts[1] >>> 2));
            int actual = readHolder(training[kind], value);
            if (actual != expected) {
                throw new AssertionError("profile training: " + actual + " != " + expected);
            }
        }
        cursor = 0;
    }

    private static Operation identity(Operation receiver) {
        return receiver;
    }

    private static int readHolder(Holder holder, int value) {
        return holder.operation.apply(value);
    }

    @Benchmark
    public int noAllocationIdentityReceiver() {
        int index = cursor++ & MASK;
        return identity(additions[index]).apply(inputs[index]);
    }

    @Benchmark
    public int allocationWithoutDispatch() {
        int index = cursor++ & MASK;
        Box box = new Box();
        box.value = inputs[index];
        box.salt = salts[index];
        return (box.value + box.salt) * 31 ^ (box.value >>> 3);
    }

    @Benchmark
    public int storedProfiledReceiver() {
        int index = cursor++ & MASK;
        Holder holder = new Holder();
        holder.operation = new Add(salts[index]);
        return readHolder(holder, inputs[index]);
    }

    private static int oracle(int value, int salt) {
        return (int) (((long) value + salt) * 31L) ^ (value >>> 3);
    }

    private long verify(String name, IntSupplier action, int initialCursor, int iterations) {
        cursor = initialCursor;
        long digest = 0x243f6a8885a308d3L;
        for (int i = 0; i < iterations; i++) {
            int index = (initialCursor + i) & MASK;
            int expected = oracle(inputs[index], salts[index]);
            int actual = action.getAsInt();
            if (actual != expected) {
                throw new AssertionError(name + " iteration " + i + ": " + actual + " != " + expected);
            }
            digest = (digest ^ Integer.toUnsignedLong(actual)) * 0x100000001b3L;
        }
        System.out.println("ORACLE " + name + " initialCursor=" + initialCursor
                + " iterations=" + iterations + " digest=" + Long.toUnsignedString(digest, 16));
        return digest;
    }

    /** Run without JMH to compare interpreter and compiled behavior. */
    public static void main(String[] args) {
        int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 20_000;
        String selected = args.length > 1 ? args[1] : "all";
        if (iterations <= MASK) {
            throw new IllegalArgumentException("iterations must be at least " + (MASK + 1));
        }
        if (!selected.equals("all") && !selected.equals("noAllocationIdentityReceiver")
                && !selected.equals("allocationWithoutDispatch") && !selected.equals("storedProfiledReceiver")) {
            throw new IllegalArgumentException("unknown benchmark " + selected);
        }
        PEAInlineScheduling benchmark = new PEAInlineScheduling();
        benchmark.setup();
        long digest = 0;
        for (int initialCursor : new int[] {0, Integer.MAX_VALUE - 127}) {
            if (selected.equals("all") || selected.equals("noAllocationIdentityReceiver")) {
                digest = Long.rotateLeft(digest, 1) ^ benchmark.verify("noAllocationIdentityReceiver",
                        benchmark::noAllocationIdentityReceiver, initialCursor, iterations);
            }
            if (selected.equals("all") || selected.equals("allocationWithoutDispatch")) {
                digest = Long.rotateLeft(digest, 1) ^ benchmark.verify("allocationWithoutDispatch",
                        benchmark::allocationWithoutDispatch, initialCursor, iterations);
            }
            if (selected.equals("all") || selected.equals("storedProfiledReceiver")) {
                digest = Long.rotateLeft(digest, 1) ^ benchmark.verify("storedProfiledReceiver",
                        benchmark::storedProfiledReceiver, initialCursor, iterations);
            }
        }
        System.out.println("PEA-INLINE-SCHEDULING-ORACLE " + Long.toUnsignedString(digest, 16));
    }
}
