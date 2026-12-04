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
 * @summary Continue bounded inline PEA through nested holder merges
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.TestInlinePEANestedFeedback
 */

package compiler.jeandle;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestInlinePEANestedFeedback {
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
        Box next;
        Operation operation;

        Box(Box next, Operation operation) {
            this.next = next;
            this.operation = operation;
        }
    }

    static int caller(boolean choose, Add operation, int value) {
        Box outer = choose ? new Box(new Box(new Box(null, operation), null), null)
                           : new Box(new Box(new Box(null, operation), null), null);
        return outer.next.next.operation.apply(value);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            String name = TestInlinePEANestedFeedback.class.getName();
            for (int budget : new int[] { 1, 4 }) {
                OutputAnalyzer output = ProcessTools.executeProcess(
                        ProcessTools.createLimitedTestJavaProcessBuilder(
                                "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                                "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler",
                                "-XX:-TieredCompilation", "-Xbatch", "-XX:CompileThreshold=1000000",
                                "-XX:+JeandlePrintInlineTree",
                                "-XX:-JeandleUseProfiledVirtualCallDevirtualization",
                                "-XX:JeandleLLVMOptions=-jeandle-inline-pea-trace -jeandle-inline-pea-budget=" + budget,
                                "-XX:CompileCommand=quiet",
                                "-XX:CompileCommand=compileonly," + name + "::caller",
                                "-XX:CompileCommand=inline," + name + "$Box::<init>",
                                "-XX:CompileCommand=inline," + name + "$Add::apply",
                                name, "run"));
                output.shouldHaveExitValue(0);
                output.shouldContain("NESTED-FEEDBACK-VERIFIED");
                output.shouldMatch("(?m)^INLINE-PEA begin function=[^\\r\\n]*_caller[^\\r\\n]* iteration=0 run=1$");
                if (budget == 1) {
                    output.shouldNotMatch("(?m)^INLINE-PEA begin [^\\r\\n]* run=2$");
                    output.shouldNotMatch("(?m)^.*\\$Add::apply.*$");
                } else {
                    output.shouldMatch("(?m)^INLINE-PEA begin function=[^\\r\\n]*_caller[^\\r\\n]* iteration=1 run=2$");
                    output.shouldMatch("(?m)^(?![^\\r\\n]*\\[failed:)[^\\r\\n]*\\$Add::apply[^\\r\\n]*$");
                }
                System.out.print(output.getOutput());
            }
            return;
        }

        WhiteBox wb = WhiteBox.getWhiteBox();
        Add operation = new Add();
        coldReceiver = new Multiply();
        Method target = TestInlinePEANestedFeedback.class.getDeclaredMethod(
                "caller", boolean.class, Add.class, int.class);
        for (int i = 0; i < 20_000; i++) {
            int value = i * 0x9e3779b9;
            Asserts.assertEquals(caller((i & 1) == 0, operation, value), value * 31 + 7);
        }
        Asserts.assertFalse(wb.isMethodCompiled(target), "train both branches in the interpreter");
        wb.enqueueMethodForCompilation(target, 4);
        Asserts.assertTrue(wb.isMethodCompiled(target), "compile the normal entry with Jeandle");
        for (int i = 0; i < 20_000; i++) {
            int value = i * 0x9e3779b9;
            Asserts.assertEquals(caller((i & 1) == 0, operation, value), value * 31 + 7);
        }
        Asserts.assertTrue(wb.isMethodCompiled(target), "execute the compiled nested-holder target");
        System.out.println("NESTED-FEEDBACK-VERIFIED");
    }
}
