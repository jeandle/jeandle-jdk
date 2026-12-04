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
public class JeandleUnsafeAtomics {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long INT = U.objectFieldOffset(JeandleUnsafeAtomics.class, "intValue");
    private static final long LONG = U.objectFieldOffset(JeandleUnsafeAtomics.class, "longValue");
    private static final long REF = U.objectFieldOffset(JeandleUnsafeAtomics.class, "reference");
    private static final long BYTES = U.arrayBaseOffset(byte[].class);

    private int intValue;
    private long longValue;
    private Object reference;
    private Object first;
    private Object second;
    private byte[] bytes;
    private long nativeAddress;
    private int cursor;

    @Setup
    public void setup() {
        bytes = new byte[64];
        first = new Object();
        second = new Object();
        reference = first;
        nativeAddress = U.allocateMemory(64);
        U.setMemory(nativeAddress, 64, (byte) 0);
    }

    @TearDown
    public void tearDown() {
        U.freeMemory(nativeAddress);
    }

    @Benchmark
    public byte byteAdd() { return U.getAndAddByte(bytes, BYTES, (byte) 1); }

    @Benchmark
    public short shortAdd() { return U.getAndAddShort(bytes, BYTES, (short) 1); }

    @Benchmark
    public int intAdd() { return U.getAndAddInt(this, INT, 1); }

    @Benchmark
    public long longAdd() { return U.getAndAddLong(this, LONG, 1); }

    @Benchmark
    public long longSet() { return U.getAndSetLong(this, LONG, ++cursor); }

    @Benchmark
    public boolean casSuccess() { return U.compareAndSetInt(this, INT, 0, 0); }

    @Benchmark
    public boolean casFailure() { return U.compareAndSetInt(this, INT, 1, 2); }

    @Benchmark
    public boolean weakPlain() { return U.weakCompareAndSetIntPlain(this, INT, 0, 0); }

    @Benchmark
    public int exchangeAcquire() { return U.compareAndExchangeIntAcquire(this, INT, 0, 0); }

    @Benchmark
    public int exchangeRelease() { return U.compareAndExchangeIntRelease(this, INT, 0, 0); }

    @Benchmark
    public boolean referenceCas() { return U.compareAndSetReference(this, REF, first, first); }

    @Benchmark
    public Object referenceSet() {
        return U.getAndSetReference(this, REF, (cursor++ & 1) == 0 ? second : first);
    }

    @Benchmark
    public long nativeAdd() { return U.getAndAddLong(null, nativeAddress, 1); }

    @Benchmark
    public long mixedAdd() {
        boolean nativeAccess = (cursor++ & 1) == 0;
        return U.getAndAddLong(nativeAccess ? null : bytes, nativeAccess ? nativeAddress : BYTES, 1);
    }

    @Benchmark
    public short unalignedShort() {
        return U.getAndAddShort(bytes, BYTES + 1, (short) 1);
    }

    @State(Scope.Benchmark)
    public static class Counter {
        private static final long VALUE = U.objectFieldOffset(Counter.class, "value");
        private long value;
    }

    @Benchmark
    @Threads(4)
    public long contendedAdd(Counter counter) {
        return U.getAndAddLong(counter, Counter.VALUE, 1);
    }
}
