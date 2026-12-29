/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this work).
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood City, CA 94065 USA
 * or visit www.oracle.com if you need additional information or have any
 * questions.
 */
package org.openjdk.bench.jeandle;

import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * Loops whose array reference is a field and whose bound is that array's
 * length. The reference is read from the field again on every use, so the
 * loop is strip-mined and vectorized only if those reads are recognized as
 * loop-invariant across the safepoint poll. {@code localReference} reads the
 * field once into a local and is the reference for the other kernels.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleFieldBoundLoops {
    @Param({"4096", "262144"})
    public int size;

    static final class Holder {
        int[] values;
        Holder(int[] values) {
            this.values = values;
        }
    }

    int[] values;
    static int[] staticValues;
    Holder holder;
    static Holder staticHolder;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        Random random = new Random(181126);
        values = new int[size];
        int sum = 0;
        int stride3Sum = 0;
        for (int i = 0; i < size; i++) {
            values[i] = random.nextInt();
            sum += values[i];
        }
        for (int i = 0; i < size; i += 3) {
            stride3Sum += values[i];
        }
        staticValues = values;
        holder = new Holder(values);
        staticHolder = new Holder(values);
        JeandleBenchmarkSupport.check(instanceFieldKernel() == sum, "instance field");
        JeandleBenchmarkSupport.check(staticFieldKernel() == sum, "static field");
        JeandleBenchmarkSupport.check(holderKernel(holder) == sum, "holder field");
        JeandleBenchmarkSupport.check(staticHolderKernel() == sum, "static holder field");
        JeandleBenchmarkSupport.check(staticFieldStride3Kernel() == stride3Sum, "static field, stride 3");
        JeandleBenchmarkSupport.check(localReferenceKernel() == sum, "local reference");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private int instanceFieldKernel() {
        int sum = 0;
        for (int i = 0; i < values.length; i++) sum += values[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static int staticFieldKernel() {
        int sum = 0;
        for (int i = 0; i < staticValues.length; i++) sum += staticValues[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static int holderKernel(Holder h) {
        int sum = 0;
        for (int i = 0; i < h.values.length; i++) sum += h.values[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static int staticHolderKernel() {
        int sum = 0;
        for (int i = 0; i < staticHolder.values.length; i++) sum += staticHolder.values[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static int staticFieldStride3Kernel() {
        int sum = 0;
        for (int i = 0; i < staticValues.length; i += 3) sum += staticValues[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private int localReferenceKernel() {
        int[] a = values;
        int sum = 0;
        for (int i = 0; i < a.length; i++) sum += a[i];
        return sum;
    }

    @Benchmark
    public int instanceField() {
        return instanceFieldKernel();
    }

    @Benchmark
    public int staticField() {
        return staticFieldKernel();
    }

    @Benchmark
    public int holderField() {
        return holderKernel(holder);
    }

    @Benchmark
    public int staticHolderField() {
        return staticHolderKernel();
    }

    @Benchmark
    public int staticFieldStride3() {
        return staticFieldStride3Kernel();
    }

    @Benchmark
    public int localReference() {
        return localReferenceKernel();
    }
}
