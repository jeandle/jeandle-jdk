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
            Asserts.assertEquals(testMerged(rows, slot, true), valid);
            Asserts.assertFalse(testMerged(rows, slot, false));
            Asserts.assertEquals(testAfterCall(rows, slot, false), valid);
            Asserts.assertFalse(testAfterCall(rows, slot, true));
        }
        rows[1] = null;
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
        String directory = System.getProperty("user.dir");
        FileCheck input = new FileCheck(directory, lookup, false);
        input.selectFunction("^define .*TestInitializedReferenceArray_testLookup.*[.]root");
        input.check("label %bci_55_null_check_fail");
        FileCheck optimized = new FileCheck(directory, lookup, true);
        optimized.selectFunction("^define .*TestInitializedReferenceArray_testLookup.*[.]root");
        optimized.checkNot("bci_55_null_check_fail");
        optimized.checkNot("i32 55, i32 55");
    }
}
