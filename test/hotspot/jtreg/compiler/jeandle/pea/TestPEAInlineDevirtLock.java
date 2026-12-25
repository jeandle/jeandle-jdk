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
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation,
 * Inc. 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary A synchronized Holder.run is still inlined and the PEA refinement
 *          still devirtualizes its Op.apply; an escaping Holder keeps a real,
 *          balanced lock while the never-escaping one is never captured
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox
 *      compiler.jeandle.pea.PEATestUtils compiler.jeandle.pea.InlineDevirtUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.pea.TestPEAInlineDevirtLock
 */

package compiler.jeandle.pea;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

/**
 * {@code Holder.run} is {@code synchronized (this) { return op.apply(x); }}.
 * Its balanced monitors still allow the inline driver to parse and inline it,
 * and the PEA refinement then devirtualizes the {@code op.apply} call exactly
 * as in {@code TestPEAInlineDevirt}: the three {@code Op.apply} end up inlined,
 * each under its own {@code Holder.run}.
 *
 * <p>The escaping control {@code dispatchEscaping} uses an otherwise identical
 * holder whose {@code run} captures itself into a static field from inside the
 * lock and calls an observer with it. Because the receiver escapes, its lock
 * must be real: the observer, in a frame of its own, must find the holder
 * locked every time, and once the call has returned the captured holder must
 * be unlocked. The escaping holder also exposes no receiver type for
 * {@code op.apply}, so no {@code Op.apply} is inlined there. The matching
 * checks on the never-escaping {@code dispatch} (nothing captured, nothing
 * observed) hold by construction, since only {@code EscapingHolder.run} ever
 * captures or observes; they guard the premise but carry no evidence of their
 * own.
 *
 * <p>The load-bearing evidence is the escaping control (every observation
 * locked, the captured holder released afterwards) and the final IR, which
 * records the lock outcome of the two roots: {@code dispatch} contains no
 * monitorenter at all, while {@code dispatchEscaping} keeps the real lock
 * slow path of its three synchronized blocks.
 */
public class TestPEAInlineDevirtLock {
    private static final String CLASS = TestPEAInlineDevirtLock.class.getName();
    private static final int ITERATIONS = 20_000;
    private static final Method DISPATCH = dispatchMethod("dispatch");
    private static final Method DISPATCH_ESCAPING = dispatchMethod("dispatchEscaping");

    /** The holder captured by EscapingHolder.run; only the escaping variant ever sets it. */
    private static EscapingHolder escaped;
    private static int observations;
    private static int lockedObservations;

