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
 *
 */
package org.openjdk.bench.jeandle;

import java.lang.invoke.MethodHandle;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** Encoding with varying source and destination offsets. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {"--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleCharacterIntrinsicOffsets {
    private static final MethodHandle ENCODE = StringIntrinsicBridge.find("encodeByteISO", int.class,
            byte[].class, int.class, byte[].class, int.class, int.class);

    @Param({"16", "80", "1024"}) public int length;
    private byte[][] sources;
    private byte[] destination;
    private int cursor;

    @Setup
    public void setup() throws Throwable {
        sources = new byte[16][2 * length];
        destination = new byte[length];
        boolean little = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        for (int v = 0; v < sources.length; v++) {
            for (int i = 0; i < length; i++) {
                sources[v][2 * i + (little ? 0 : 1)] = (byte) ('a' + v);
            }
            int sp = v & 7;
            int dp = 7 - sp;
            int count = length - 8;
            int result = (int) ENCODE.invokeExact(sources[v], sp, destination, dp, count);
            if (result != count) throw new AssertionError("encoding prefix");
            for (int i = 0; i < count; i++) {
                if (destination[dp + i] != (byte) ('a' + v)) throw new AssertionError("encoding bytes");
            }
        }
    }

    @Benchmark
    public int byteOffsets() throws Throwable {
        int v = cursor++ & 15;
        int sp = v & 7;
        return (int) ENCODE.invokeExact(sources[v], sp, destination, 7 - sp, length - 8);
    }
}
