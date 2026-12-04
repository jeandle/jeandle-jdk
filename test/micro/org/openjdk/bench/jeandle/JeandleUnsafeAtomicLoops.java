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
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */
package org.openjdk.bench.jeandle;

import java.util.concurrent.TimeUnit;
import jdk.internal.misc.Unsafe;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleUnsafeAtomicLoops {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long VALUE = U.objectFieldOffset(Cell.class, "value");
    private static volatile Cell published;

    static class Cell {
        int value;
    }

    @Param({"64", "512"})
    public int length;

    private int sequence;

    @Setup
    public void setup() {
        JeandleUnsafeAtomicLoops probe = new JeandleUnsafeAtomicLoops();
        for (int n : new int[] {0, 1, 2, 3, 64, 512}) {
            for (int seed : new int[] {0, -1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                probe.length = n;
                int updates = (n + 1) >>> 1;
                int value = seed + updates;
                int witnesses = 0;
                for (int i = 0; i < n; i++) {
                    witnesses += seed + ((i + 1) >>> 1);
                }
                probe.sequence = seed;
                check(probe.localLoopCax(), witnesses + value);
                probe.sequence = seed;
                check(probe.localLoopPlain(), witnesses + value);
                probe.sequence = seed;
                check(probe.localLoopCas(), updates + value);
                probe.sequence = seed;
                check(probe.escapedLoopCax(), witnesses + value);
                int added = seed;
                int addSum = 0;
                int exchanged = seed;
                int exchangeSum = 0;
                for (int i = 0; i < n; i++) {
                    addSum += added;
                    added += (i & 3) - 1;
                    exchangeSum += exchanged;
                    exchanged = seed + (i >>> 1);
                }
                probe.sequence = seed;
                check(probe.localLoopAdd(), addSum + added);
                probe.sequence = seed;
                check(probe.localLoopSet(), exchangeSum + exchanged);
            }
        }
    }

    private static void check(int actual, int expected) {
        if (actual != expected) {
            throw new AssertionError(actual + " != " + expected);
        }
    }

    @Benchmark
    public int localLoopCax() {
        Cell cell = new Cell();
        int start = sequence++;
        cell.value = start;
        int sum = 0;
        for (int i = 0; i < length; i++) {
            int expected = start + (i >>> 1);
            sum += U.compareAndExchangeInt(cell, VALUE, expected, expected + 1);
        }
        return sum + cell.value;
    }

    @Benchmark
    public int localLoopCas() {
        Cell cell = new Cell();
        int start = sequence++;
        cell.value = start;
        int successes = 0;
        for (int i = 0; i < length; i++) {
            int expected = start + (i >>> 1);
            if (U.compareAndSetInt(cell, VALUE, expected, expected + 1)) {
                successes++;
            }
        }
        return successes + cell.value;
    }

    @Benchmark
    public int localLoopPlain() {
        Cell cell = new Cell();
        int start = sequence++;
        cell.value = start;
        int sum = 0;
        for (int i = 0; i < length; i++) {
            int expected = start + (i >>> 1);
            int old = cell.value;
            if (old == expected) {
                cell.value = expected + 1;
            }
            sum += old;
        }
        return sum + cell.value;
    }

    @Benchmark
    public int localLoopAdd() {
        Cell cell = new Cell();
        cell.value = sequence++;
        int sum = 0;
        for (int i = 0; i < length; i++) {
            sum += U.getAndAddInt(cell, VALUE, (i & 3) - 1);
        }
        return sum + cell.value;
    }

    @Benchmark
    public int localLoopSet() {
        Cell cell = new Cell();
        int start = sequence++;
        cell.value = start;
        int sum = 0;
        for (int i = 0; i < length; i++) {
            sum += U.getAndSetInt(cell, VALUE, start + (i >>> 1));
        }
        return sum + cell.value;
    }

    @Benchmark
    public int escapedLoopCax() {
        Cell cell = new Cell();
        int start = sequence++;
        cell.value = start;
        published = cell;
        int sum = 0;
        for (int i = 0; i < length; i++) {
            int expected = start + (i >>> 1);
            sum += U.compareAndExchangeInt(cell, VALUE, expected, expected + 1);
        }
        return sum + cell.value;
    }
}
