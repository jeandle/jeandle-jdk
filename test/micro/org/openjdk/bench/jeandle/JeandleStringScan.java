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

import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Thread)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleStringScan {
    @Param({"32", "1023", "1024", "1025", "4093", "4096", "8192"})
    public int size;

    private String latin;
    private String utf16;
    private String utf16Hit;
    private String latinHit;
    private String pattern;
    private int start;
    private int needle;

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
        start = 3;
        needle = 'z';
        latin = "zza" + "a".repeat(size);
        utf16 = "zza" + "\u0100".repeat(size);
        pattern = "request-id=";
        latinHit = latin.substring(0, latin.length() - pattern.length()) + pattern;
        utf16Hit = utf16.substring(0, utf16.length() - 1) + "z";
        JeandleBenchmarkSupport.check(utf16Tail() == start + size - 1, "UTF16 tail");
        JeandleBenchmarkSupport.check(latinSubstringTail() == start + size - pattern.length(), "Latin1 tail");
        JeandleBenchmarkSupport.check(latinSubstringMiss() == -1, "Latin1 miss");
        JeandleBenchmarkSupport.check(latinMiss() == -1 && utf16Miss() == -1, "nonzero start");
        JeandleBenchmarkSupport.check(latinMissConstantStart() == -1, "constant start");
        JeandleBenchmarkSupport.check(latinEarly() == 0 && utf16Early() == 0, "first match");
    }

    @Benchmark
    public int latinMiss() {
        return latin.indexOf(needle, start);
    }

    @Benchmark
    public int latinMissConstantStart() {
        return latin.indexOf(needle, 3);
    }

    @Benchmark
    public int utf16Miss() {
        return utf16.indexOf(needle, start);
    }

    @Benchmark
    public int utf16Tail() {
        return utf16Hit.indexOf(needle, start);
    }

    @Benchmark
    public int latinSubstringTail() {
        return latinHit.indexOf(pattern, start);
    }

    @Benchmark
    public int latinSubstringMiss() {
        return latin.indexOf(pattern, start);
    }

    @Benchmark
    public int latinEarly() {
        return latin.indexOf(needle);
    }

    @Benchmark
    public int utf16Early() {
        return utf16.indexOf(needle);
    }
}
