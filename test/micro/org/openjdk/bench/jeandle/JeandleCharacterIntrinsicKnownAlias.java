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
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Same-array encoding with identity exposed at the intrinsic call site. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {"--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleCharacterIntrinsicKnownAlias {
    private static final MethodHandle ENCODE = StringIntrinsicBridge.find("encodeByteISOAlias",
            int.class, byte[].class, int.class, int.class, int.class);

    @Param({"16", "1024"})
    public int length;
    private byte[][] arrays;
    private int cursor;

    @Setup
    public void setup() throws Throwable {
        arrays = new byte[8][2 * length];
        int low = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN ? 0 : 1;
        for (int variant = 0; variant < arrays.length; variant++) {
            byte[] data = arrays[variant];
            for (int i = 0; i < length; i++) {
                data[2 * i + low] = (byte) ('a' + variant);
            }
            int prefix = (int) ENCODE.invokeExact(data, length / 2, 0, length / 2);
            if (prefix != length / 2) throw new AssertionError("Encoding prefix");
            for (int i = 0; i < prefix; i++) {
                if (data[i] != (byte) ('a' + variant)) throw new AssertionError("Encoded byte");
            }
        }
    }

    @Benchmark
    public int encode() throws Throwable {
        byte[] data = arrays[cursor++ & 7];
        // Stores stay below the UTF16 source, preserving input across calls.
        return (int) ENCODE.invokeExact(data, length / 2, 0, length / 2);
    }
}
