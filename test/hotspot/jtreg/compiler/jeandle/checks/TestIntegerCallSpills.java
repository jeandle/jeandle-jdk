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
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1305 USA.
 */

/*
 * @test
 * @summary An int reduction across Java calls should spill at its actual width
 * @requires os.arch == "amd64"
 * @library /test/lib
 * @run driver compiler.jeandle.checks.TestIntegerCallSpills
 */

package compiler.jeandle.checks;

import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;

public class TestIntegerCallSpills {
    static int leaf(int x) {
        return x + 3;
    }

    static int sum(int[] a) {
        int s = 0;
        for (int x : a) s += leaf(x);
        return s;
    }

    static long wide(int[] a) {
        long s = 0;
        for (int x : a) s += leaf(x);
        return s;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            int[] a = {Integer.MAX_VALUE - 3, 12345, Integer.MAX_VALUE - 5};
            long expected = 2L * Integer.MAX_VALUE + 12346;
            for (int i = 0; i < 5000; i++) {
                Asserts.assertEquals(sum(a), (int) expected);
                Asserts.assertEquals(wide(a), expected);
            }
            return;
        }
        String name = TestIntegerCallSpills.class.getName();
        var output = ProcessTools.executeTestJava(
                "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:-UseOnStackReplacement", "-XX:CompileThreshold=1000",
                "-XX:CompileCommand=compileonly," + name + "::sum",
                "-XX:CompileCommand=compileonly," + name + "::wide",
                "-XX:CompileCommand=dontinline," + name + "::leaf",
                "-XX:JeandleLLVMOptions=-print-after=virtregrewriter",
                name, "child").shouldHaveExitValue(0).getOutput();
        String prefix = "# Machine code for function " + name.replace('.', '_') + "_";
        int start = output.indexOf(prefix + "sum(");
        Asserts.assertTrue(start >= 0 && output.contains(prefix + "wide("),
                "both reductions must be compiled");
        String code = output.substring(start, output.indexOf("# End machine code", start));
        Asserts.assertTrue(code.contains("STATEPOINT 0, 5"), "expected a Java call");
        // A live value and its deoptimization copy may have different home
        // slots. A 64-bit spill paired with the same GPR's 32-bit store
        // would make a subsequent 32-bit reload cross a width boundary.
        var mixed = Pattern.compile("MOV64mr %stack.*\\$(r\\w+) ::.*\\n.*MOV32mr %stack.*implicit killed \\$\\1\\b");
        Asserts.assertFalse(mixed.matcher(code).find(), "mixed-width int spill in " + code);
    }
}
