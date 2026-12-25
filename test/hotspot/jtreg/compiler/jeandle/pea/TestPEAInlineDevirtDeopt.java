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
 * @summary Deoptimizing inside an Op.apply that the inline driver devirtualized
 *          through PEA reconstructs the virtual Holder and Op with their
 *          identity and state intact
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox
 *      compiler.jeandle.pea.PEATestUtils compiler.jeandle.pea.InlineDevirtUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.pea.TestPEAInlineDevirtDeopt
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
 * Same dispatch shape as {@code TestPEAInlineDevirt}, except that the first
 * Holder and its Add are kept live past the dispatch and {@code Add.apply}
 * calls a deopt helper for one chosen argument. In the compiled code both
 * objects are scalar-replaced, so deoptimizing the compiled {@code dispatch}
 * frame from inside the inlined {@code Add.apply} must materialize one Add
 * inside one Holder, with the field state written before the deopt, and the
 * interpreted continuation must produce the same result as before. The final
 * IR of {@code dispatch} records no allocation, which pins the
 * scalar-replacement premise.
 *
 * <p>The deopt helper is reached through physical frames
 * {@code [WhiteBox, deoptimizeActiveFrameImpl, deoptimizeActiveFrame,
 * requestDeopt, ...dispatch]}, where "..." holds every frame between the
 * helper and {@code dispatch} that was not inlined. The workload therefore
 * takes the expected helper-relative depth of {@code dispatch} as its
 * argument: with {@code Holder.run} and {@code Add.apply} inlined the
 * compiled frame is at depth 2; in the {@code -jeandle-inline-pea-rounds=0}
 * control {@code Add.apply} is a frame of its own, so it is at depth 3. A
 * wrong depth fails {@code deoptimizeActiveFrame}, so the deopt evidence is
 * also a physical confirmation of the inline tree.
 */
public class TestPEAInlineDevirtDeopt {
    private static final String CLASS = TestPEAInlineDevirtDeopt.class.getName();
    private static final int ITERATIONS = 20_000;
    private static final int WARMUP_RANGE = 1_000;
    /** {@code Add.apply} calls the deopt helper for this x once it is armed. */
    private static final int DEOPT_X = 4_096;
    /** A warm-up value, so the call to the helper is profiled as taken and survives compilation. */
    private static final int WARMUP_TRIGGER_X = 7;
    private static final Method DISPATCH = dispatchMethod();

