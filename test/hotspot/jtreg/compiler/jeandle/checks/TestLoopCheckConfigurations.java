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
 * @test id=cold-profile
 * @summary A compilation-created MDO provides ordinary BCI trap capacity before any predicate failure
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-UseOnStackReplacement
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckConfigurations::testLoop
 *      compiler.jeandle.checks.TestLoopCheckConfigurations cold-profile
 */
/*
 * @test id=interpreter-disabled
 * @summary Loop-entry speculation is disabled when interpreter recovery is unavailable
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseInterpreter -XX:CompileThreshold=100000000 -XX:-UseOnStackReplacement
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckConfigurations::testLoop
 *      compiler.jeandle.checks.TestLoopCheckConfigurations disabled
 */
/*
 * @test id=trap-profiling-disabled
 * @summary Loop-entry speculation requires runtime trap profiling
 * @requires vm.debug == true
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-ProfileTraps -XX:CompileThreshold=100000000 -XX:-UseOnStackReplacement
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckConfigurations::testLoop
 *      compiler.jeandle.checks.TestLoopCheckConfigurations disabled
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestLoopCheckConfigurations {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    public static int testLoop(int[] a, int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += a[i];
        return sum;
    }

    public static void main(String[] args) throws Exception {
        Method method = TestLoopCheckConfigurations.class.getDeclaredMethod(
                "testLoop", int[].class, int.class);
        if (args[0].equals("cold-profile")) {
            Asserts.assertEquals(WB.getMethodData(method), 0L, "target has never run");
        }
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4));
        Asserts.assertTrue(WB.isMethodCompiled(method), "ordinary Jeandle target installed");
        FileCheck input = new FileCheck(System.getProperty("user.dir"), method, false);
        if (args[0].equals("cold-profile")) {
            Asserts.assertNE(WB.getMethodData(method), 0L, "compilation creates trap profiling data");
            input.checkPattern("!\\{i1 true, i32");
        } else {
            input.checkNotPattern("call i1 @jeandle.loop.anchor.condition");
        }
        Asserts.assertEquals(testLoop(new int[] {2, 3, 5}, 3), 10);
        Asserts.assertEquals(testLoop(null, 0), 0);
        if (!args[0].equals("cold-profile")) {
            Asserts.assertEquals(WB.getMethodTrapCount(method, "profile_predicate"), 0);
        }
        System.out.println("LOOP_CHECK_CONFIGURATION " + args[0]);
    }
}
