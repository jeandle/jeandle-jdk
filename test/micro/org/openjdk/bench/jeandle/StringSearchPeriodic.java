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

import java.util.Random;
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

/** Periodic patterns in random text with occasional matching first pairs. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class StringSearchPeriodic {
    @Param({"LL", "UU", "UL"})
    public String encoding;
    @Param({"256", "257", "1024", "8192"})
    public int length;

    private String text;
    private String pattern;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        char base = encoding.equals("UU") ? '\u1261' : 'a';
        String unit = String.valueOf(base);
        String prefix = encoding.equals("UL") ? "\u1261" : "";
        text = prefix + (unit.repeat(5) + "b").repeat(8);
        pattern = unit.repeat(3) + "b";
        for (int i = 0; i < 15000; i++) {
            if (search() != prefix.length() + 2) {
                throw new AssertionError("Unexpected warmup result");
            }
        }

        Random random = new Random(25);
        char[] source = new char[1 << 22];
        for (int i = 0; i < source.length; i++) {
            source[i] = (char) (base + random.nextInt(26));
        }
        if (encoding.equals("UL")) source[0] = '\u1261';
        text = new String(source);
        pattern = unit.repeat(length);
        if (search() != -1) {
            throw new AssertionError("Unexpected match");
        }
    }

    @Benchmark
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int search() {
        return text.indexOf(pattern, 0);
    }
}