    private static WhiteBox wb;
    private static int triggerX = WARMUP_TRIGGER_X;
    private static boolean armed;
    private static int deopts;
    private static int deoptFrameDepth;
    private static PEATestUtils.ActiveFrameDeoptEvidence evidence;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            runDriver();
            return;
        }
        if ("run".equals(args[0])) {
            runWorkload(Integer.parseInt(args[1]));
            return;
        }
        throw new IllegalArgumentException("unknown mode: " + args[0]);
    }

    private static void runDriver() throws Exception {
        String dontInlineHelper = "-XX:CompileCommand=dontinline," + CLASS + "::requestDeopt";
        Path dumpDir = Files.createTempDirectory("jeandle-inline-devirt-deopt-");
        try {
            // Default: Holder.run and Add.apply are inlined into dispatch.
            OutputAnalyzer inlined = InlineDevirtUtils.runWorkload(TestPEAInlineDevirtDeopt.class,
                    List.of(dontInlineHelper, "-XX:+JeandleDumpIR",
                            "-XX:JeandleDumpDirectory=" + dumpDir),
                    List.of("2"));
            inlined.shouldHaveExitValue(0);
            inlined.shouldContain("DEOPT-EVIDENCE: frameDeoptimized=true marked=1 "
                    + "level=4 depth=2 deopts=1");
            InlineDevirtUtils.assertOneCalleePerParent(inlined, "dispatch",
                    "Holder", "run", "apply", "Add", "Mul", "Xor");

            // The final IR pins the premise of the deopt: no allocation survives
            // in dispatch, so the Add and its Holder are virtual objects that
            // the deopt has to reconstruct rather than heap objects it could
            // simply keep.
            PEATestUtils.finalIR(dumpDir, PEATestUtils.MethodId.rootOf(DISPATCH))
                    .assertAbsent("jeandle.new_instance");

            // Control: without the refinement Add.apply is a frame of its own.
            OutputAnalyzer control = InlineDevirtUtils.runWorkload(TestPEAInlineDevirtDeopt.class,
                    List.of(dontInlineHelper,
                            "-XX:JeandleLLVMOptions=-jeandle-inline-pea-rounds=0"),
                    List.of("3"));
            control.shouldHaveExitValue(0);
            control.shouldContain("DEOPT-EVIDENCE: frameDeoptimized=true marked=1 "
                    + "level=4 depth=3 deopts=1");
            List<String> controlTree = InlineDevirtUtils.assertNoneInlined(control, "dispatch",
                    "apply", "Add", "Mul", "Xor");
            InlineDevirtUtils.assertInlinedCount(controlTree, "Holder", "run", 3);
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

    private static void runWorkload(int expectedFrameDepth) throws Exception {
        wb = WhiteBox.getWhiteBox();
        deoptFrameDepth = expectedFrameDepth;
        long sum = 0;
        for (int i = 0; i < ITERATIONS; i++) {
            sum += dispatch(i % WARMUP_RANGE);
        }
        Asserts.assertEquals(sum, expectedWarmupSum(ITERATIONS), "warm-up results");
        PEATestUtils.enqueueAndAwaitLevel4(DISPATCH);

        triggerX = DEOPT_X;
        armed = true;
        int result = dispatch(DEOPT_X);
        Asserts.assertEquals(result, expectedDispatch(DEOPT_X), "result across the deoptimization");
        Asserts.assertEquals(deopts, 1, "exactly one active-frame deoptimization");
        Asserts.assertNotNull(evidence, "deopt evidence");
        Asserts.assertTrue(evidence.frameDeoptimized(), "the dispatch frame was deoptimized");
        Asserts.assertEquals(evidence.markedNMethods(), 1, "exactly one marked nmethod");
        Asserts.assertEquals(evidence.compilationLevel(), 4, "the marked nmethod was level 4");
        Asserts.assertEquals(evidence.frameDepth(), expectedFrameDepth, "evidence depth");
        Asserts.assertSame(evidence.target().method(), DISPATCH, "the marked nmethod was dispatch");
        Asserts.assertFalse(wb.isMethodCompiled(DISPATCH), "the deoptimized nmethod is invalidated");

        // The interpreted continuation of the deoptimized frame already produced
        // the right result; a fresh call must keep doing so, without deoptimizing again.
        Asserts.assertEquals(dispatch(DEOPT_X), expectedDispatch(DEOPT_X), "result after the deoptimization");
        Asserts.assertEquals(deopts, 1, "no further deoptimization");
        System.out.println("DEOPT-EVIDENCE: frameDeoptimized=" + evidence.frameDeoptimized()
                + " marked=" + evidence.markedNMethods()
                + " level=" + evidence.compilationLevel()
                + " depth=" + evidence.frameDepth()
                + " deopts=" + deopts);
    }

    /**
     * The dispatch root. The first Holder and its Add stay live past their
     * dispatch, so the compiled frame keeps both as virtual objects across the
     * deopt point and the checks below observe the reconstructed objects.
     */
    static int dispatch(int x) {
        Op op = new Add();
        Holder h = new Holder(op);
        int r = h.run(x);
        r += new Holder(new Mul()).run(x);
        r += new Holder(new Xor()).run(x);
        if (h.op != op || h.getClass() != Holder.class || op.getClass() != Add.class
                || ((Add) op).lastX != x) {
            return -1;
        }
        return r;
    }

    /** Called from {@code Add.apply}; {@code -XX:CompileCommand=dontinline} keeps it a frame of its own. */
    private static void requestDeopt() {
        if (!armed) {
            return;
        }
        armed = false;
        deopts++;
        evidence = PEATestUtils.deoptimizeActiveFrame(DISPATCH, deoptFrameDepth);
    }

    /** The same arithmetic as {@link #dispatch}, spelled out independently of the Op classes. */
    static int expectedDispatch(int x) {
        return (x + 1) + (x * 3) + (x ^ 0x55);
    }

    private static long expectedWarmupSum(int iterations) {
        long sum = 0;
        for (int i = 0; i < iterations; i++) {
            sum += expectedDispatch(i % WARMUP_RANGE);
        }
        return sum;
    }

    private static Method dispatchMethod() {
        try {
            return TestPEAInlineDevirtDeopt.class.getDeclaredMethod("dispatch", int.class);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    interface Op {
        int apply(int x);
    }

    private static final class Add implements Op {
        int lastX = -1;

        public int apply(int x) {
            lastX = x;
            if (x == triggerX) {
                requestDeopt();
            }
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
