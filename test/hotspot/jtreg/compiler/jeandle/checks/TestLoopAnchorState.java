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

/*
 * @test
 * @summary Loop-entry feedback is local across sequential loops and preserves locked wide state
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR -XX:JeandleLLVMOptions=-unroll-allow-peeling=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopAnchorState::test*
 *      compiler.jeandle.checks.TestLoopAnchorState
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:-JeandleDoPEA -XX:+JeandleDumpIR -XX:JeandleLLVMOptions=-unroll-allow-peeling=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopAnchorState::test*
 *      compiler.jeandle.checks.TestLoopAnchorState
 */
package compiler.jeandle.checks;
import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestLoopAnchorState {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static int phases;
    public static int testSequential(int[] a, int na, int[] b, int nb) {
        int sum = 0;
        for (int i = 0; i < na; i++) sum += a[i];
        phases++;
        for (int j = 0; j < nb; j++) sum += b[j];
        return sum;
    }
    static int access(int[] a, int i) { return a[i]; }
    public static int testInline(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += access(a, i);
        return sum;
    }
    public static int testNested(int[] a, int outer, int inner) {
        int sum = 0;
        for (int i = 0; i < outer; i++) {
            for (int j = 0; j < inner; j++) {
                if (j != 0) sum += a[j];
            }
        }
        return sum;
    }
    public static long testLocked(Object lock, int[] a, int n, long seed, double fraction) {
        synchronized (lock) {
            int i = -1;
            long sum = seed;
            while (++i < n) sum += a[i];
            return sum + i + (long) fraction;
        }
    }
    private static void compile(Method method) {
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4));
        Asserts.assertTrue(WB.isMethodCompiled(method), "ordinary target installed: " + method);
    }
    private static FileCheck input(Method method) throws Exception {
        return new FileCheck(System.getProperty("user.dir"), method, false);
    }
    private static void expectNull(Runnable call) {
        try {
            call.run();
            throw new AssertionError("missing null exception");
        } catch (NullPointerException expected) { }
    }
    public static void main(String[] args) throws Exception {
        Object lock = new Object();
        int[] a = {2, 3, 5, 7};
        long seed = 0x123456789abcdef0L;
        for (int i = 0; i < 20000; i++) {
            Asserts.assertEquals(testSequential(a, 4, a, 4), 34);
            Asserts.assertEquals(testInline(a, 4), 17);
            Asserts.assertEquals(testNested(a, 8, 4), 120);
            Asserts.assertEquals(testLocked(lock, a, 4, seed, 3.5), seed + 24);
        }
        Method sequential = TestLoopAnchorState.class.getDeclaredMethod("testSequential",
                int[].class, int.class, int[].class, int.class);
        Method inline = TestLoopAnchorState.class.getDeclaredMethod("testInline", int[].class, int.class);
        Method locked = TestLoopAnchorState.class.getDeclaredMethod("testLocked",
                Object.class, int[].class, int.class, long.class, double.class);
        Method nested = TestLoopAnchorState.class.getDeclaredMethod("testNested",
                int[].class, int.class, int.class);
        Asserts.assertTrue(WB.isMethodCompiled(sequential));
        Asserts.assertTrue(WB.isMethodCompiled(inline));
        Asserts.assertTrue(WB.isMethodCompiled(locked));
        Asserts.assertTrue(WB.isMethodCompiled(nested));
        input(sequential).checkNotPattern("!\\{i1 false, i32");
        phases = 0;
        int predicates = WB.getMethodTrapCount(sequential, "profile_predicate");
        Asserts.assertEquals(testSequential(a, 4, null, 0), 17);
        Asserts.assertEquals(WB.getMethodTrapCount(sequential, "profile_predicate"), predicates);
        expectNull(() -> testSequential(a, 4, null, 1));
        Asserts.assertEquals(phases, 2, "second entry recovery must preserve first-loop effects");
        Asserts.assertTrue(WB.getMethodTrapCount(sequential, "profile_predicate") > predicates);
        compile(sequential);
        input(sequential).checkPattern("!\\{i1 false, i32");
        input(sequential).checkPattern("!\\{i1 true, i32");
        predicates = WB.getMethodTrapCount(sequential, "profile_predicate");
        Asserts.assertEquals(testSequential(null, 0, a, 4), 17);
        Asserts.assertEquals(WB.getMethodTrapCount(sequential, "profile_predicate"), predicates);
        expectNull(() -> testSequential(null, 1, a, 4));
        Asserts.assertEquals(phases, 3);
        Asserts.assertTrue(WB.getMethodTrapCount(sequential, "profile_predicate") > predicates,
                "failure of the second loop must leave the first loop's permission open");
        compile(sequential);
        predicates = WB.getMethodTrapCount(sequential, "profile_predicate");
        Asserts.assertEquals(testSequential(null, 0, null, 0), 0);
        Asserts.assertEquals(phases, 4);
        Asserts.assertEquals(WB.getMethodTrapCount(sequential, "profile_predicate"), predicates);
        predicates = WB.getMethodTrapCount(inline, "profile_predicate");
        Asserts.assertEquals(testInline(null, 0), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(inline, "profile_predicate"), predicates);
        expectNull(() -> testInline(null, 1));
        Asserts.assertTrue(WB.getMethodTrapCount(inline, "profile_predicate") > predicates,
                "inlinee check must recover through its caller's loop entry");
        predicates = WB.getMethodTrapCount(nested, "profile_predicate");
        Asserts.assertEquals(testNested(null, 0, 4), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(nested, "profile_predicate"), predicates);
        Asserts.assertEquals(testNested(null, 1, 1), 0);
        Asserts.assertTrue(WB.getMethodTrapCount(nested, "profile_predicate") > predicates,
                "outer entry must own the initially hoisted check");
        compile(nested);
        input(nested).checkPattern("!\\{i1 false, i32");
        input(nested).checkPattern("!\\{i1 true, i32");
        predicates = WB.getMethodTrapCount(nested, "profile_predicate");
        Asserts.assertEquals(testNested(null, 1, 0), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(nested, "profile_predicate"), predicates);
        Asserts.assertEquals(testNested(null, 1, 1), 0);
        Asserts.assertTrue(WB.getMethodTrapCount(nested, "profile_predicate") > predicates,
                "the same check must retreat to the still-open inner entry");
        compile(nested);
        predicates = WB.getMethodTrapCount(nested, "profile_predicate");
        Asserts.assertEquals(testNested(null, 0, 4), 0);
        Asserts.assertEquals(testNested(null, 1, 0), 0);
        Asserts.assertEquals(testNested(null, 1, 1), 0);
        expectNull(() -> testNested(null, 1, 2));
        Asserts.assertEquals(WB.getMethodTrapCount(nested, "profile_predicate"), predicates);
        WB.fullGC();
        predicates = WB.getMethodTrapCount(locked, "profile_predicate");
        Asserts.assertEquals(testLocked(lock, null, 0, seed, 3.5), seed + 3);
        Asserts.assertEquals(WB.getMethodTrapCount(locked, "profile_predicate"), predicates);
        expectNull(() -> testLocked(lock, null, 1, seed, 3.5));
        Asserts.assertTrue(WB.getMethodTrapCount(locked, "profile_predicate") > predicates);
        Asserts.assertFalse(Thread.holdsLock(lock), "deoptimized monitor released");
        synchronized (lock) { Asserts.assertTrue(Thread.holdsLock(lock)); }
        System.out.println("LOOP_ANCHOR_STATE_RECOVERED");
    }
}
