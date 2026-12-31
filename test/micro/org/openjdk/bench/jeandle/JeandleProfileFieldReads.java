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

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/**
 * Non-null arguments to inlined field readers. Keep each caller out of the
 * batch loop so the reader sees an argument with a profile at its call site.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@OperationsPerInvocation(JeandleProfileFieldReads.COUNT)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@State(Scope.Thread)
public class JeandleProfileFieldReads {
    static final int COUNT = 256;
    private static final MethodHandle READ;

    static {
        try {
            READ = MethodHandles.lookup().findVirtual(Cell.class, "read", MethodType.methodType(int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static final class Cell {
        int x;
        int y;

        int read() {
            return x;
        }
    }

    private final Cell[] cells = new Cell[COUNT];

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        for (int i = 0; i < COUNT; i++) {
            Cell cell = cells[i] = new Cell();
            cell.x = i + 1;
            cell.y = 2 * i + 1;
        }
    }

    private static int field(Cell cell) {
        return cell.x;
    }

    private static int fields(Cell cell) {
        return cell.x + cell.y;
    }

    private static void write(Cell cell) {
        cell.x = 1;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int ordinaryKernel(Cell cell) {
        return field(cell);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int methodHandleKernel(Cell cell) throws Throwable {
        return (int) READ.invokeExact(cell);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int multiFieldKernel(Cell cell) {
        return fields(cell);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int writeKernel(Cell cell) {
        write(cell);
        return cell.x;
    }

    @Benchmark
    @Fork(value = 2, jvmArgsPrepend = "-XX:TypeProfileLevel=222")
    public int ordinary() {
        int sum = 0;
        for (Cell cell : cells) {
            sum += ordinaryKernel(cell);
        }
        return sum;
    }

    @Benchmark
    @Fork(value = 2, jvmArgsPrepend = "-XX:TypeProfileLevel=111")
    public int methodHandle() throws Throwable {
        int sum = 0;
        for (Cell cell : cells) {
            sum += methodHandleKernel(cell);
        }
        return sum;
    }

    @Benchmark
    @Fork(value = 2, jvmArgsPrepend = "-XX:TypeProfileLevel=222")
    public int multiField() {
        int sum = 0;
        for (Cell cell : cells) {
            sum += multiFieldKernel(cell);
        }
        return sum;
    }

    @Benchmark
    @Fork(value = 2, jvmArgsPrepend = "-XX:TypeProfileLevel=222")
    public int writeField() {
        int sum = 0;
        for (Cell cell : cells) {
            sum += writeKernel(cell);
        }
        return sum;
    }
}
