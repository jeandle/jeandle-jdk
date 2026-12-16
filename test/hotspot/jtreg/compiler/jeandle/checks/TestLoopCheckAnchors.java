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
 * @summary Loop entry predicates preserve zero trips, conditional accesses and entry state
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckAnchors::test*
 *      compiler.jeandle.checks.TestLoopCheckAnchors default
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:-JeandleDoPEA -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckAnchors::test*
 *      compiler.jeandle.checks.TestLoopCheckAnchors default
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR -XX:JeandleLLVMOptions=-unroll-allow-peeling=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckAnchors::test*
 *      compiler.jeandle.checks.TestLoopCheckAnchors recover
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:-JeandleDoPEA -XX:+JeandleDumpIR -XX:JeandleLLVMOptions=-unroll-allow-peeling=false
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckAnchors::test*
 *      compiler.jeandle.checks.TestLoopCheckAnchors recover
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestLoopCheckAnchors {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static int effects;

    static class Node {
        Node next;
        boolean use;
        Node(Node next, boolean use) { this.next = next; this.use = use; }
    }

    public static int testForward(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i];
        return sum;
    }

    public static int testPair(int[] a, int[] b, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i] * b[i];
        return sum;
    }

    public static int testWalk(Node node, int[] a, int k) {
        int sum = 0;
        while (node != null) {
            if (node.use) sum += a[k];
            node = node.next;
        }
        return sum;
    }

    public static int testEffects(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) {
            effects++;
            sum += a[i];
        }
        return sum;
    }

    public static int testPrefix(int[] a, int n) {
        int i = -1, sum = 0;
        while (++i < n) sum += a[i];
        return sum + i;
    }

    private static void checkCompiled(String name, Class<?>... parameters) throws Exception {
        Method m = TestLoopCheckAnchors.class.getDeclaredMethod(name, parameters);
        Asserts.assertTrue(WB.isMethodCompiled(m), "installed ordinary Jeandle method: " + name);
        FileCheck input = new FileCheck(System.getProperty("user.dir"), m, false);
        input.checkPattern("call i1 @jeandle.loop.anchor.condition");
        input.checkPattern("!jeandle.loop.anchor");
        FileCheck output = new FileCheck(System.getProperty("user.dir"), m, true);
        output.checkNotPattern("call i1 @jeandle.loop.anchor.condition");
    }

    public static void main(String[] args) throws Exception {
        int[] a = {2, 3, 5, 7};
        Node hot = new Node(new Node(null, true), true);
        Node unused = new Node(new Node(null, false), false);
        for (int i = 0; i < 20000; i++) {
            Asserts.assertEquals(testForward(a, 4), 17);
            Asserts.assertEquals(testPair(a, a, 4), 87);
            Asserts.assertEquals(testWalk(hot, a, 1), 6);
            Asserts.assertEquals(testEffects(a, 4), 17);
            Asserts.assertEquals(testPrefix(a, 4), 21);
        }
        checkCompiled("testForward", int[].class, int.class);
        checkCompiled("testPair", int[].class, int[].class, int.class);
        checkCompiled("testWalk", Node.class, int[].class, int.class);
        checkCompiled("testEffects", int[].class, int.class);
        checkCompiled("testPrefix", int[].class, int.class);
        Method forward = TestLoopCheckAnchors.class.getDeclaredMethod(
                "testForward", int[].class, int.class);
        Method pair = TestLoopCheckAnchors.class.getDeclaredMethod(
                "testPair", int[].class, int[].class, int.class);
        Object forwardId = WB.getNMethod(forward, false)[3];
        Object pairId = WB.getNMethod(pair, false)[3];
        int predicates = WB.getMethodTrapCount(forward, "profile_predicate");
        int pairPredicates = WB.getMethodTrapCount(pair, "profile_predicate");
        Asserts.assertEquals(testForward(null, 0), 0);
        Asserts.assertEquals(testForward(null, -1), 0);
        Asserts.assertEquals(testPair(null, null, 0), 0);
        Asserts.assertEquals(testPair(a, null, -1), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(forward, "profile_predicate"), predicates);
        Asserts.assertEquals(WB.getMethodTrapCount(pair, "profile_predicate"), pairPredicates);
        Asserts.assertTrue(WB.isMethodCompiled(forward) && forwardId.equals(WB.getNMethod(forward, false)[3]));
        Asserts.assertTrue(WB.isMethodCompiled(pair) && pairId.equals(WB.getNMethod(pair, false)[3]));
        try {
            testPair(new int[0], null, 1);
            throw new AssertionError("missing bounds exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            // The first access fails before the second array is dereferenced.
        }
        // Peeling can place ordinary access checks before the remaining loop,
        // leaving no profitable checkpoint candidate. The no-peeling runs
        // isolate checkpoint recovery from that independent transformation.
        if (args[0].equals("recover")) {
            try {
                testForward(null, 1);
                throw new AssertionError("missing null exception");
            } catch (NullPointerException expected) { }
            Asserts.assertTrue(WB.getMethodTrapCount(forward, "profile_predicate") > predicates,
                    "first null access must exercise the entry checkpoint recovery");
            WB.enqueueMethodForCompilation(forward, 4);
            Asserts.assertTrue(WB.isMethodCompiled(forward));
        }
        int recorded = WB.getMethodTrapCount(forward, "profile_predicate");
        Asserts.assertEquals(testForward(null, -1), 0);
        Asserts.assertEquals(testForward(null, 0), 0);
        Asserts.assertEquals(WB.getMethodTrapCount(forward, "profile_predicate"), recorded,
                "recorded loop-entry failure closes its speculation permission");
        Asserts.assertEquals(testWalk(unused, null, -1), 0);
        Asserts.assertEquals(testWalk(unused, new int[0], 0), 0);
        Asserts.assertEquals(testPrefix(null, 0), 0);
        effects = 0;
        try {
            testEffects(new int[2], 4);
            throw new AssertionError("missing bounds exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(effects, 3, "entry replay must not duplicate stores");
        }
        effects = 0;
        try {
            testEffects(null, 1);
            throw new AssertionError("missing null exception");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(effects, 1);
        }
        for (int i = 0; i < 20000; i++) Asserts.assertEquals(testForward(a, 4), 17);
    }
}
