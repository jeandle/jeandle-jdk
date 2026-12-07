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
public class JeandleUnsafeAtomicOptimizations {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long VALUE = U.objectFieldOffset(Cell.class, "value");
    private static final long REF = U.objectFieldOffset(Cell.class, "ref");
    private static final long LEFT = U.objectFieldOffset(Pair.class, "left");
    private static final long RIGHT = U.objectFieldOffset(Pair.class, "right");
    private static final long LONGS = U.arrayBaseOffset(long[].class);
    private static volatile Object published;

    static class Cell {
        int value;
        Object ref;
    }

    static class Pair {
        int left;
        int right;
    }

    public static class Receiver {
        private static final long VALUE = U.objectFieldOffset(Receiver.class, "value");
        private int value;

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        public boolean cas() {
            return U.compareAndSetInt(this, VALUE, 0, 0);
        }

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        public int add() {
            return U.getAndAddInt(this, VALUE, 1);
        }
    }

    private Object first;
    private Object second;
    private Cell shared;
    private Receiver receiver;
    private int sequence;

    @Setup
    public void setup() {
        first = new Object();
        second = new Object();
        shared = new Cell();
        shared.ref = first;
        receiver = new Receiver();
    }

    @Benchmark
    public int localPlain() {
        Cell cell = new Cell();
        cell.value = sequence++;
        return cell.value;
    }

    @Benchmark
    public int localCasInt() {
        Cell cell = new Cell();
        int old = sequence++;
        cell.value = old;
        boolean success = U.compareAndSetInt(cell, VALUE, old, old + 1);
        return cell.value + (success ? 1 : 0);
    }

    @Benchmark
    public int localCaxInt() {
        Cell cell = new Cell();
        int old = sequence++;
        cell.value = old;
        int witness = U.compareAndExchangeInt(cell, VALUE, old, old + 1);
        return witness + cell.value;
    }

    @Benchmark
    public int localCaxReference() {
        Cell cell = new Cell();
        cell.ref = first;
        Object witness = U.compareAndExchangeReference(cell, REF, first, second);
        return (witness == first ? 1 : 0) + (cell.ref == second ? 1 : 0);
    }

    @Benchmark
    public int localCaxReferenceAlias() {
        Object current = first;
        Object next = second;
        Cell cell = new Cell();
        cell.ref = current;
        Object witness = U.compareAndExchangeReference(cell, REF, current, next);
        return (witness == current ? 1 : 0) + (cell.ref == next ? 1 : 0);
    }

    @Benchmark
    public long localCaxArray() {
        long[] array = new long[1];
        long value = sequence++;
        U.putLong(array, LONGS, value);
        long witness = U.compareAndExchangeLong(array, LONGS, value, value + 1);
        return witness + array[0];
    }

    @Benchmark
    public int localCaxNestedReference() {
        Cell cell = new Cell();
        Cell expected = new Cell();
        Cell next = new Cell();
        expected.value = sequence++;
        next.value = expected.value + 1;
        cell.ref = expected;
        Object witness = U.compareAndExchangeReference(cell, REF, expected, next);
        return ((Cell) witness).value + ((Cell) cell.ref).value;
    }

    @Benchmark
    public int unknownOffsetCas() {
        Pair pair = new Pair();
        long offset = (sequence++ & 1) == 0 ? LEFT : RIGHT;
        boolean success = U.compareAndSetInt(pair, offset, 0, 1);
        return pair.left + pair.right + (success ? 1 : 0);
    }

    @Benchmark
    public int escapedCas() {
        Cell cell = new Cell();
        published = cell;
        boolean success = U.compareAndSetInt(cell, VALUE, 0, 1);
        return cell.value + (success ? 1 : 0);
    }

    @Benchmark
    public boolean receiverCas() {
        return receiver.cas();
    }

    @Benchmark
    public int receiverAdd() {
        return receiver.add();
    }

    @Benchmark
    public Object referenceSetFixed() {
        return U.getAndSetReference(shared, REF, first);
    }
}
