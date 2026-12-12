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
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(3)
@State(Scope.Thread)
public class JeandleRelatedChecks extends JeandleCheckImprovements.MarkedInput {
    @Param({"8", "256", "4096"})
    public int count;
    private int[] a;
    private int[] b;
    private int[] squareValues;
    private int[] smallA;
    private int[] smallB;
    private int cursor;
    private int leftSample;
    private int rightSample;
    private record Row(int value) {}
    private Row[] rows;

    @Setup
    public void setup() {
        trial(count);
        a = new int[3 * count + 3];
        b = new int[3 * count + 7];
        squareValues = new int[count];
        for (int i = 0; i < count; i++) squareValues[i] = 7 * i + 3;
        rows = new Row[count];
        for (int i = 0; i < count; i++) rows[i] = new Row(i);
        smallA = new int[8];
        smallB = new int[8];
        for (int i = 0; i < a.length; i++) a[i] = i * 7 + 3;
        for (int i = 0; i < b.length; i++) b[i] = i * 11 - 2;
        for (int i = 0; i < 8; i++) {
            smallA[i] = i + 1;
            smallB[i] = i - 7;
        }
        int expected = 0;
        for (int i = 0; i < count; i++) expected += ((i & 1) == 0 ? a : b)[i & 7];
        JeandleBenchmarkSupport.check(checkedCycle(a, b, count) == expected, "unequal length cycle");
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int selected(int[] a, int[] b, boolean choice, int index) {
        int al = a.length;
        int bl = b.length;
        int[] cur = choice ? a : b;
        int bound = choice ? al : bl;
        return index >= 0 && index < bound ? cur[index] : 0;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int equalCycle(int[] a, int[] b, int count) {
        if (a.length != 8 || b.length != 8 || count < 0) return 0;
        int sum = 0;
        int[] cur = a;
        for (int i = 0; i < count; i++) {
            sum += cur[i & 7];
            cur = cur == a ? b : a;
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int grouped(int[] a, int end, int scale) {
        int sum = 0;
        for (int i = 0; i < end; i++) {
            sum += a[scale * i] + a[scale * i + 1] + a[scale * i + 2];
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int groupedFallback(int[] a, int end, int scale) {
        int sum = 0;
        try {
            for (int i = 0; i < end; i++) {
                sum += a[scale * i] + a[scale * i + 1] + a[scale * i + 2];
            }
        } catch (ArrayIndexOutOfBoundsException expected) {
            sum ^= 17;
        }
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int squares(int[] a, int n) {
        if (n < 0 || n > 46340 || (long) n * n > a.length) return 0;
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i * i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int reverseGuardKernel(int[] values, int i) {
        int n = values.length;
        if (i < 0 || i >= n) return 0;
        return values[n - 1 - i];
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int multiplyHighKernel(int[] values, int bits) {
        int n = values.length;
        if (n == 0) return 0;
        int i = (int) (((long) (bits & Integer.MAX_VALUE) * n) >>> 31);
        return values[i];
    }

    @Benchmark
    public int reverseGuard() {
        // Sample both sides of the source guard for the power-of-two sizes.
        int i = (cursor++ & (2 * count - 1)) - (count >>> 1);
        return reverseGuardKernel(squareValues, i);
    }

    @Benchmark
    public int multiplyHigh() {
        return multiplyHighKernel(a, cursor++ * 0x9e3779b9);
    }

    @Benchmark
    public int nonAffineSquare() {
        return squares(squareValues, count == 8 ? 2 : count == 256 ? 16 : 64);
    }

    @Benchmark
    public int correlatedSelect() {
        int index = (cursor++ & Integer.MAX_VALUE) % a.length;
        return selected(a, b, (cursor & 1) == 0, index);
    }

    @Benchmark
    public int alternatingEqualLength() {
        return equalCycle(smallA, smallB, count);
    }

    @Benchmark
    public int unequalLengthEntryReject() {
        return equalCycle(a, b, count);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int checkedCycle(int[] a, int[] b, int count) {
        int sum = 0;
        int[] cur = a;
        for (int i = 0; i < count; i++) {
            sum += cur[i & 7];
            cur = cur == a ? b : a;
        }
        return sum;
    }

    @Benchmark
    public int unequalLengthFallback() {
        return checkedCycle(a, b, count);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int floorModLookup(int[] values, int key) {
        return values.length == 0 ? 0 : values[Math.floorMod(key, values.length)];
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void sampleLeft(int value) {
        leftSample = value;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void sampleRight(int value) {
        rightSample = value;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public void updateSelected(int[] values, int index, int length) {
        values[index] = length + (leftSample ^ rightSample);
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public int checkedPair(int[] left, int[] right, boolean first, int i, int j) {
        int[] chosen;
        int index;
        int length;
        if (first) {
            sampleLeft(left[i]);
            chosen = left;
            index = i;
            length = left.length;
        } else {
            sampleRight(right[j]);
            chosen = right;
            index = j;
            length = right.length;
        }
        updateSelected(chosen, index, length);
        return chosen[index] + length;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int validatedLookup(Row[] source, int slot) {
        Row[] copy = new Row[source.length];
        for (int i = 0; i < copy.length; ++i) {
            Row row = source[i];
            if (row == null) return -1;
            copy[i] = row;
        }
        if (slot < 0 || slot >= copy.length) return -3;
        try {
            return copy[slot].value;
        } catch (NullPointerException ex) {
            return -2;
        }
    }

    @Benchmark
    public int snapshot() {
        return validatedLookup(rows, ++cursor & (count - 1));
    }

    @Benchmark
    public int floorModIndex() {
        return floorModLookup(a, ++cursor * 0x9e3779b9);
    }

    @Benchmark
    public int pairedIndex() {
        int i = ++cursor;
        return checkedPair(a, b, (i & 1) == 0, i & 7, (i >>> 2) & 7);
    }

    @Benchmark
    public int affineGroup() {
        return grouped(a, count, 3);
    }

    @Benchmark
    public int affineGroupShort() {
        return grouped(a, 2, 3);
    }

    @Benchmark
    public int affineGroupFallback() {
        return groupedFallback(a, count + 7, 3);
    }
}
