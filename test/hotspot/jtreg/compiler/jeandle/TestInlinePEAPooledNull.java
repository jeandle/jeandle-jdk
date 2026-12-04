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
 * @summary Preserve decoded null references in pooled frame states during inline PEA and devirtualization
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.TestInlinePEAPooledNull
 */

package compiler.jeandle;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestInlinePEAPooledNull {
    private static volatile Operation coldReceiver;

    interface Operation {
        int apply(int value);
    }

    static final class Add implements Operation {
        public int apply(int value) { return value + 3; }
    }

    static final class Other implements Operation {
        public int apply(int value) { return value + 7; }
    }

    static final class Box {
        Object reference;
        int value;
        Box(int value) { this.value = value; }
    }

    static int helper(Operation operation, Box box, int value) {
        return operation.apply(value) + box.value;
    }

    static int caller(Operation operation, int value) {
        Box box = new Box(value);
        Object reference = box.reference;
        int result = helper(operation, box, value);
        return result + box.value + (reference == null ? 0 : 999);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            String name = TestInlinePEAPooledNull.class.getName();
            for (String compressed : new String[] { "+", "-" }) {
                OutputAnalyzer output = ProcessTools.executeProcess(
                        ProcessTools.createLimitedTestJavaProcessBuilder(
                                "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                                "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler", "-Xmx128m",
                                "-XX:" + compressed + "UseCompressedOops",
                                "-XX:-TieredCompilation", "-Xbatch", "-XX:CompileThreshold=1000000",
                                "-XX:+JeandlePrintInlineTree",
                                "-XX:JeandleLLVMOptions=-jeandle-inline-pea-trace",
                                "-XX:CompileCommand=quiet",
                                "-XX:CompileCommand=compileonly," + name + "::caller",
                                "-XX:CompileCommand=inline," + name + "::helper",
                                name, "run"));
                output.shouldHaveExitValue(0);
                output.shouldMatch("(?m)^INLINE-PEA begin function=.*_caller.* iteration=0 run=1$");
                output.shouldMatch("(?s)Jeandle inline tree:.*::caller.*::helper.*\\$Add::apply");
                output.shouldContain("COMPILED-AND-DEOPT-VERIFIED");
                System.out.print(output.getOutput());
            }
            return;
        }
        WhiteBox wb = WhiteBox.getWhiteBox();
        Add operation = new Add();
        coldReceiver = new Other();
        Method target = TestInlinePEAPooledNull.class.getDeclaredMethod(
                "caller", Operation.class, int.class);
        Method helper = TestInlinePEAPooledNull.class.getDeclaredMethod(
                "helper", Operation.class, Box.class, int.class);
        wb.markMethodProfiled(helper);
        for (int i = 0; i < 20000; i++) {
            Asserts.assertEquals(caller(operation, i), 3 * i + 3);
        }
        Asserts.assertFalse(wb.isMethodCompiled(target), "train the monomorphic profile in the interpreter");
        wb.enqueueMethodForCompilation(target, 4);
        Asserts.assertTrue(wb.isMethodCompiled(target), "compile the target with inline PEA");
        Asserts.assertEquals(wb.getMethodCompilationLevel(target), 4);
        for (int i = 0; i < 2000; i++) {
            int value = i * 0x9e3779b9;
            Asserts.assertEquals(caller(operation, value), 3 * value + 3);
        }
        Asserts.assertTrue(wb.isMethodCompiled(target), "execute the compiled target before the profile miss");
        int deopts = wb.getDeoptCount();
        int value = 0x6fffffff;
        Asserts.assertEquals(caller(coldReceiver, value), 3 * value + 7,
                "profile miss must restore the box, its value, and the null reference");
        Asserts.assertGT(wb.getDeoptCount(), deopts,
                "the second receiver must deoptimize the compiled target");
        System.out.println("COMPILED-AND-DEOPT-VERIFIED");
    }
}
