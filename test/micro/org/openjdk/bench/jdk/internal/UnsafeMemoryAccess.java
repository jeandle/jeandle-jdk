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
 * version 2 for more details (a copy is included with the LICENSE file that
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

package org.openjdk.bench.jeandle;

import java.util.concurrent.TimeUnit;

import jdk.internal.misc.Unsafe;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/**
 * Measures common-case Unsafe memory accesses. Except for the intrinsic-path
 * reference below, each method uses non-final state for the base object and
 * offset, and consumes every observable result with an explicit Blackhole,
 * so the JIT cannot fold the access away.
 *
 * These are not all intrinsic-path scores. With unproven alignment, Jeandle
 * uses offset-aware decomposition for plain primitive accesses and runtime
 * guards for volatile/acquire/release accesses. The guards keep the direct
 * atomic fast path when the offset is aligned and deoptimize only on the cold
 * unsupported path. The intrinsic-path reference uses static-final non-null
 * state for an aligned plain int load; TestUnsafeMemoryAccessIR is the path
 * oracle.
 *
 * Primitive accesses cover both a Java-heap payload and a null-base native
 * address. Reference accesses intentionally use only the Java-heap payload:
 * null-base reference access is not a raw pointer load and must stay on the
 * unsupported fallback path rather than being intrinsified.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"})
public class UnsafeMemoryAccess {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final Payload INTRINSIC_PATH_PAYLOAD = new Payload();
    private static final long INTRINSIC_PATH_INT_OFFSET;

    static {
        try {
            INTRINSIC_PATH_INT_OFFSET = U.objectFieldOffset(
                    Payload.class.getDeclaredField("first"));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** A small payload object with both a primitive and a reference field. */
    private static final class Payload {
        short shortField;
        char charField;
        int first;
        int second;
        int third;
        int fourth;
        long longField;
        Object reference;
    }

    private Payload payload;
    private Object referenceValue;

    private long intOffset;
    private long unalignedIntOffset;
    private long unalignedShortOffset;
    private long unalignedCharOffset;
    private long unalignedLongOffset;
    private long referenceOffset;

    private long nativeAddress;
    private long unalignedNativeAddress;
    private long unalignedShortNativeAddress;
    private long unalignedCharNativeAddress;
    private long unalignedLongNativeAddress;

    @Setup
    public void setup() throws Exception {
        payload = new Payload();
        referenceValue = new Object();

        payload.shortField = (short) 0xF201;
        payload.charField = (char) 0xBEEF;
        payload.first = 0x01010101;
        payload.second = 0x02020202;
        payload.third = 0x03030303;
        payload.fourth = 0x04040404;
        payload.longField = 0x0102030405060708L;
        payload.reference = referenceValue;
        INTRINSIC_PATH_PAYLOAD.first = 0x11223344;

        intOffset = U.objectFieldOffset(Payload.class.getDeclaredField("first"));
        unalignedIntOffset = intOffset + 1;
        unalignedShortOffset = U.objectFieldOffset(
                Payload.class.getDeclaredField("shortField")) + 1;
        unalignedCharOffset = U.objectFieldOffset(
                Payload.class.getDeclaredField("charField")) + 1;
        unalignedLongOffset = U.objectFieldOffset(
                Payload.class.getDeclaredField("longField")) + 1;
        referenceOffset = U.objectFieldOffset(Payload.class.getDeclaredField("reference"));

        nativeAddress = U.allocateMemory(64);
        unalignedNativeAddress = nativeAddress + 5;
        unalignedShortNativeAddress = nativeAddress + 1;
        unalignedCharNativeAddress = nativeAddress + 3;
        unalignedLongNativeAddress = nativeAddress + 9;

        U.putShortUnaligned(null, unalignedShortNativeAddress, (short) 0xF201);
        U.putCharUnaligned(null, unalignedCharNativeAddress, (char) 0xBEEF);
        U.putLongUnaligned(null, unalignedLongNativeAddress,
                0x0102030405060708L);
        U.putInt(null, nativeAddress, 0x11223344);
        U.putIntUnaligned(null, unalignedNativeAddress, 0x55667788);
    }

    @TearDown
    public void tearDown() {
        U.freeMemory(nativeAddress);
    }

    @Benchmark
    public void plainGetInt(Blackhole blackhole) {
        blackhole.consume(U.getInt(payload, intOffset));
        blackhole.consume(U.getInt(null, nativeAddress));
    }

    /**
     * Path reference only: static-final base and offset make the aligned
     * plain-int intrinsic path visible without a null-base runtime branch.
     */
    @Benchmark
    public void plainGetIntIntrinsicPath(Blackhole blackhole) {
        blackhole.consume(
                U.getInt(INTRINSIC_PATH_PAYLOAD, INTRINSIC_PATH_INT_OFFSET));
    }

    @Benchmark
    public void plainPutInt(Blackhole blackhole) {
        U.putInt(payload, intOffset, 0x11223344);
        U.putInt(null, nativeAddress, 0x11223344);
        blackhole.consume(U.getInt(payload, intOffset));
        blackhole.consume(U.getInt(null, nativeAddress));
    }

    @Benchmark
    public void volatileGetInt(Blackhole blackhole) {
        blackhole.consume(U.getIntVolatile(payload, intOffset));
        blackhole.consume(U.getIntVolatile(null, nativeAddress));
    }

    @Benchmark
    public void volatilePutInt(Blackhole blackhole) {
        U.putIntVolatile(payload, intOffset, 0x11223344);
        U.putIntVolatile(null, nativeAddress, 0x11223344);
        blackhole.consume(U.getIntVolatile(payload, intOffset));
        blackhole.consume(U.getIntVolatile(null, nativeAddress));
    }

    @Benchmark
    public void acquireGetInt(Blackhole blackhole) {
        blackhole.consume(U.getIntAcquire(payload, intOffset));
        blackhole.consume(U.getIntAcquire(null, nativeAddress));
    }

    @Benchmark
    public void releasePutInt(Blackhole blackhole) {
        U.putIntRelease(payload, intOffset, 0x11223344);
        U.putIntRelease(null, nativeAddress, 0x11223344);
        blackhole.consume(U.getIntAcquire(payload, intOffset));
        blackhole.consume(U.getIntAcquire(null, nativeAddress));
    }

    @Benchmark
    public void unalignedGetInt(Blackhole blackhole) {
        blackhole.consume(U.getIntUnaligned(payload, unalignedIntOffset));
        blackhole.consume(U.getIntUnaligned(null, unalignedNativeAddress));
    }

    @Benchmark
    public void unalignedGetShort(Blackhole blackhole) {
        blackhole.consume(U.getShortUnaligned(payload, unalignedShortOffset));
        blackhole.consume(U.getShortUnaligned(null, unalignedShortNativeAddress));
    }

    @Benchmark
    public void unalignedGetChar(Blackhole blackhole) {
        blackhole.consume(U.getCharUnaligned(payload, unalignedCharOffset));
        blackhole.consume(U.getCharUnaligned(null, unalignedCharNativeAddress));
    }

    @Benchmark
    public void unalignedGetLong(Blackhole blackhole) {
        blackhole.consume(U.getLongUnaligned(payload, unalignedLongOffset));
        blackhole.consume(U.getLongUnaligned(null, unalignedLongNativeAddress));
    }

    @Benchmark
    public void unalignedPutInt(Blackhole blackhole) {
        U.putIntUnaligned(payload, unalignedIntOffset, 0x11223344);
        U.putIntUnaligned(null, unalignedNativeAddress, 0x11223344);
        blackhole.consume(U.getIntUnaligned(payload, unalignedIntOffset));
        blackhole.consume(U.getIntUnaligned(null, unalignedNativeAddress));
    }

    @Benchmark
    public void unalignedPutShort(Blackhole blackhole) {
        U.putShortUnaligned(payload, unalignedShortOffset, (short) 0xF201);
        U.putShortUnaligned(null, unalignedShortNativeAddress, (short) 0xF201);
        blackhole.consume(U.getShortUnaligned(payload, unalignedShortOffset));
        blackhole.consume(U.getShortUnaligned(null, unalignedShortNativeAddress));
    }

    @Benchmark
    public void unalignedPutChar(Blackhole blackhole) {
        U.putCharUnaligned(payload, unalignedCharOffset, (char) 0xBEEF);
        U.putCharUnaligned(null, unalignedCharNativeAddress, (char) 0xBEEF);
        blackhole.consume(U.getCharUnaligned(payload, unalignedCharOffset));
        blackhole.consume(U.getCharUnaligned(null, unalignedCharNativeAddress));
    }

    @Benchmark
    public void unalignedPutLong(Blackhole blackhole) {
        U.putLongUnaligned(payload, unalignedLongOffset,
                0x0102030405060708L);
        U.putLongUnaligned(null, unalignedLongNativeAddress,
                0x0102030405060708L);
        blackhole.consume(U.getLongUnaligned(payload, unalignedLongOffset));
        blackhole.consume(U.getLongUnaligned(null, unalignedLongNativeAddress));
    }

    @Benchmark
    public void plainGetReference(Blackhole blackhole) {
        blackhole.consume(U.getReference(payload, referenceOffset));
    }

    @Benchmark
    public void plainPutReference(Blackhole blackhole) {
        U.putReference(payload, referenceOffset, referenceValue);
        blackhole.consume(U.getReference(payload, referenceOffset));
    }
}
