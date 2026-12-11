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
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */
package org.openjdk.bench.jeandle;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

// Under this diagnosis the frontend emits jeandle.check_if_value_based for
// every synchronized receiver. PEA folds it for a fresh exact receiver: a
// plain receiver then loses its lock and its allocation, a value-based
// receiver keeps the diagnostic slow path and its allocation. The diagnosis
// logs every synchronization on a value-based class together with its stack,
// so synchronizedFreshValueBased measures the logging: it is built for its
// compiled shape and is not scored.
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {"-XX:+UnlockDiagnosticVMOptions",
        "-XX:DiagnoseSyncOnValueBasedClasses=2"})
public class PEAValueBasedMonitor {

    volatile int ix;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        ix = 7;
    }

    @Benchmark public int synchronizedFreshObject() {
        Object o = new Object();
        synchronized (o) { return ix; }
    }

    // The synchronization lint reports what this benchmark measures, and the
    // benchmark build compiles with -Werror, so the lint is suppressed here.
    // Not scored: the diagnosis prints a diagnostic with the stack at every execution.
    @SuppressWarnings("synchronization")
    @Benchmark public int synchronizedFreshValueBased() {
        OptionalInt box = OptionalInt.of(ix);
        synchronized (box) { return ix; }
    }
}
