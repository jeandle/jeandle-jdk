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
 *
 */

/**
 * @test
 * @summary Check default inline refinement without allocation and deferred scalar replacement
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.TestInlinePEAScheduling
 */

package compiler.jeandle;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestInlinePEAScheduling {
    private static volatile Operation coldReceiver;

    interface Operation {
        int apply(int value);
    }

    static final class Add implements Operation {
        public int apply(int value) {
            return value * 31 + 7;
        }
    }

    static final class Multiply implements Operation {
        public int apply(int value) {
            return value * 17;
        }
    }

    static final class Box {
        int value;
    }

    static Operation identity(Operation operation) {
        return operation;
    }

    static int callerNoAllocation(Add operation, int value) {
        return identity(operation).apply(value);
    }

    static int callerAllocationOnly(int value) {
        Box box = new Box();
        box.value = value;
        return box.value * 31 + 7;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            String name = TestInlinePEAScheduling.class.getName();
            OutputAnalyzer output = ProcessTools.executeProcess(
                    ProcessTools.createLimitedTestJavaProcessBuilder(
                            "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                            "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler",
                            "-XX:-TieredCompilation", "-Xbatch", "-XX:CompileThreshold=1000000",
                            "-XX:+JeandlePrintInlineTree",
                            "-XX:-JeandleUseProfiledVirtualCallDevirtualization",
                            "-XX:JeandleLLVMOptions=-jeandle-inline-pea-trace",
                            "-XX:CompileCommand=quiet",
                            "-XX:CompileCommand=compileonly," + name + "::caller*",
                            "-XX:CompileCommand=inline," + name + "::identity",
                            "-XX:CompileCommand=inline," + name + "$Add::apply",
                            name, "run"));
            output.shouldHaveExitValue(0);
            output.shouldNotContain("INLINE-PEA begin");
            output.shouldMatch("(?s)Jeandle inline tree:.*::callerNoAllocation.*::identity.*\\$Add::apply");
            output.shouldMatch("(?m)^(?![^\\r\\n]*\\[failed:)[^\\r\\n]*\\$Add::apply[^\\r\\n]*$");
            output.shouldMatch("(?m)^INLINE-PEA round function=[^\\r\\n]*_callerNoAllocation[^\\r\\n]* iteration=0 scopes=1 changed=1$");
            output.shouldMatch("(?m)^INLINE-PEA round function=[^\\r\\n]*_callerNoAllocation[^\\r\\n]* iteration=1 scopes=2 changed=1$");
            output.shouldContain("SCHEDULING-VERIFIED");
            System.out.print(output.getOutput());
            return;
        }
        WhiteBox wb = WhiteBox.getWhiteBox();
        Add operation = new Add();
        coldReceiver = new Multiply();
        Method noAllocation = TestInlinePEAScheduling.class.getDeclaredMethod(
                "callerNoAllocation", Add.class, int.class);
        Method allocationOnly = TestInlinePEAScheduling.class.getDeclaredMethod(
                "callerAllocationOnly", int.class);
        for (int i = 0; i < 20_000; i++) {
            int value = i * 0x9e3779b9;
            int expected = value * 31 + 7;
            Asserts.assertEquals(callerNoAllocation(operation, value), expected);
            Asserts.assertEquals(callerAllocationOnly(value), expected);
        }
        Asserts.assertFalse(wb.isMethodCompiled(noAllocation), "train the receiver target in the interpreter");
        Asserts.assertFalse(wb.isMethodCompiled(allocationOnly), "train the allocation target in the interpreter");
        wb.enqueueMethodForCompilation(noAllocation, 4);
        wb.enqueueMethodForCompilation(allocationOnly, 4);
        Asserts.assertTrue(wb.isMethodCompiled(noAllocation), "receiver target must be compiled");
        Asserts.assertTrue(wb.isMethodCompiled(allocationOnly), "allocation target must be compiled");
        for (int i = 0; i < 20_000; i++) {
            int value = i * 0x9e3779b9;
            int expected = value * 31 + 7;
            Asserts.assertEquals(callerNoAllocation(operation, value), expected);
            Asserts.assertEquals(callerAllocationOnly(value), expected);
        }
        Asserts.assertTrue(wb.isMethodCompiled(noAllocation), "execute the compiled receiver target");
        Asserts.assertTrue(wb.isMethodCompiled(allocationOnly), "execute the compiled allocation target");
        System.out.println("SCHEDULING-VERIFIED");
    }
}
