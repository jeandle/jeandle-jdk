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
@Fork(value = 3, jvmArgsAppend = {"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleUnsafeAtomicGroups {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
    private static final long TEXT = U.objectFieldOffset(Cell.class, "text");
    private static final long OBJECT = U.objectFieldOffset(Cell.class, "object");
    private static volatile byte[] published;

    public static class Cell { String text; Object object; }

    private final Cell cell = new Cell();
    private long sequence;

    @Setup
    public void setup() {
        cell.text = "first";
        cell.object = "first";
    }

    @Benchmark
    public String typedReferenceExchange() {
        return (String) U.getAndSetReference(cell, TEXT, "next");
    }

    @Benchmark
    public String typedReferenceCax() {
        return (String) U.compareAndExchangeReference(cell, TEXT, "next", "next");
    }

    @Benchmark
    public String unknownReferenceExchange() {
        return (String) U.getAndSetReference(cell, OBJECT, "next");
    }

    @Benchmark
    public boolean nullExpectedCas() {
        return U.compareAndSetReference(cell, OBJECT, null, "next");
    }

    @Benchmark
    public long packedCax() {
        byte[] bytes = new byte[8];
        long value = sequence++;
        U.putLong(bytes, BASE, value);
        long expected = value ^ (value & 1L);
        long witness = U.compareAndExchangeLong(bytes, BASE, expected, value + 17L);
        return witness ^ U.getLong(bytes, BASE);
    }

    @Benchmark
    public long packedAdd() {
        byte[] bytes = new byte[8];
        long value = sequence++;
        U.putLong(bytes, BASE, value);
        long witness = U.getAndAddLong(bytes, BASE, 17L);
        return witness ^ U.getLong(bytes, BASE);
    }

    @Benchmark
    public long packedExchange() {
        byte[] bytes = new byte[8];
        long value = sequence++;
        U.putLong(bytes, BASE, value);
        long witness = U.getAndSetLong(bytes, BASE, value + 17L);
        return witness ^ U.getLong(bytes, BASE);
    }

    @Benchmark
    public long escapedPackedCax() {
        byte[] bytes = new byte[8];
        long value = sequence++;
        U.putLong(bytes, BASE, value);
        published = bytes;
        long witness = U.compareAndExchangeLong(bytes, BASE, value, value + 17L);
        return witness ^ U.getLong(bytes, BASE);
    }

    @Benchmark
    public int overlappingPackedCas() {
        byte[] bytes = new byte[8];
        U.putLong(bytes, BASE, -1L);
        int value = (int) sequence++;
        U.compareAndSetInt(bytes, BASE, -1, value);
        return U.getInt(bytes, BASE);
    }
}
