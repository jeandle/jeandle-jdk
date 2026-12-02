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
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** Short UTF16 byte encoding with runtime source and destination offsets. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 10, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 3, jvmArgsAppend = {
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED"})
@State(Scope.Thread)
public class JeandleCharacterEncodingBoundaries {
    private static final MethodHandle ENCODE = StringIntrinsicBridge.find("encodeByteISO", int.class,
            byte[].class, int.class, byte[].class, int.class, int.class);

    @Param({"1", "2", "4", "7", "8", "9", "16"}) public int length;
    @Param({"0", "3"}) public int offset;
    @Param({"CLEAN", "LAST"}) public String failure;
    private byte[][] sources;
    private byte[] destination;
    private int cursor;

    @Setup
    public void setup() {
        sources = new byte[8][2 * (offset + length)];
        destination = new byte[offset + length];
        boolean little = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        for (int variant = 0; variant < sources.length; variant++) {
            for (int i = 0; i < length; i++) {
                int value = failure.equals("LAST") && i == length - 1 ? 0x100 : 'a' + variant;
                int index = 2 * (offset + i);
                sources[variant][index] = (byte) (value >>> (little ? 0 : 8));
                sources[variant][index + 1] = (byte) (value >>> (little ? 8 : 0));
            }
        }
    }

    @Benchmark
    public int encodeBytes() throws Throwable {
        return (int) ENCODE.invokeExact(sources[cursor++ & 7], offset, destination, offset, length);
    }
}
