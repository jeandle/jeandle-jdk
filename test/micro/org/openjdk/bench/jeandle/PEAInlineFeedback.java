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
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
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
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Field forwarding that can expose a concrete receiver to later inlining. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class PEAInlineFeedback {
    private static final int MASK = 255;

    @Param({"1", "3"})
    public int receiverKinds;

    private int[] inputs;
    private int[] salts;
    private int[] kinds;
    private Operation[] operations;
    private Holder[] holders;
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

    static final class Subtract implements Operation {
        int salt;

        Subtract(int salt) {
            this.salt = salt;
        }

        public int apply(int value) {
            return (value - salt) * 7 ^ (value << 2);
        }
    }

    static final class Link implements Operation {
        Operation next;

        Link(Operation next) {
            this.next = next;
        }

        public int apply(int value) {
            return next.apply(value);
        }
    }

    static final class Holder {
        Operation operation;
    }

    static final class Outer {
        Holder holder;
    }

    @Setup
    public void setup() {
        if (Boolean.getBoolean("compilerBlackholesEnabled")) {
            throw new IllegalStateException("Run the JMH control JVM with "
                    + "-Djmh.blackhole.autoDetect=false before -jar");
        }
        if (receiverKinds != 1 && receiverKinds != 3) {
            throw new IllegalArgumentException("receiverKinds must be 1 or 3");
        }
        inputs = new int[MASK + 1];
        salts = new int[MASK + 1];
        kinds = new int[MASK + 1];
        operations = new Operation[MASK + 1];
        holders = new Holder[MASK + 1];
        int random = 0x6d2b79f5;
        for (int i = 0; i <= MASK; i++) {
            random ^= random << 13;
            random ^= random >>> 17;
            random ^= random << 5;
            inputs[i] = random;
            salts[i] = random * 0x9e3779b9 + i;
            kinds[i] = i % receiverKinds;
            operations[i] = makeOperation(kinds[i], salts[i]);
            Holder holder = new Holder();
            holder.operation = operations[i];
            holders[i] = holder;
        }
        inputs[0] = Integer.MIN_VALUE;
        inputs[1] = Integer.MAX_VALUE;
        inputs[2] = 0;
        salts[0] = Integer.MAX_VALUE;
        salts[1] = Integer.MIN_VALUE;
        salts[2] = -1;
        for (int i = 0; i < 3; i++) {
            operations[i] = makeOperation(kinds[i], salts[i]);
            holders[i].operation = operations[i];
        }

        // Share a mixed receiver profile across all field-reading consumers.
        // Static precision after forwarding must still be checked in the IR.
        Holder[] training = new Holder[3];
        for (int i = 0; i < training.length; i++) {
            training[i] = new Holder();
            training[i].operation = makeOperation(i, salts[i]);
        }
        for (int i = 0; i < 4096; i++) {
            int kind = i % training.length;
            int input = inputs[i & MASK];
            int actual = readHolder(training[kind], input);
            int expected = oracle(kind, input, salts[kind]);
            if (actual != expected) {
                throw new AssertionError("mixed profile training: " + actual + " != " + expected);
            }
        }
        cursor = 0;
    }

    private static Operation makeOperation(int kind, int salt) {
        return switch (kind) {
            case 0 -> new Add(salt);
            case 1 -> new Mix(salt);
            case 2 -> new Subtract(salt);
            default -> throw new IllegalArgumentException("unknown receiver kind " + kind);
        };
    }

    private static int readHolder(Holder holder, int input) {
        return holder.operation.apply(input);
    }

    private static int readOuter(Outer outer, int input) {
        return readHolder(outer.holder, input);
    }

    @Benchmark
    public int exactStoredReceiver() {
        int index = cursor++ & MASK;
        Holder holder = new Holder();
        holder.operation = new Add(salts[index]);
        return readHolder(holder, inputs[index]);
    }

    @Benchmark
    public int nestedStoredReceiver() {
        int index = cursor++ & MASK;
        Outer outer = new Outer();
        outer.holder = new Holder();
        outer.holder.operation = new Add(salts[index]);
        return readOuter(outer, inputs[index]);
    }

    @Benchmark
    public int chainedStoredReceiver() {
        int index = cursor++ & MASK;
        Holder holder = new Holder();
        holder.operation = new Link(new Add(salts[index]));
        return readHolder(holder, inputs[index]);
    }

    @Benchmark
    public int mixedStoredReceiver() {
        int index = cursor++ & MASK;
        Holder holder = new Holder();
        holder.operation = makeOperation(kinds[index], salts[index]);
        return readHolder(holder, inputs[index]);
    }

    @Benchmark
    public int unknownStoredReceiver() {
        int index = cursor++ & MASK;
        Holder holder = new Holder();
        holder.operation = operations[index];
        return readHolder(holder, inputs[index]);
    }

    @Benchmark
    public int noAllocationReceiver() {
        int index = cursor++ & MASK;
        return readHolder(holders[index], inputs[index]);
    }

    @Benchmark
    public int directKnownReceiver() {
        int index = cursor++ & MASK;
        return new Add(salts[index]).apply(inputs[index]);
    }

    private static int oracle(int kind, int input, int salt) {
        return switch (kind) {
            case 0 -> (input + salt) * 31 ^ (input >>> 3);
            case 1 -> (input ^ salt) * 17 + (salt >>> 2);
            case 2 -> (input - salt) * 7 ^ (input << 2);
            default -> throw new AssertionError("unknown oracle kind " + kind);
        };
    }

    private long verify(String name, IntSupplier action, boolean mixed, int iterations) {
        cursor = 0;
        long digest = 0x243f6a8885a308d3L;
        for (int i = 0; i < iterations; i++) {
            int index = i & MASK;
            int expected = oracle(mixed ? kinds[index] : 0, inputs[index], salts[index]);
            int actual = action.getAsInt();
            if (actual != expected) {
                throw new AssertionError(name + " iteration " + i + ": " + actual + " != " + expected);
            }
            digest = (digest ^ Integer.toUnsignedLong(actual)) * 0x100000001b3L;
        }
        System.out.println("ORACLE " + name + " receiverKinds=" + receiverKinds
                + " iterations=" + iterations + " digest=" + Long.toUnsignedString(digest, 16));
        return digest;
    }

    /** Run without JMH to compare interpreter and compiled behavior. */
    public static void main(String[] args) {
        int iterations = args.length > 0 ? Integer.parseInt(args[0]) : 20_000;
        int receiverKinds = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        String selected = args.length > 2 ? args[2] : "all";
        if (iterations <= 0) {
            throw new IllegalArgumentException("iterations must be positive");
        }
        PEAInlineFeedback benchmark = new PEAInlineFeedback();
        benchmark.receiverKinds = receiverKinds;
        benchmark.setup();
        long digest = 0;
        if (selected.equals("all") || selected.equals("exactStoredReceiver")) {
            digest ^= benchmark.verify("exactStoredReceiver", benchmark::exactStoredReceiver, false, iterations);
        }
        if (selected.equals("all") || selected.equals("nestedStoredReceiver")) {
            digest ^= benchmark.verify("nestedStoredReceiver", benchmark::nestedStoredReceiver, false, iterations);
        }
        if (selected.equals("all") || selected.equals("chainedStoredReceiver")) {
            digest ^= benchmark.verify("chainedStoredReceiver", benchmark::chainedStoredReceiver, false, iterations);
        }
        if (selected.equals("all") || selected.equals("mixedStoredReceiver")) {
            digest ^= benchmark.verify("mixedStoredReceiver", benchmark::mixedStoredReceiver, true, iterations);
        }
        if (selected.equals("all") || selected.equals("unknownStoredReceiver")) {
            digest ^= benchmark.verify("unknownStoredReceiver", benchmark::unknownStoredReceiver, true, iterations);
        }
        if (selected.equals("all") || selected.equals("noAllocationReceiver")) {
            digest ^= benchmark.verify("noAllocationReceiver", benchmark::noAllocationReceiver, true, iterations);
        }
        if (selected.equals("all") || selected.equals("directKnownReceiver")) {
            digest ^= benchmark.verify("directKnownReceiver", benchmark::directKnownReceiver, false, iterations);
        }
        if (!selected.equals("all") && !selected.equals("exactStoredReceiver")
                && !selected.equals("nestedStoredReceiver") && !selected.equals("chainedStoredReceiver")
                && !selected.equals("mixedStoredReceiver")
                && !selected.equals("unknownStoredReceiver") && !selected.equals("noAllocationReceiver")
                && !selected.equals("directKnownReceiver")) {
            throw new IllegalArgumentException("unknown benchmark " + selected);
        }
        System.out.println("PEA-INLINE-ORACLE " + Long.toUnsignedString(digest, 16));
    }
}
