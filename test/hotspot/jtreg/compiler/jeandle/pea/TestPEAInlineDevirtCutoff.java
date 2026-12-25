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
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary The inline driver re-asks the JVM after its PEA refinement shrank the
 *          root, so a hot callee refused by the node-count inlining cutoff in an
 *          earlier round is inlined once the eliminated allocations make room
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.InlineDevirtUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.pea.TestPEAInlineDevirtCutoff
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.List;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

/**
 * {@code dispatch} holds {@value #CHAINS} {@code new Holder(new Add()).run(x)}
 * chains followed by one call to {@code extra}. With a small
 * {@code -XX:JeandleNodeCountInliningCutoff} the first inline round inlines
 * chain bodies until the root exceeds the cutoff; the JVM then refuses
 * {@code extra} (and the chain bodies still pending) with the node-count
 * cutoff. The inlined chain bodies bring Holder and Add allocations that never
 * escape; once the inline round and devirtualization are idle, the driver's
 * PEA refinement eliminates them and the IR shrinks well below the cutoff. The
 * driver loops back to another inline round, asks the JVM again, and the
 * pending bodies and {@code extra} are inlined. Inline failures stay recorded,
 * so the final tree shows {@code extra} both refused by the cutoff and inlined
 * at the same call site.
 *
 * <p>With {@code -jeandle-inline-pea-rounds=0} the IR never shrinks and
 * {@code extra} stays refused, which is the control that makes the first run
 * non-vacuous.
 */
public class TestPEAInlineDevirtCutoff {
    private static final int CHAINS = 60;
    private static final int ITERATIONS = 20_000;
    /**
     * Tuned for {@value #CHAINS} chains. Measured on the fastdebug JDK, every
     * cutoff from 2500 to 6000 refuses {@code extra} in the first round and
     * inlines it after the refinement; below 2500 the refined root still exceeds
     * the cutoff and {@code extra} stays refused, above 6000 it is inlined in
     * the first round without a refusal.
     */
    private static final int NODE_COUNT_CUTOFF = 4_000;
    private static final Method DISPATCH = dispatchMethod();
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
        String cutoff = "-XX:JeandleNodeCountInliningCutoff=" + NODE_COUNT_CUTOFF;
        String testClass = TestPEAInlineDevirtCutoff.class.getSimpleName();

        // Default: extra is refused by the cutoff in an early round and inlined
        // after the PEA refinement made room; every chain is fully inlined too.
        OutputAnalyzer relaxed = InlineDevirtUtils.runWorkload(TestPEAInlineDevirtCutoff.class, cutoff);
        relaxed.shouldHaveExitValue(0);
        List<String> tree = InlineDevirtUtils.inlineTreeFor(relaxed, "dispatch");
        InlineDevirtUtils.assertRefusedByCutoffThenInlined(tree, testClass, "extra");
        InlineDevirtUtils.assertInlinedCount(tree, "Holder", "run", CHAINS);
        InlineDevirtUtils.assertInlinedCount(tree, "Add", "apply", CHAINS);

        // Control: without the refinement the IR never shrinks and extra stays refused.
        OutputAnalyzer control = InlineDevirtUtils.runWorkload(TestPEAInlineDevirtCutoff.class, cutoff,
                "-XX:JeandleLLVMOptions=-jeandle-inline-pea-rounds=0");
        control.shouldHaveExitValue(0);
        List<String> controlTree = InlineDevirtUtils.assertNoneInlined(control, "dispatch", "extra", testClass);
        Asserts.assertEquals(InlineDevirtUtils.countFailed(controlTree, testClass, "extra",
                "node count inlining cutoff"), 1, "the control must still refuse extra by the cutoff\n"
                + InlineDevirtUtils.formatTree(controlTree));
    }

    private static void runWorkload() throws Exception {
        wb = WhiteBox.getWhiteBox();
        long sum = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            sum += dispatch(i);
        }
        Asserts.assertEquals(sum, expectedSum(ITERATIONS), "dispatch results");
        Asserts.assertTrue(wb.isMethodCompiled(DISPATCH), "dispatch must be compiled");
        Asserts.assertEquals(wb.getMethodCompilationLevel(DISPATCH), 4,
                "dispatch must be compiled at level 4");
    }

    /** The dispatch root: many never-escaping chains, then one plain hot callee. */
    static int dispatch(int x) {
        int r = 0;
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += new Holder(new Add()).run(x);
        r += extra(x);
        return r;
    }

    /** A hot, ordinary callee: larger than a trivial method, small enough to inline. */
    static int extra(int x) {
        int y = x * 7 + 3;
        return (y ^ (x >>> 1)) + y;
    }

    /** The same arithmetic as {@link #dispatch}, spelled out independently of the Op classes. */
    static int expectedDispatch(int x) {
        int y = x * 7 + 3;
        return CHAINS * (x + 1) + (y ^ (x >>> 1)) + y;
    }

    private static long expectedSum(int iterations) {
        long sum = 0;
        for (int i = 0; i < iterations; i++) {
            sum += expectedDispatch(i);
        }
        return sum;
    }

    private static Method dispatchMethod() {
        try {
            return TestPEAInlineDevirtCutoff.class.getDeclaredMethod("dispatch", int.class);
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

    private static final class Holder {
        final Op op;

        Holder(Op op) {
            this.op = op;
        }

        int run(int x) {
            return op.apply(x);
        }
    }
}
