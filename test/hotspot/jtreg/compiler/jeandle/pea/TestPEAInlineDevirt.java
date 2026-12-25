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
 * @summary The inline driver's PEA refinement devirtualizes and inlines a
 *          polymorphic Op.apply whose receiver is a field of a freshly
 *          allocated, never-escaping Holder
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.InlineDevirtUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.pea.TestPEAInlineDevirt
 */

package compiler.jeandle.pea;

import java.lang.reflect.Method;
import java.util.List;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.whitebox.WhiteBox;

/**
 * {@code dispatch} chains three {@code new Holder(new Op()).run(x)} calls.
 * Once {@code Holder.run} is inlined, its {@code op.apply(x)} call site sees
 * three receivers (Add, Mul, Xor), so neither CHA nor the receiver profile
 * selects a target. Only the inline driver's PEA refinement, which finds that
 * every Holder and Op never escapes and forwards the {@code op} field to the
 * value stored by the constructor, exposes the exact receiver type of each
 * call site and lets its {@code Op.apply} be inlined.
 *
 * <p>The driver runs the same workload in three VMs:
 * <ul>
 *   <li>default: all three {@code Op.apply} are inlined, each directly under
 *       its own {@code Holder.run};</li>
 *   <li>{@code -jeandle-inline-pea-rounds=0}: the refinement is disabled. The
 *       {@code Holder.run} bodies are still inlined, but no {@code Op.apply}
 *       is. This is the control that proves the first run exercises the
 *       refinement;</li>
 *   <li>{@code -XX:-Inline -XX:+InlineAccessors}: the accessors-only policy
 *       inlines neither {@code Holder.run} nor any {@code Op.apply}.</li>
 * </ul>
 */
public class TestPEAInlineDevirt {
    private static final int ITERATIONS = 20_000;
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
        // Default: the refinement devirtualizes all three Op.apply call sites.
        OutputAnalyzer inlined = InlineDevirtUtils.runWorkload(TestPEAInlineDevirt.class);
        inlined.shouldHaveExitValue(0);
        InlineDevirtUtils.assertOneCalleePerParent(inlined, "dispatch",
                "Holder", "run", "apply", "Add", "Mul", "Xor");

        // Control: without the refinement the same Holder.run bodies are
        // inlined, but no Op.apply is.
        OutputAnalyzer control = InlineDevirtUtils.runWorkload(TestPEAInlineDevirt.class,
                "-XX:JeandleLLVMOptions=-jeandle-inline-pea-rounds=0");
        control.shouldHaveExitValue(0);
        List<String> controlTree = InlineDevirtUtils.assertNoneInlined(control, "dispatch",
                "apply", "Add", "Mul", "Xor");
        InlineDevirtUtils.assertInlinedCount(controlTree, "Holder", "run", 3);

        // Accessors-only policy: only accessors may inline, so neither the
        // Holder.run bodies nor any Op.apply reach the compiled code.
        OutputAnalyzer accessors = InlineDevirtUtils.runWorkload(TestPEAInlineDevirt.class,
                "-XX:-Inline", "-XX:+InlineAccessors");
        accessors.shouldHaveExitValue(0);
        List<String> accessorsTree = InlineDevirtUtils.assertNoneInlined(accessors, "dispatch",
                "apply", "Add", "Mul", "Xor");
        InlineDevirtUtils.assertInlinedCount(accessorsTree, "Holder", "run", 0);
        InlineDevirtUtils.assertOnlyAccessorsInlined(accessorsTree);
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

    /** The dispatch root. Keep the three chains sequential and identical in shape. */
    static int dispatch(int x) {
        return new Holder(new Add()).run(x)
             + new Holder(new Mul()).run(x)
             + new Holder(new Xor()).run(x);
    }

    /** The same arithmetic as {@link #dispatch}, spelled out independently of the Op classes. */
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

    private static Method dispatchMethod() {
        try {
            return TestPEAInlineDevirt.class.getDeclaredMethod("dispatch", int.class);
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
            return op.apply(x);
        }
    }
}
