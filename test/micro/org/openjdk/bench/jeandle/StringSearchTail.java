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

import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Long patterns with few legal starts, around the 64 KiB failure budget. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class StringSearchTail {
    @Param({"LL", "UU"})
    public String encoding;
    @Param({"-1", "0", "1"})
    public int lengthDelta;
    @Param({"1", "2", "5", "6", "7", "17", "33", "34", "65", "66", "513"})
    public int starts;
    @Param({"EARLY_MISS", "LATE_MISS", "SOURCE_MISS", "LAST"})
    public String outcome;

    private String text;
    private String pattern;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        boolean utf16 = encoding.equals("UU");
        int length = (utf16 ? 32768 : 65536) + lengthDelta;
        char base = utf16 ? '\u1261' : 'a';
        // Interpreted searches can take longer than a warmup iteration for
        // repetitive UTF-16 text. Warm the same call site with shorter inputs.
        String unit = String.valueOf(base);
        text = unit.repeat(258);
        pattern = unit.repeat(254) + "b" + unit;
        for (int i = 0; i < 2000; i++) {
            if (search() != -1) {
                throw new AssertionError("Unexpected warmup result");
            }
        }

        char[] source = new char[length + starts - 1];
        char[] target = new char[length];
        Arrays.fill(source, base);
        Arrays.fill(target, base);
        if (outcome.equals("SOURCE_MISS")) {
            source[length - 1] = 'b';
        } else {
            target[outcome.equals("EARLY_MISS") ? 2 : length - 2] = 'b';
        }
        int expected = -1;
        if (outcome.equals("LAST")) {
            expected = starts - 1;
            System.arraycopy(target, 0, source, expected, length);
        }
        text = new String(source);
        pattern = new String(target);
        if (search() != expected) {
            throw new AssertionError("Unexpected search result");
        }
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int search() {
        return text.indexOf(pattern, 0);
    }
}
