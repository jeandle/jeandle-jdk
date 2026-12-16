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
import org.openjdk.bench.jeandle.JeandleCheckImprovements.MarkedInput;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
public class JeandleBatchScans {
    @State(Scope.Thread)
    public static class ScanInput extends MarkedInput {
        @Param({"16", "1001", "16384"})
        public int size;

        @Param({"first", "middle", "last", "miss", "mixed"})
        public String position;

        int[][] arrays;
        int mask;
        int sequence;

        @Setup
        public void setup() {
            trial(size);
            int[] hits = switch (position) {
                case "first" -> new int[]{0};
                case "middle" -> new int[]{size / 2};
                case "last" -> new int[]{size - 1};
                case "miss" -> new int[]{size};
                case "mixed" -> new int[]{size, 0, size - 1, size / 2};
                default -> throw new IllegalArgumentException(position);
            };
            arrays = new int[hits.length][size];
            mask = hits.length - 1;
            for (int j = 0; j < hits.length; j++) {
                int sum = 0;
                for (int i = 0; i < size; i++) {
                    arrays[j][i] = i == hits[j] ? -1 : i + 1;
                    if (i < hits[j]) {
                        sum += i + 1;
                    }
                }
                JeandleBenchmarkSupport.check(scan(arrays[j], size) == sum, "scan");
            }
        }
    }

    @State(Scope.Thread)
    public static class LimitInput extends MarkedInput {
        @Param({"16", "1001", "16384"})
        public int size;

        int[] values;
        int limit;

        @Setup
        public void setup() {
            trial(size);
            limit = size;
            values = new int[size];
            int sum = 0;
            int strided = 0;
            for (int i = 0; i < size; i++) {
                values[i] = i + 1;
                sum += values[i];
                if (i % 3 == 0) {
                    strided += values[i];
                }
            }
            JeandleBenchmarkSupport.check(fieldLimit(this) == sum, "field limit");
            JeandleBenchmarkSupport.check(stride(values, limit) == strided, "fixed stride");
        }
    }

    @State(Scope.Thread)
    public static class RowInput extends MarkedInput {
        @Param({"16", "64", "1001"})
        public int width;

        int[][] rows;

        @Setup
        public void setup() {
            rows = new int[16][];
            trial(rows.length * width);
            int sum = 0;
            for (int i = 0; i < rows.length; i++) {
                rows[i] = new int[width + (i & 3)];
                for (int j = 0; j < width; j++) {
                    rows[i][j] = i + j;
                    sum += rows[i][j];
                }
            }
            JeandleBenchmarkSupport.check(sumRows(rows, rows.length, width) == sum, "rows");
        }
    }

    static class Cell {
        int value;

        Cell(int value) {
            this.value = value;
        }
    }

    @State(Scope.Thread)
    public static class ReferenceInput extends MarkedInput {
        @Param({"16", "16384"})
        public int size;

        Cell[] values;

        @Setup
        public void setup() {
            trial(size);
            values = new Cell[size];
            int expected = 0;
            for (int i = 0; i < size; i++) {
                values[i] = new Cell(i + 1);
                expected += i + 1;
            }
            JeandleBenchmarkSupport.check(readFields(values) == expected, "reference fields");
        }
    }

    // A cold null check in the body should keep the normal unroll policy.
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int readFields(Cell[] values) {
        int sum = 0;
        for (int i = 0; i < values.length; i++) {
            sum += values[i].value;
        }
        return sum;
    }

    @Benchmark
    public int referenceArray(ReferenceInput input) {
        return readFields(input.values);
    }

    interface Left {}
    interface Right {}
    static class Both implements Left, Right {}
    static class Other implements Left, Right {}

    @State(Scope.Thread)
    public static class CastInput extends MarkedInput {
        @Param({"mono", "nullable", "poly"})
        public String profile;

        Object[] values;

        @Setup
        public void setup() {
            values = new Object[64];
            trial(values.length);
            Object first = new Both();
            Object second = new Both();
            Object other = new Other();
            int expected = 0;
            for (int i = 0; i < values.length; i++) {
                values[i] = (i & 2) == 0 ? first : second;
                if ((i & 7) == 0) {
                    if (profile.equals("nullable")) {
                        values[i] = null;
                    } else if (profile.equals("poly")) {
                        values[i] = other;
                    }
                }
                if (i > 0) {
                    expected += values[i - 1] == values[i] ? 3 : 7;
                }
            }
            JeandleBenchmarkSupport.check(comparePairs(values) == expected, "interface casts");
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int comparePairs(Object[] values) {
        int sum = 0;
        for (int i = 0; i < values.length - 1; i++) {
            sum += (Left) values[i] == (Right) values[i + 1] ? 3 : 7;
        }
        return sum;
    }

    @Benchmark
    public int interfaceCasts(CastInput input) {
        return comparePairs(input.values);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int scan(int[] values, int limit) {
        int sum = 0;
        for (int i = 0; i < limit; i++) {
            if (values[i] == -1) {
                break;
            }
            sum += values[i];
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int fieldLimit(LimitInput input) {
        int sum = 0;
        for (int i = 0; i < input.limit; i++) {
            sum += input.values[i];
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int stride(int[] values, int limit) {
        int sum = 0;
        for (int i = 0; i < limit; i += 3) {
            sum += values[i];
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    static int sumRows(int[][] rows, int count, int width) {
        int sum = 0;
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < width; j++) {
                sum += rows[i][j];
            }
        }
        return sum;
    }

    @Benchmark
    public int earlyExit(ScanInput input) {
        return scan(input.arrays[input.sequence++ & input.mask], input.size);
    }

    @Benchmark
    public int reloadedLimit(LimitInput input) {
        return fieldLimit(input);
    }

    @Benchmark
    public int fixedStride(LimitInput input) {
        return stride(input.values, input.limit);
    }

    @Benchmark
    public int jagged(RowInput input) {
        return sumRows(input.rows, input.rows.length, input.width);
    }
}