    private static WhiteBox wb;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runDriver();
            return;
        }
        if ("run".equals(args[0])) {
            runWorkload();
            return;
        }
        throw new IllegalArgumentException("unknown mode: " + args[0]);
    }

    private static void runDriver() throws Exception {
        Path dumpDir = Files.createTempDirectory("jeandle-inline-devirt-lock-");
        try {
            OutputAnalyzer output = InlineDevirtUtils.runWorkload(TestPEAInlineDevirtLock.class,
                    "-XX:CompileCommand=compileonly," + CLASS + "$EscapingHolder::run",
                    "-XX:CompileCommand=dontinline," + CLASS + "::observeLock",
                    "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dumpDir);
            output.shouldHaveExitValue(0);

            // Never-escaping: the synchronized Holder.run bodies are inlined and
            // each Op.apply is devirtualized under its own Holder.run.
            InlineDevirtUtils.assertOneCalleePerParent(output, "dispatch",
                    "Holder", "run", "apply", "Add", "Mul", "Xor");

            // Escaping control: the synchronized body is inlined as well, but the
            // escaped holder exposes no receiver type, so no Op.apply follows.
            List<String> escapingTree = InlineDevirtUtils.inlineTreeFor(output, "dispatchEscaping");
            InlineDevirtUtils.assertInlinedCount(escapingTree, "EscapingHolder", "run", 3);
            InlineDevirtUtils.assertNoneInlined(escapingTree, "dispatchEscaping",
                    "apply", "Add", "Mul", "Xor");

            output.shouldContain("LOCK-EVIDENCE: notCaptured=true observations=" + (3 * ITERATIONS)
                    + " locked=" + (3 * ITERATIONS) + " released=true");

            // The final IR shows the lock outcome: the never-escaping Holders have
            // lost their three monitors entirely (no monitorenter survives PEA and
            // nothing is lowered), while the escaping ones keep the real lock slow path.
            PEATestUtils.MethodId nonEscaping = PEATestUtils.MethodId.rootOf(DISPATCH);
            PEATestUtils.MethodId escaping = PEATestUtils.MethodId.rootOf(DISPATCH_ESCAPING);
            PEATestUtils.IRBody nonEscapingFinal = PEATestUtils.finalIR(dumpDir, nonEscaping);
            nonEscapingFinal.assertAbsent("jeandle.monitorenter");
            nonEscapingFinal.assertAbsent("complete_monitor_locking");
            PEATestUtils.finalIR(dumpDir, escaping).assertPresent("SharedRuntime_complete_monitor_locking_C");
        } finally {
            deleteTree(dumpDir);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private static void runWorkload() throws Exception {
        wb = WhiteBox.getWhiteBox();

        // Never-escaping holders first, so that the capture stays provably null.
        long sum = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            sum += dispatch(i);
        }
        Asserts.assertEquals(sum, expectedSum(ITERATIONS), "dispatch results");
        assertCompiled(DISPATCH);
        Asserts.assertNull(escaped, "the never-escaping Holder must not be captured");
        Asserts.assertEquals(observations, 0, "the never-escaping Holder is never observed");

        // Escaping control.
        long escapingSum = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            escapingSum += dispatchEscaping(i);
        }
        Asserts.assertEquals(escapingSum, expectedSum(ITERATIONS), "dispatchEscaping results");
        assertCompiled(DISPATCH_ESCAPING);
        Asserts.assertNotNull(escaped, "the escaping holder is captured");
        Asserts.assertEquals(escaped.op.getClass(), Xor.class, "the last chain's holder is captured");
        Asserts.assertEquals(observations, 3 * ITERATIONS, "one observation per escaping dispatch");
        Asserts.assertEquals(lockedObservations, observations, "the escaping holder is locked inside run");
        Asserts.assertFalse(Thread.holdsLock(escaped), "the escaping holder is unlocked after run");

        System.out.println("LOCK-EVIDENCE: notCaptured=true observations=" + observations
                + " locked=" + lockedObservations + " released=" + !Thread.holdsLock(escaped));
    }

    private static void assertCompiled(Method method) {
        Asserts.assertTrue(wb.isMethodCompiled(method), method + " must be compiled");
        Asserts.assertEquals(wb.getMethodCompilationLevel(method), 4,
                method + " must be compiled at level 4");
    }

    /** The dispatch root: three never-escaping, locked Holders. */
    static int dispatch(int x) {
        return new Holder(new Add()).run(x)
             + new Holder(new Mul()).run(x)
             + new Holder(new Xor()).run(x);
    }

    /** Control: three holders that escape from inside their lock. */
    static int dispatchEscaping(int x) {
        return new EscapingHolder(new Add()).run(x)
             + new EscapingHolder(new Mul()).run(x)
             + new EscapingHolder(new Xor()).run(x);
    }

    /** Runs in its own frame below run: captures the holder and records whether run holds its lock. */
    private static void observeLock(EscapingHolder holder) {
        escaped = holder;
        observations++;
        if (Thread.holdsLock(holder)) {
            lockedObservations++;
        }
    }

    /** The same arithmetic as the dispatch roots, spelled out independently of the Op classes. */
    static int expectedDispatch(int x) {
        return (x + 1) + (x * 3) + (x ^ 0x55);
    }

    private static long expectedSum(int iterations) {
        long sum = 0;
        for (int i = 0; i < iterations; i++) {
            sum += expectedDispatch(i);
        }
        return sum;
    }

    private static Method dispatchMethod(String name) {
        try {
            return TestPEAInlineDevirtLock.class.getDeclaredMethod(name, int.class);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    interface Op {
        int apply(int x);
    }

    private static final class Add implements Op {
        public int apply(int x) {
            return x + 1;
        }
    }

    private static final class Mul implements Op {
        public int apply(int x) {
            return x * 3;
        }
    }

    private static final class Xor implements Op {
        public int apply(int x) {
            return x ^ 0x55;
        }
    }

    private static final class Holder {
        final Op op;

        Holder(Op op) {
            this.op = op;
        }

        int run(int x) {
            synchronized (this) {
                return op.apply(x);
            }
        }
    }

    /** Control receiver: captures itself inside the lock, so it escapes and its lock stays real. */
    private static final class EscapingHolder {
        final Op op;

        EscapingHolder(Op op) {
            this.op = op;
        }

        int run(int x) {
            synchronized (this) {
                observeLock(this);
                return op.apply(x);
            }
        }
    }
}
