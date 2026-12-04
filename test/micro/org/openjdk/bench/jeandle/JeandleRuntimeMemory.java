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
public class JeandleRuntimeMemory {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long REF = U.objectFieldOffset(JeandleRuntimeMemory.class, "reference");
    private static final long COUNT = U.objectFieldOffset(JeandleRuntimeMemory.class, "count");
    private Object reference;
    private Object update = new Object();
    private int count = 17;
    private volatile int ordered = 17;
    private int primitive;
    @Param({"64"})
    public int length;

    @Benchmark
    public int plainReferenceStoreLoop() {
        int limit = length;
        int sum = 0;
        for (int i = 0; i < limit; i++) {
            sum += count;
            reference = update;
        }
        return sum;
    }

    @Benchmark
    public int dynamicReferenceStoreLoop() {
        int sum = 0;
        for (int i = 0; i < length; i++) {
            sum += count;
            reference = update;
        }
        return sum;
    }

    @Benchmark
    public int plainReferenceStore() {
        int before = count;
        reference = update;
        return before + count;
    }

    @Benchmark
    public int plainPrimitiveStore() {
        int before = count;
        primitive = 31;
        return before + count;
    }

    @Benchmark
    public int orderedLoadStore() {
        int before = ordered;
        reference = update;
        return before + ordered;
    }

    @Benchmark
    public int referenceExchange() {
        int before = count;
        U.getAndSetReference(this, REF, update);
        return before + count;
    }

    @Benchmark
    public int changedAtomicField() {
        int before = count;
        U.getAndAddInt(this, COUNT, 1);
        reference = update;
        return before + count;
    }
}
