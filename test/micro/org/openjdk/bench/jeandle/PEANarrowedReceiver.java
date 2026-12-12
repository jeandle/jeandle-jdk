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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;

/**
 * Inlining the interface handle's receiver check exposes a fresh allocation
 * through an assume_java_type marker. Keep the benchmark entry separate from
 * the harness so that its profile and deoptimization site are identifiable.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = "-XX:CompileCommand=inline,java.lang.invoke.DirectMethodHandle$Interface::checkReceiver")
public class PEANarrowedReceiver {
    interface Shape {
        int size();
    }

    static final class Sized implements Shape {
        final int value;

        Sized(int value) {
            this.value = value;
        }

        public int size() {
            return value;
        }
    }

    static final MethodHandle SIZE;
    static {
        try {
            SIZE = MethodHandles.lookup().findVirtual(Shape.class, "size", MethodType.methodType(int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    volatile int input = 17;
    volatile boolean escape;
    volatile Shape published;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int scalar() throws Throwable {
        Shape receiver = new Sized(input);
        return (int) SIZE.invokeExact(receiver);
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int publish() throws Throwable {
        Shape receiver = new Sized(input);
        int result = (int) SIZE.invokeExact(receiver);
        published = receiver;
        return result;
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int rareEscape() throws Throwable {
        Shape receiver = new Sized(input);
        int result = (int) SIZE.invokeExact(receiver);
        if (escape) {
            published = receiver;
        }
        return result;
    }

    // Take the cold edge once after timing. An unstable-if trap must recover
    // the captured input before the interpreter publishes the receiver.
    @TearDown
    public void verify(BenchmarkParams params) throws Throwable {
        if (params.getBenchmark().endsWith(".rareEscape")) {
            input = -31;
            escape = true;
            JeandleBenchmarkSupport.check(rareEscape() == input, "cold size");
        }
        if (params.getBenchmark().endsWith(".scalar")) {
            JeandleBenchmarkSupport.check(scalar() == input, "size");
        } else {
            JeandleBenchmarkSupport.check(published.size() == input, "published size");
        }
    }
}
