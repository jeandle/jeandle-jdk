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
@Fork(5)
public class JeandleLoopCheckAnchors {
    static class Node {
        Node next;
        boolean use;
        Node(Node next, boolean use) {
            this.next = next;
            this.use = use;
        }
    }

    @State(Scope.Thread)
    public static class Input extends JeandleCheckImprovements.MarkedInput {
        @Param({"0", "1", "8", "64", "4096"})
        public int trips;

        int[] values;
        Node used;
        Node unused;
        int sequence;

        @Setup
        public void setup() {
            trial(trips);
            values = new int[Math.max(1, trips)];
            for (int i = 0; i < values.length; i++) values[i] = 7 * i + 3;
            for (int i = 0; i < trips; i++) {
                used = new Node(used, true);
                unused = new Node(unused, false);
            }
        }
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int forwardKernel(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i];
        return sum;
    }

    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    public static int walkKernel(Node node, int[] a, int index) {
        int sum = 0;
        while (node != null) {
            if (node.use) sum += a[index];
            node = node.next;
        }
        return sum;
    }

    @Benchmark
    public int forwardN(Input input) {
        return forwardKernel(input.values, input.trips);
    }

    @Benchmark
    public int conditionalWalk(Input input) {
        return walkKernel(input.used, input.values, 0);
    }

    @Benchmark
    public int unusedNullWalk(Input input) {
        return walkKernel(input.unused, null, -1);
    }

    @Benchmark
    public int occasionalBoundsFailure(Input input) {
        int end = (input.sequence++ & 63) == 0
                ? input.values.length + 1 : input.trips;
        try {
            return forwardKernel(input.values, end);
        } catch (ArrayIndexOutOfBoundsException expected) {
            return -1;
        }
    }
}
