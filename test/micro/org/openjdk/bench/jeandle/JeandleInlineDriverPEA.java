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
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */
package org.openjdk.bench.jeandle;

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

/**
 * Interface dispatch whose receiver is stored into a freshly allocated holder
 * right before the call. Every dispatching benchmark shares one
 * {@code Holder.run}, so its {@code Op.apply} call site carries a 3-morphic
 * profile wherever three operations are dispatched and receiver profiling
 * alone cannot resolve it: the stored receiver is exposed only by partial
 * escape analysis feeding devirtualization between inline rounds.
 * {@code dispatchStraight} is the common shape, {@code dispatchOpaque} adds
 * an opaque call between construction and dispatch, and
 * {@code dispatchEscaping} publishes the holders so they cannot be
 * scalar-replaced (control). {@code dispatchSingleOpaque} is a plain control:
 * {@code Holder.run} only ever sees an {@code Add} there, so both
 * configurations inline {@code Add.apply}, through PEA and CHA at the default
 * rounds and through the monomorphic profile (leaving an exact-class guard)
 * at {@code -jeandle-inline-pea-rounds=0}, and the two are expected to be
 * within noise. {@code dispatchTwoHop} reaches a second holder only
 * through the first dispatch target. Each chain resolves as a PEA hop in the
 * first refinement round (virtualizing the {@code Holder} exposes the
 * {@code Op} stored in it), a profile hop (the {@code inner.apply} site
 * inside that {@code Op} is monomorphic on {@code Inner}) and a PEA hop in
 * the second round (virtualizing the {@code Inner} exposes the {@code Op} it
 * was built with). {@code Add}, {@code Mul} and {@code Xor} carry a
 * {@code final Op inner} field, null in the single-hop shapes, so the
 * single-hop shapes share the two-hop layout.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 5)
@Measurement(iterations = 5)
@Fork(3)
@State(Scope.Benchmark)
public class JeandleInlineDriverPEA {
    @Param({"3"})
    public int x;

    interface Op {
        int apply(int x);
    }

    // The optional chained operation is used by dispatchTwoHop only. It is
    // typed as Op so that a non-null chain is an unresolved interface call
    // until the chain holder is exposed. Add, Mul and Xor all carry it, null
    // in the single-hop shapes, so those shapes share the two-hop layout.
    private static final class Add implements Op {
        final Op inner;
        Add() { this(null); }
        Add(Op inner) { this.inner = inner; }
        public int apply(int x) { return inner == null ? x + 1 : inner.apply(x + 1); }
    }

    private static final class Mul implements Op {
        final Op inner;
        Mul() { this(null); }
        Mul(Op inner) { this.inner = inner; }
        public int apply(int x) { return inner == null ? x * 3 : inner.apply(x * 3); }
    }

    private static final class Xor implements Op {
        final Op inner;
        Xor() { this(null); }
        Xor(Op inner) { this.inner = inner; }
        public int apply(int x) { return inner == null ? x ^ 0x55 : inner.apply(x ^ 0x55); }
    }

    private static final class Inner implements Op {
        final Op op;
        Inner(Op op) { this.op = op; }
        public int apply(int x) { return op.apply(x); }
    }

    private static final class Holder {
        final Op op;
        Holder(Op op) { this.op = op; }
        int run(int x) { return op.apply(x); }
    }

    // Holders stored here escape and cannot be scalar-replaced.
    private static Holder escape;

    // Kept a real call between construction and dispatch by
    // @CompilerControl(DONT_INLINE), which JMH hands to the forked VM as a
    // dontinline CompileCommand.
    @CompilerControl(CompilerControl.Mode.DONT_INLINE)
    private static int opaque(int x) { return x; }

    @Setup
    public void setup() {
        JeandleBenchmarkSupport.requireJavaBlackhole();
    }

    @Benchmark
    public int dispatchStraight() {
        Holder h1 = new Holder(new Add());
        int r = h1.run(x);

        Holder h2 = new Holder(new Mul());
        r += h2.run(x);

        Holder h3 = new Holder(new Xor());
        r += h3.run(x);
        return r;
    }

    @Benchmark
    public int dispatchOpaque() {
        Holder h1 = new Holder(new Add());
        opaque(x);
        int r = h1.run(x);

        Holder h2 = new Holder(new Mul());
        opaque(x);
        r += h2.run(x);

        Holder h3 = new Holder(new Xor());
        opaque(x);
        r += h3.run(x);
        return r;
    }

    @Benchmark
    public int dispatchSingleOpaque() {
        Holder h = new Holder(new Add());
        opaque(x);
        return h.run(x);
    }

    @Benchmark
    public int dispatchEscaping() {
        Holder h1 = new Holder(new Add());
        escape = h1;
        opaque(x);
        int r = h1.run(x);

        Holder h2 = new Holder(new Mul());
        escape = h2;
        opaque(x);
        r += h2.run(x);

        Holder h3 = new Holder(new Xor());
        escape = h3;
        opaque(x);
        r += h3.run(x);
        return r;
    }

    @Benchmark
    public int dispatchTwoHop() {
        Holder h1 = new Holder(new Add(new Inner(new Mul())));
        opaque(x);
        int r = h1.run(x);

        Holder h2 = new Holder(new Mul(new Inner(new Xor())));
        opaque(x);
        r += h2.run(x);

        Holder h3 = new Holder(new Xor(new Inner(new Add())));
        opaque(x);
        r += h3.run(x);
        return r;
    }
}
