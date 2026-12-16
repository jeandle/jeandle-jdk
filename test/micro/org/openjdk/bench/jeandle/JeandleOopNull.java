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

import java.util.Random;
import java.util.concurrent.TimeUnit;
import jdk.internal.misc.Unsafe;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(JeandleOopNull.COUNT)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED")
public class JeandleOopNull {
    static final int COUNT = 256;
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long LEFT = U.objectFieldOffset(Cell.class, "left");

    static class Cell {
        Cell left;
        Cell right;
        int value;
    }

    @State(Scope.Thread)
    public static class Reads {
        @Param({"10", "90"})
        public int nullPercent;

        final Cell[] cells = new Cell[COUNT];

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            Random random = new Random(37);
            for (int i = 0; i < COUNT; i++) {
                Cell cell = cells[i] = new Cell();
                cell.value = i + 1;
                cell.left = random.nextInt(100) < nullPercent ? null : cell;
                cell.right = random.nextBoolean() ? cell.left : new Cell();
            }
        }
    }

    @State(Scope.Thread)
    public static class Writes {
        final Cell[] cells = new Cell[COUNT];
        final Cell[] references = new Cell[COUNT];

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            for (int i = 0; i < COUNT; i++) {
                cells[i] = new Cell();
            }
        }

        // Restore old references outside the timed batch so SATB and exchange
        // witness measurements see live objects throughout every iteration.
        @Setup(Level.Invocation)
        public void restore() {
            for (int i = 0; i < COUNT; i++) {
                Cell cell = cells[i];
                cell.left = cell;
                references[i] = cell;
            }
        }
    }

    @Benchmark
    public int nullCount(Reads state) {
        int count = 0;
        for (Cell cell : state.cells) {
            count += cell.left == null ? 1 : 0;
        }
        return count;
    }

    @Benchmark
    public int conditionalRead(Reads state) {
        int sum = 0;
        for (Cell cell : state.cells) {
            Cell ref = cell.left;
            sum += ref == null ? 9 : ref.value;
        }
        return sum;
    }

    @Benchmark
    public int sameReference(Reads state) {
        int count = 0;
        for (Cell cell : state.cells) {
            count += cell.left == cell.right ? 1 : 0;
        }
        return count;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int readBoth(Cell a, Cell b) {
        return (a == null ? 0 : a.value) + (b == null ? 0 : b.value);
    }

    @Benchmark
    public int sameAcrossCall(Reads state) {
        int sum = 0;
        for (Cell cell : state.cells) {
            Cell a = cell.left;
            Cell b = cell.right;
            sum += readBoth(a, b) + (a == b ? 1 : 0);
        }
        return sum;
    }

    @State(Scope.Thread)
    public static class Exchanges extends Reads {
        final Cell[] initial = new Cell[COUNT];

        @Override
        @Setup
        public void setup() {
            super.setup();
            for (int i = 0; i < COUNT; i++) {
                initial[i] = cells[i].left;
            }
        }

        @Setup(Level.Invocation)
        public void restore() {
            for (int i = 0; i < COUNT; i++) {
                cells[i].left = initial[i];
            }
        }
    }

    @Benchmark
    public int exchangeIsNull(Exchanges state) {
        int count = 0;
        for (Cell cell : state.cells) {
            count += U.getAndSetReference(cell, LEFT, null) == null ? 1 : 0;
        }
        return count;
    }

    @Benchmark
    public int compareExchangeIsNull(Reads state) {
        int count = 0;
        for (Cell cell : state.cells) {
            count += U.compareAndExchangeReference(cell, LEFT, null, null) == null ? 1 : 0;
        }
        return count;
    }

    @Benchmark
    public void clearField(Writes state) {
        for (Cell cell : state.cells) {
            cell.left = null;
        }
    }

    @Benchmark
    public void clearArray(Writes state) {
        for (int i = 0; i < COUNT; i++) {
            state.references[i] = null;
        }
    }

    @Benchmark
    public void dropExchange(Writes state) {
        for (Cell cell : state.cells) {
            U.getAndSetReference(cell, LEFT, null);
        }
    }

    @Benchmark
    public void useExchange(Writes state, Blackhole bh) {
        for (Cell cell : state.cells) {
            bh.consume(U.getAndSetReference(cell, LEFT, null));
        }
    }

    static class Node {
        Node next;
        int value;
    }

    // Null-terminated lists of several lengths. A walk reads the value and
    // the successor of every node; its loop variable is a merged reference.
    @State(Scope.Thread)
    public static class Walks {
        Node head4;
        Node head16;
        Node head64;
        Node head256;

        @Setup
        public void setup() {
            JeandleBenchmarkSupport.requireJavaBlackhole();
            head4 = list(4);
            head16 = list(16);
            head64 = list(64);
            head256 = list(256);
        }

        private static Node list(int length) {
            Node head = new Node();
            head.value = length;
            Node node = head;
            for (int i = length - 1; i > 0; i--) {
                node.next = new Node();
                node = node.next;
                node.value = i;
            }
            return head;
        }
    }

    // The head comes from a field, as in a collection: a reference that
    // arrives as an argument has no narrow form to begin with.
    @Benchmark
    @OperationsPerInvocation(4)
    public int walk4(Walks state) {
        int sum = 0;
        for (Node node = state.head4; node != null; node = node.next) {
            sum += node.value;
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(16)
    public int walk16(Walks state) {
        int sum = 0;
        for (Node node = state.head16; node != null; node = node.next) {
            sum += node.value;
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(64)
    public int walk64(Walks state) {
        int sum = 0;
        for (Node node = state.head64; node != null; node = node.next) {
            sum += node.value;
        }
        return sum;
    }

    @Benchmark
    @OperationsPerInvocation(256)
    public int walk256(Walks state) {
        int sum = 0;
        for (Node node = state.head256; node != null; node = node.next) {
            sum += node.value;
        }
        return sum;
    }

    // Each dereference but the first is a decoded reference behind an
    // implicit null guard.
    @Benchmark
    @OperationsPerInvocation(1)
    public int implicitChain4(Walks state) {
        return state.head16.next.next.next.next.value;
    }

    // Explicit null tests on decoded references, each before its dereference.
    @Benchmark
    @OperationsPerInvocation(1)
    public int explicitChain4(Walks state) {
        Node a = state.head16.next;
        if (a == null) return -1;
        Node b = a.next;
        if (b == null) return -2;
        Node c = b.next;
        if (c == null) return -3;
        Node d = c.next;
        if (d == null) return -4;
        return d.value;
    }
}
