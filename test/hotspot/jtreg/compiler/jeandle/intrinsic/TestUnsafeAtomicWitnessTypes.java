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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Recover reference atomic witness types from fields and array elements
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeAtomicWitnessTypes
 */
package compiler.jeandle.intrinsic;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicWitnessTypes {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long STRING = U.objectFieldOffset(Cell.class, "text");
    private static final long OBJECT = U.objectFieldOffset(Cell.class, "object");
    private static final long BASE = Unsafe.ARRAY_OBJECT_BASE_OFFSET;
    private static final long SCALE = Unsafe.ARRAY_OBJECT_INDEX_SCALE;

    public static class Cell { String text; Object object; }

    public static class Ops {
        public static String exchange(Cell cell, String value) {
            return (String) U.getAndSetReference(cell, STRING, value);
        }
        public static String compareExchange(Cell cell, String expected, String value) {
            return (String) U.compareAndExchangeReference(cell, STRING, expected, value);
        }
        public static String arrayExchange(String[] array, int index, String value) {
            return (String) U.getAndSetReference(array, BASE + index * SCALE, value);
        }
        public static String unknownExchange(Cell cell, Object value) {
            return (String) U.getAndSetReference(cell, OBJECT, value);
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean compressed : new boolean[] {true, false}) {
            Path dump = Files.createTempDirectory("atomic-witness-types-");
            ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(
                    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                    "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xmx256m",
                    "-XX:" + (compressed ? "+" : "-") + "UseCompressedOops",
                    "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                    "-XX:CompileCommand=compileonly," + Ops.class.getName() + "::*",
                    Runner.class.getName()))
                    .shouldHaveExitValue(0).shouldContain("ATOMIC-WITNESS-TYPES-PASSED");
            for (Method method : Ops.class.getDeclaredMethods()) {
                FileCheck before = new FileCheck(dump.toString(), method, false);
                before.selectFunction("^define .*" + Pattern.quote(Ops.class.getName().replace('.', '_')
                        + "_" + method.getName() + "("));
                before.checkPattern(method.getName().equals("compareExchange")
                        ? "cmpxchg" : "atomicrmw xchg");
                FileCheck after = new FileCheck(dump.toString(), method, true);
                after.selectFunction("^define .*" + Pattern.quote(Ops.class.getName().replace('.', '_')
                        + "_" + method.getName() + "("));
                if (method.getName().equals("unknownExchange")) {
                    after.checkPattern("checkcast_fail");
                } else {
                    after.checkNotPattern("checkcast_fail");
                }
            }
        }
    }

    public static class Runner {
        public static void main(String[] args) throws Exception {
            Cell cell = new Cell();
            String[] array = new String[2];
            // Resolve all receiver layouts before requesting compilation.
            cell.text = "one";
            cell.object = "one";
            array[1] = "one";
            runCases(cell, array);
            for (Method method : Ops.class.getDeclaredMethods()) {
                Asserts.assertTrue(WhiteBox.getWhiteBox().enqueueMethodForCompilation(method, 4));
                Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method), method.toString());
            }
            runCases(cell, array);
            for (Method method : Ops.class.getDeclaredMethods()) {
                Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method), method.toString());
            }
            cell.object = Integer.valueOf(17);
            try {
                Ops.unknownExchange(cell, "one");
                throw new AssertionError("unknown witness must retain cast check");
            } catch (ClassCastException expected) {
                Asserts.assertSame(cell.object, "one", "exchange executes before cast failure");
            }
            System.out.println("ATOMIC-WITNESS-TYPES-PASSED");
        }
        private static void runCases(Cell cell, String[] array) {
            for (int i = 0; i < 100; i++) {
                cell.text = "one";
                Asserts.assertSame(Ops.exchange(cell, "two"), "one");
                Asserts.assertSame(Ops.compareExchange(cell, "one", null), "two");
                Asserts.assertSame(cell.text, "two");
                Asserts.assertSame(Ops.compareExchange(cell, "two", null), "two");
                Asserts.assertNull(Ops.exchange(cell, "one"));
                int index = i & 1;
                array[index] = "one";
                Asserts.assertSame(Ops.arrayExchange(array, index, "two"), "one");
                cell.object = "one";
                Asserts.assertSame(Ops.unknownExchange(cell, "two"), "one");
            }
        }
    }
}
