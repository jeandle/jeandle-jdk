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
 * @summary Argument null profiles produce revocable guards with a live pre-call stack
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=10000
 *      -XX:TypeProfileLevel=222 -XX:-UseOnStackReplacement -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestProfileNullChecks::test*
 *      -XX:CompileCommand=inline,compiler.jeandle.checks.TestProfileNullChecks::helper*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestProfileNullChecks::opaque
 *      compiler.jeandle.checks.TestProfileNullChecks
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=10000
 *      -XX:TypeProfileLevel=2 -XX:-UseOnStackReplacement -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestProfileNullChecks::test*
 *      -XX:CompileCommand=inline,compiler.jeandle.checks.TestProfileNullChecks::helper*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestProfileNullChecks::opaque
 *      compiler.jeandle.checks.TestProfileNullChecks
 */
package compiler.jeandle.checks;
import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestProfileNullChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static volatile int sink;
    private static int effects;
    static int opaque(Object value) { effects++; return value == null ? 1 : 2; }
    public static int testForward(Object value) { return opaque(value); }
    static int helper(Object value) { return value == null ? 19 : 23; }
    static int helperWide(long first, Object value, double second, int last) {
        return helper(value) + (int) first + (int) second + last;
    }
    public static int testNever(Object value) { effects++; return helper(value); }
    public static int testAlways(Object value) { effects++; return helper(value); }
    public static int testWide(Object value) { effects++; return helperWide(7L, value, 3.0, 5); }
    private static void compile(Method m) {
        Asserts.assertTrue(WB.enqueueMethodForCompilation(m, 4));
        Asserts.assertTrue(WB.isMethodCompiled(m), "ordinary target installed: " + m);
    }
    private static void constantResult(Method method, int value) throws Exception {
        FileCheck output = new FileCheck(System.getProperty("user.dir"), method, true);
        output.selectFunction("define .*TestProfileNullChecks_" + method.getName() + "\\(");
        output.checkPattern("ret i32 " + value);
    }
    public static void main(String[] args) throws Exception {
        Object object = new Object();
        // A mixed inlinee branch cannot be replaced by unstable-if pruning.
        for (int i = 0; i < 6000; i++) {
            Object value = (i & 1) == 0 ? object : null;
            sink = helper(value); sink = helperWide(7L, value, 3.0, 5);
        }
        for (int i = 0; i < 6000; i++) {
            sink = testForward(object);
            sink = testNever(object); sink = testAlways(null); sink = testWide(null);
        }
        Method never = TestProfileNullChecks.class.getDeclaredMethod("testNever", Object.class);
        Method always = TestProfileNullChecks.class.getDeclaredMethod("testAlways", Object.class);
        Method wide = TestProfileNullChecks.class.getDeclaredMethod("testWide", Object.class);
        Method forward = TestProfileNullChecks.class.getDeclaredMethod("testForward", Object.class);
        compile(forward);
        FileCheck output = new FileCheck(System.getProperty("user.dir"), forward, true);
        output.selectFunction("define .*TestProfileNullChecks_testForward\\(");
        output.checkNotPattern("icmp .*null");
        int forwardTraps = WB.getMethodTrapCount(forward, "speculate_null_check");
        effects = 0;
        Asserts.assertEquals(testForward(null), 1);
        Asserts.assertEquals(effects, 1);
        Asserts.assertTrue(WB.isMethodCompiled(forward));
        Asserts.assertEquals(WB.getMethodTrapCount(forward, "speculate_null_check"), forwardTraps);

        compile(never); compile(always); compile(wide);
        constantResult(never, 23);
        constantResult(always, 19);
        constantResult(wide, 34);
        effects = 0;
        Asserts.assertEquals(testNever(object), 23);
        Asserts.assertEquals(testAlways(null), 19);
        Asserts.assertEquals(testWide(null), 34);
        Asserts.assertEquals(effects, 3);
        int checks = WB.getMethodTrapCount(never, "speculate_null_check");
        int assertions = WB.getMethodTrapCount(always, "speculate_null_assert");
        int wideAssertions = WB.getMethodTrapCount(wide, "speculate_null_assert");
        Asserts.assertEquals(testNever(null), 19);
        Asserts.assertEquals(testAlways(object), 23);
        Asserts.assertEquals(testWide(object), 38);
        Asserts.assertEquals(effects, 6, "pre-call recovery must not replay earlier stores");
        Asserts.assertTrue(WB.getMethodTrapCount(never, "speculate_null_check") > checks,
                "first null revokes the NeverNull argument profile");
        Asserts.assertTrue(WB.getMethodTrapCount(always, "speculate_null_assert") > assertions,
                "first object revokes the AlwaysNull argument profile");
        Asserts.assertTrue(WB.getMethodTrapCount(wide, "speculate_null_assert") > wideAssertions,
                "wide arguments recover from their own invocation stack");
        compile(never); compile(always); compile(wide);
        checks = WB.getMethodTrapCount(never, "speculate_null_check");
        assertions = WB.getMethodTrapCount(always, "speculate_null_assert");
        wideAssertions = WB.getMethodTrapCount(wide, "speculate_null_assert");
        for (int i = 0; i < 100; i++) {
            Asserts.assertEquals(testNever(null), 19); Asserts.assertEquals(testNever(object), 23);
            Asserts.assertEquals(testAlways(null), 19); Asserts.assertEquals(testAlways(object), 23);
            Asserts.assertEquals(testWide(null), 34); Asserts.assertEquals(testWide(object), 38);
        }
        Asserts.assertEquals(WB.getMethodTrapCount(never, "speculate_null_check"), checks);
        Asserts.assertEquals(WB.getMethodTrapCount(always, "speculate_null_assert"), assertions);
        Asserts.assertEquals(WB.getMethodTrapCount(wide, "speculate_null_assert"), wideAssertions);
        System.out.println("PROFILE_NULL_RECOVERY_EXECUTED");
    }
}
