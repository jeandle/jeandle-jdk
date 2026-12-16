/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 */
package org.openjdk.bench.jeandle.shortosr;

import java.util.concurrent.TimeUnit;
import org.openjdk.bench.jeandle.JeandleBenchmarkSupport;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.infra.IterationParams;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
// Bound each sample independently of the total measurement time. For
// 4097 iterations the conservative MDO budget is about a million calls.
@Warmup(iterations = 60, time = 100, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 25, time = 100, timeUnit = TimeUnit.MILLISECONDS)
// Direct JMH runs from the micro image use the sibling jar. The make runner
// stages that jar in the working directory for Short OSR selections.
@Fork(value = 5, jvmArgsPrepend = {
        "-Xbootclasspath/a:whitebox.jar", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
        "-XX:+UnlockExperimentalVMOptions", "-XX:+EnableJVMCI", "--add-modules=jdk.internal.vm.ci",
        "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.meta=ALL-UNNAMED",
        "--add-exports=jdk.internal.vm.ci/jdk.vm.ci.runtime=ALL-UNNAMED",
        "-XX:-TieredCompilation", "-Xbatch",
        "-XX:CompileCommand=CompileThresholdScaling,org.openjdk.bench.jeandle.shortosr.ShortOSRKernels::*,0.0001"
})
@Threads(1)
@State(Scope.Thread)
public class JeandleShortOSRChecks {
    // The interpreter executes the first iteration. N=1 measures the OSR
    // transfer and exit without executing a compiled loop body.
    @Param({"1", "2", "3", "9", "4097"})
    public int totalN;
    public int[] a, c;
    public long[] b, d;
    public long calls, checksum, callLimit;
    private ShortOSRSupport support;

    @Setup(Level.Trial)
    public void setupTrial(BenchmarkParams params) throws Exception {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        // The evidence identifies the average-time stub and counts all
        // interpreter entries to the kernel, including those on other threads.
        if (params.getMode() != Mode.AverageTime || params.getThreads() != 1) {
            throw new IllegalArgumentException("Short OSR checks require -bm avgt -t 1");
        }
        support = new ShortOSRSupport(params.getBenchmark(), totalN);
        support.install();
        a = new int[8192]; c = new int[8192];
        b = new long[8192]; d = new long[8192];
    }

    @Setup(Level.Iteration)
    public void setupIteration(IterationParams params) throws Exception {
        support.begin(this, params.getType().toString());
    }

    @TearDown(Level.Iteration)
    public void teardownIteration() throws Exception {
        support.end(this);
    }

    @TearDown(Level.Trial)
    public void teardownTrial() throws Exception {
        support.finish();
    }

    @Benchmark public void readInt(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        int value = ShortOSRKernels.testReadInt(a, totalN);
        calls++; checksum += value; bh.consume(value);
    }
    @Benchmark public void readLong(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        long value = ShortOSRKernels.testReadLong(b, totalN);
        calls++; checksum += value; bh.consume(value);
    }
    @Benchmark public void writeInt(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        ShortOSRKernels.testWriteInt(a, totalN);
        calls++; bh.consume(a);
    }
    @Benchmark public void writeLong(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        ShortOSRKernels.testWriteLong(b, totalN);
        calls++; bh.consume(b);
    }
    @Benchmark public void twoReadInt(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        int value = ShortOSRKernels.testTwoReadInt(a, c, totalN);
        calls++; checksum += value; bh.consume(value);
    }
    @Benchmark public void twoReadLong(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        long value = ShortOSRKernels.testTwoReadLong(b, d, totalN);
        calls++; checksum += value; bh.consume(value);
    }
    @Benchmark public void twoWriteInt(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        ShortOSRKernels.testTwoWriteInt(a, c, totalN);
        calls++; bh.consume(c);
    }
    @Benchmark public void twoWriteLong(Blackhole bh) {
        if (calls >= callLimit) throw new IllegalStateException("MDO counter safety call limit reached");
        ShortOSRKernels.testTwoWriteLong(b, d, totalN);
        calls++; bh.consume(d);
    }
}
