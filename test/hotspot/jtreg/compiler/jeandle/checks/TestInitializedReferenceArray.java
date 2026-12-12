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
 * @summary Prove a loaded reference non-null only after its local array is completely initialized
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -Xmx512m -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:-UseOnStackReplacement
 *      -XX:CompileThreshold=200 -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestInitializedReferenceArray::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestInitializedReferenceArray::maybeClear
 *      compiler.jeandle.checks.TestInitializedReferenceArray
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestInitializedReferenceArray {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final String ELEMENT_LOAD = "load atomic ptr addrspace\\([13]\\), ptr addrspace\\(1\\) %array_element_address";
    record Row(int value) {}

    static int testLookup(Row[] source, int slot) {
        Row[] validated = new Row[source.length];
        for (int i = 0; i < validated.length; i++) {
            Row row = source[i];
            if (row == null) return -1;
            validated[i] = row;
        }
        if (slot < 0 || slot >= validated.length) return -3;
        Row selected = validated[slot];
        try {
            return selected.value;
        } catch (NullPointerException missing) {
            return -2;
        }
    }

    static final Row REPLACEMENT = new Row(99);

    static int testPatched(Row[] source, int slot, int patch) {
        Row[] copy = new Row[source.length];
        for (int i = 0; i < copy.length; i++) {
            Row row = source[i];
            if (row == null) return -1;
            copy[i] = row;
        }
        if (patch >= 0 && patch < copy.length) copy[patch] = REPLACEMENT;
        if (slot < 0 || slot >= copy.length) return -3;
        return copy[slot].value;
    }

    static int testPairs(int n, Row even, Row odd, int k) {
        if (n <= 0 || even == null || odd == null) return 0;
        Row[] copy = new Row[n];
        int i;
        for (i = 0; i + 1 < n; i += 2) {
            copy[i] = even;
            copy[i + 1] = odd;
        }
        if (i < n) copy[i] = even;
        return copy[k & (n - 1)].value;
    }

    static boolean testMerged(Row[] source, int slot, boolean fill) {
        Row[] copy = new Row[source.length];
        if (fill) {
            for (int i = 0; i < copy.length; i++) {
                Row row = source[i];
                if (row == null) return false;
                copy[i] = row;
            }
        }
        return slot >= 0 && slot < copy.length && copy[slot] != null;
    }

    static void maybeClear(Row[] copy, int slot, boolean clear) {
        if (clear) copy[slot] = null;
    }

    static boolean testAfterCall(Row[] source, int slot, boolean clear) {
        Row[] copy = new Row[source.length];
        for (int i = 0; i < copy.length; i++) {
            Row row = source[i];
            if (row == null) return false;
            copy[i] = row;
        }
        if (slot < 0 || slot >= copy.length) return false;
        maybeClear(copy, slot, clear);
        return copy[slot] != null;
    }

    private static void exercise(int value) {
        Row[] rows = {new Row(value), new Row(value + 1), new Row(value + 2)};
        for (int slot = -1; slot <= rows.length; slot++) {
            boolean valid = slot >= 0 && slot < rows.length;
            Asserts.assertEquals(testLookup(rows, slot), valid ? value + slot : -3);
            for (int patch = -1; patch <= rows.length; patch++) {
                int expected = valid ? (slot == patch ? 99 : value + slot) : -3;
                Asserts.assertEquals(testPatched(rows, slot, patch), expected);
            }
            int n = (value & 15) + 1;
            Asserts.assertEquals(testPairs(n, rows[0], rows[1], slot), value + (slot & (n - 1) & 1));
            Asserts.assertEquals(testMerged(rows, slot, true), valid);
            Asserts.assertFalse(testMerged(rows, slot, false));
            Asserts.assertEquals(testAfterCall(rows, slot, false), valid);
            Asserts.assertFalse(testAfterCall(rows, slot, true));
        }
        rows[1] = null;
        Asserts.assertEquals(testPatched(rows, 1, 1), -1);
        Asserts.assertEquals(testLookup(rows, 0), -1);
        Asserts.assertEquals(testLookup(rows, rows.length), -1);
        Asserts.assertEquals(testLookup(new Row[0], 0), -3);
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 2000; i++) exercise(i);
        Method lookup = TestInitializedReferenceArray.class.getDeclaredMethod("testLookup", Row[].class, int.class);
        for (Method method : TestInitializedReferenceArray.class.getDeclaredMethods()) {
            if (method.getName().startsWith("test")) {
                Asserts.assertTrue(WB.isMethodCompiled(method), "installed ordinary compilation for " + method);
            }
        }
        exercise(100000);
        checkEliminated(lookup, 55);
        checkEliminated(TestInitializedReferenceArray.class.getDeclaredMethod(
                "testPatched", Row[].class, int.class, int.class), 73);
        checkEliminated(TestInitializedReferenceArray.class.getDeclaredMethod(
                "testPairs", int.class, Row.class, Row.class, int.class), 71);
        for (String name : new String[] {"testMerged", "testAfterCall"}) {
            Method method = TestInitializedReferenceArray.class.getDeclaredMethod(
                    name, Row[].class, int.class, boolean.class);
            FileCheck optimized = ir(method, true);
            optimized.checkPattern(ELEMENT_LOAD);
            optimized.checkNotPattern(ELEMENT_LOAD + ".*!nonnull");
        }
    }

    private static FileCheck ir(Method method, boolean optimized) throws Exception {
        FileCheck ir = new FileCheck(System.getProperty("user.dir"), method, optimized);
        ir.selectFunction("^define .*TestInitializedReferenceArray_" + method.getName() + ".*[.]root");
        return ir;
    }

    private static void checkEliminated(Method method, int bci) throws Exception {
        String failure = "label %bci_" + bci + "_null_check_fail";
        ir(method, false).check(failure);
        FileCheck optimized = ir(method, true);
        optimized.checkPattern(ELEMENT_LOAD + ".*!nonnull");
        // Late constant folding may leave the unreachable null-check block in the IR dump.
        optimized.checkNotPattern("(?<!br i1 false, )" + failure + "\\b");
    }
}
