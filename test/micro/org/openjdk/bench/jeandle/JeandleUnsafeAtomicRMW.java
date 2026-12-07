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
import java.util.concurrent.atomic.AtomicInteger;
import jdk.internal.misc.Unsafe;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = {"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleUnsafeAtomicRMW {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long VALUE = U.objectFieldOffset(Cell.class, "value");
    private static final long WIDE = U.objectFieldOffset(Cell.class, "wide");
    private static final long REF = U.objectFieldOffset(Cell.class, "ref");
    private static final long SMALL = U.objectFieldOffset(Cell.class, "small");
    private static final long LEFT = U.objectFieldOffset(Pair.class, "left");
    private static final long RIGHT = U.objectFieldOffset(Pair.class, "right");
    private static final long LONGS = Unsafe.ARRAY_LONG_BASE_OFFSET;
    private static volatile Cell published;

    static class Cell {
        int value;
        long wide;
        byte small;
        Object ref;
    }

    static class Pair {
        int left;
        int right;
    }

    private int sequence;
    private Cell shared;
    private Object first;
    private Object second;

    @Setup
    public void setup() {
        shared = new Cell();
        first = new Object();
        second = new Object();
        shared.ref = first;
    }

    @Benchmark
    public int localAddInt() {
        Cell cell = new Cell();
        cell.value = sequence++;
        int old = U.getAndAddInt(cell, VALUE, 1);
        return old + cell.value;
    }

    @Benchmark
    public long localSetLong() {
        Cell cell = new Cell();
        long value = sequence++;
        cell.wide = value;
        long old = U.getAndSetLong(cell, WIDE, value + 1);
        return old + cell.wide;
    }

    @Benchmark
    public int localByteAdd() {
        Cell cell = new Cell();
        cell.small = (byte) sequence++;
        byte old = U.getAndAddByte(cell, SMALL, (byte) 1);
        return old + cell.small;
    }

    @Benchmark
    public int localSetReference() {
        Cell cell = new Cell();
        Object current = first;
        Object update = second;
        cell.ref = current;
        Object old = U.getAndSetReference(cell, REF, update);
        return sequence++ ^ ((old == current ? 1 : 0) + (cell.ref == update ? 1 : 0));
    }

    @Benchmark
    public int localSetNestedReference() {
        Cell cell = new Cell();
        Cell current = new Cell();
        Cell update = new Cell();
        current.value = sequence++;
        update.value = current.value + 1;
        cell.ref = current;
        Object old = U.getAndSetReference(cell, REF, update);
        return ((Cell) old).value + ((Cell) cell.ref).value;
    }

    @Benchmark
    public long localAddArray() {
        long[] array = new long[1];
        long old = U.getAndAddLong(array, LONGS, sequence++);
        return old + array[0];
    }

    @Benchmark
    public int localAtomicInteger() {
        AtomicInteger cell = new AtomicInteger(sequence++);
        int old = cell.getAndIncrement();
        return old + cell.get();
    }

    @Benchmark
    public int unknownOffsetAdd() {
        Pair pair = new Pair();
        pair.left = sequence;
        long offset = (sequence++ & 1) == 0 ? LEFT : RIGHT;
        int old = U.getAndAddInt(pair, offset, 1);
        return old + pair.left + pair.right;
    }

    @Benchmark
    public int escapedAdd() {
        Cell cell = new Cell();
        cell.value = sequence++;
        published = cell;
        int old = U.getAndAddInt(cell, VALUE, 1);
        return old + cell.value;
    }

    @Benchmark
    public int sharedAdd() {
        return U.getAndAddInt(shared, VALUE, 1);
    }

    @Benchmark
    public Object sharedSetReference() {
        return U.getAndSetReference(shared, REF, (sequence++ & 1) == 0 ? first : second);
    }
}
