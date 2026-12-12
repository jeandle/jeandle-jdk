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

/*
 * @test
 * @summary Reuse lengths matching the selected array across merges and loops
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestRelatedArrayLengths::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestRelatedArrayLengths::touch
 *      compiler.jeandle.checks.TestRelatedArrayLengths
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestRelatedArrayLengths {
    private static volatile int sink;
    private static volatile int touches;
    private static volatile int[] epochSlot;

    static void touch(int[] a) {
        a[0]++;
        sink = a[0];
        touches++;
    }

    public static int testCorrelated(int[] a, int[] b, boolean which, int index) {
        int first;
        int[] chosen;
        if (which) {
            first = a[index];
            touch(a);
            chosen = a;
        } else {
            first = b[index];
            touch(b);
            chosen = b;
        }
        touch(chosen);
        return first + chosen[index];
    }

    public static int testAcrossLoop(int[] a, int[] b, boolean which, int count) {
        int first;
        int[] chosen;
        if (which) {
            first = a.length;
            touch(a);
            chosen = a;
        } else {
            int i = 0;
            do {
                first = b.length;
                touch(b);
            } while (++i < count);
            chosen = b;
        }
        touch(chosen);
        return first + chosen.length;
    }

    public static int testSelect(int[] a, int[] b, boolean which, int index) {
        int al = a.length;
        int bl = b.length;
        int[] chosen = which ? a : b;
        int bound = which ? al : bl;
        if (index >= 0 && index < bound) {
            return chosen[index];
        }
        return 0;
    }

    public static int testEqualCycle(int[] a, int[] b, int count) {
        if (a.length != 8 || b.length != 8 || count < 0) {
            return 0;
        }
        int[] cur = a;
        int sum = 0;
        for (int i = 0; i < count; i++) {
            sum += cur[i & 7];
            cur = cur == a ? b : a;
        }
        return sum;
    }

    public static int testEpoch(int[] initial, int[] next, int count) {
        if (initial.length != 8) {
            return 0;
        }
        int[] cur = initial;
        for (int i = 0; i < count; i++) {
            int[] fresh = epochSlot;
            if (fresh.length == 8) {
                return cur.length;
            }
            cur = fresh;
            epochSlot = next;
        }
        return 0;
    }

    private static void checkNewRelations(int[] a, int[] b, int count) {
        for (boolean which : new boolean[] { false, true }) {
            for (int index : new int[] { -1, 0, 7, 8, 31, Integer.MAX_VALUE }) {
                int[] chosen = which ? a : b;
                int expected = index >= 0 && index < chosen.length ? chosen[index] : 0;
                Asserts.assertEquals(testSelect(a, b, which, index), expected);
            }
        }
        int expected = 0;
        if (a.length == 8 && b.length == 8 && count >= 0) {
            for (int i = 0; i < count; i++) {
                expected += ((i & 1) == 0 ? a : b)[i & 7];
            }
        }
        Asserts.assertEquals(testEqualCycle(a, b, count), expected);
    }

    private static final String VALUE = "(?:%[-.\\w]+|-?\\d+)";
    private static final Pattern REQUEST = Pattern.compile(
            "(?:@llvm\\.experimental\\.deoptimize\\.[^(]+\\(|@__llvm_deoptimize(?:\\(|, i32 1, i32 0, ))i32 (" + VALUE + ")");
    private static final Pattern SELECT_ARM = Pattern.compile(", i32 (" + VALUE + ")");
    private static final Pattern PHI_ARM = Pattern.compile("\\[ *(" + VALUE + "),");
    private static final Pattern ELEMENT_LOAD = Pattern.compile("load atomic i32, ptr addrspace\\(1\\) (%[-.\\w]+) ");

    private static void checkNoElementTrap(String name, Class<?>... parameters) throws Exception {
        Method target = TestRelatedArrayLengths.class.getDeclaredMethod(name, parameters);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(target), name + " ordinary entry compiled");
        String ir = CheckLoopShape.ordinaryRoot(target);
        Map<String, String> definitions = new HashMap<>();
        ArrayDeque<String> requests = new ArrayDeque<>();
        for (String line : ir.lines().map(String::strip).toList()) {
            int eq = line.indexOf(" = ");
            if (line.startsWith("%") && eq > 0) {
                definitions.put(line.substring(0, eq), line.substring(eq + 3));
            }
            if (line.contains("@__llvm_deoptimize") || line.contains("@llvm.experimental.deoptimize.")) {
                Matcher request = REQUEST.matcher(line);
                Asserts.assertTrue(request.find(), "unknown deopt call in " + name + ": " + line);
                requests.add(request.group(1));
            }
        }
        Matcher load = ELEMENT_LOAD.matcher(ir);
        boolean element = false;
        while (load.find()) {
            String address = definitions.getOrDefault(load.group(1), "");
            if (address.startsWith("getelementptr ") && address.contains("i32, ptr addrspace(1) %array_element_base")) {
                element = true;
                break;
            }
        }
        Asserts.assertTrue(element, name + " retains an indexed int array load");
        // Follow only the request operand. Constants in frame states and the
        // condition of a select do not describe the reason for its deopt.
        var seen = new HashSet<String>();
        while (!requests.isEmpty()) {
            String value = requests.removeFirst();
            if (!seen.add(value)) continue;
            if (!value.startsWith("%")) {
                int request = Integer.parseInt(value);
                // HotSpot packs three action bits followed by five reason bits.
                Asserts.assertFalse(request < 0 && ((~request >>> 3) & 31) == 3,
                        name + " retains a range-check request: " + request);
                continue;
            }
            String def = definitions.getOrDefault(value, "");
            Asserts.assertTrue(def.startsWith("select i1 ") || def.startsWith("phi i32 "),
                    "unknown request producer in " + name + ": " + value + " = " + def);
            Matcher arms = (def.startsWith("select ") ? SELECT_ARM : PHI_ARM).matcher(def);
            int count = 0;
            while (arms.find()) {
                requests.add(arms.group(1));
                count++;
            }
            long expected = def.startsWith("select ") ? 2 : def.chars().filter(ch -> ch == '[').count();
            Asserts.assertTrue(count > 0 && count == expected, "unrecognized request operands: " + def);
        }
        System.out.println("RELATED_ELEMENT_CHECK_REMOVED method=" + name);
    }

    private static void checkCorrelated(int[] a, int[] b, boolean which, int index) {
        int[] chosen = which ? a : b;
        int before = chosen[index];
        int oldTouches = touches;
        int expected = 2 * before + (index == 0 ? 2 : 0);
        Asserts.assertEquals(testCorrelated(a, b, which, index), expected);
        Asserts.assertEquals(touches, oldTouches + 2, "opaque calls survive length reuse");
    }

    private static void checkAcrossLoop(int[] a, int[] b, boolean which, int count) {
        int[] chosen = which ? a : b;
        int oldTouches = touches;
        Asserts.assertEquals(testAcrossLoop(a, b, which, count), 2 * chosen.length);
        Asserts.assertEquals(touches, oldTouches + (which ? 2 : count + 1));
    }

    private static void checkCompiledLengthReads(String name) throws Exception {
        Method target = TestRelatedArrayLengths.class.getDeclaredMethod(name,
                int[].class, int[].class, boolean.class, int.class);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(target), name + " ordinary entry compiled");
        long reads = CheckLoopShape.ordinaryRoot(target).lines()
                .filter(line -> line.contains("load atomic i32") && line.contains("!range")).count();
        Asserts.assertTrue(reads > 0 && reads <= 2,
                name + " reuses the selected length after the merge: " + reads);
        System.out.println("RELATED_LENGTH_COMPILED method=" + name + " headerLoads=" + reads);
    }

    private static void expectNull(int[] a, int[] b, boolean which) {
        int oldTouches = touches;
        try {
            testCorrelated(a, b, which, -1);
            throw new AssertionError("selected null array must throw before the bounds check");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(touches, oldTouches);
        }
    }

    private static void expectBounds(int[] a, int[] b, boolean which, int index) {
        int oldTouches = touches;
        try {
            testCorrelated(a, b, which, index);
            throw new AssertionError("selected index must fail");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(touches, oldTouches);
        }
    }

    public static void main(String[] args) throws Exception {
        int[] a = new int[32];
        int[] b = new int[64];
        a[7] = 11;
        b[7] = 29;
        for (int i = 0; i < 20000; i++) {
            boolean which = (i & 1) == 0;
            int[] left = (i & 7) == 1 ? null : a;
            int[] right = (i & 7) == 0 ? null : b;
            checkCorrelated(left, right, which, (i & 2) == 0 ? 0 : 7);
            checkAcrossLoop(left, right, which, 3);
        }
        int[] smallA = { 1, 2, 3, 4, 5, 6, 7, 8 };
        int[] smallB = { -8, -7, -6, -5, -4, -3, -2, -1 };
        for (int i = 0; i < 20000; i++) {
            sink = testSelect(a, b, (i & 1) == 0, i & 63);
            sink = testEqualCycle(smallA, smallB, i & 31);
        }
        int[] shortArray = new int[4];
        for (int i = 0; i < 20000; i++) {
            epochSlot = shortArray;
            Asserts.assertEquals(testEpoch(smallA, smallB, 2 + (i & 7)), 4,
                    "current guard must not describe the previous iteration's array");
        }
        Method epoch = TestRelatedArrayLengths.class.getDeclaredMethod("testEpoch",
                int[].class, int[].class, int.class);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(epoch), "epoch ordinary entry compiled");
        epochSlot = shortArray;
        Asserts.assertEquals(testEpoch(smallA, smallB, 17), 4);
        System.out.println("RELATED_LENGTH_EPOCH_EXECUTED");
        checkNoElementTrap("testSelect", int[].class, int[].class, boolean.class, int.class);
        checkNoElementTrap("testEqualCycle", int[].class, int[].class, int.class);
        for (int count : new int[] { -1, 0, 1, 2, 7, 8, 9, 31, 257 }) {
            checkNewRelations(smallA, smallB, count);
            checkNewRelations(a, b, count);
            checkNewRelations(smallA, smallA, count);
        }
        for (boolean which : new boolean[] { false, true }) {
            try {
                testSelect(null, smallB, which, -1);
                throw new AssertionError("first length read must throw");
            } catch (NullPointerException expected) {
                // Both input lengths are read before the bounds guard.
            }
            try {
                testSelect(smallA, null, which, -1);
                throw new AssertionError("second length read must throw");
            } catch (NullPointerException expected) {
            }
        }
        checkCompiledLengthReads("testCorrelated");
        checkCompiledLengthReads("testAcrossLoop");
        checkCorrelated(a, b, true, 7);
        checkCorrelated(a, b, false, 7);
        checkCorrelated(a, null, true, 0);
        checkCorrelated(null, b, false, 0);
        checkCorrelated(a, a, true, 7);
        checkCorrelated(a, a, false, 7);
        checkAcrossLoop(a, null, true, 3);
        checkAcrossLoop(null, b, false, 3);
        System.out.println("RELATED_LENGTH_EXECUTED");
        expectNull(null, b, true);
        expectNull(a, null, false);
        expectBounds(a, b, true, -1);
        expectBounds(a, b, true, a.length);
        expectBounds(a, b, false, b.length);
        System.out.println("RELATED_LENGTH_EXCEPTIONS_EXECUTED");
    }
}
