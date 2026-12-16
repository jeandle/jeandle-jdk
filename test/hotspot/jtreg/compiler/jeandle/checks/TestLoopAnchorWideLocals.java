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
 * @test id=jvmti
 * @summary Loop-entry snapshots distinguish wide high slots from uninitialized locals
 * @requires vm.jvmti
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/native -agentlib:GetLocalVars -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions
 *      -XX:+WhiteBoxAPI -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopAnchorWideLocals::test*
 *      compiler.jeandle.checks.TestLoopAnchorWideLocals
 */

/*
 * @test id=deopt
 * @summary Retain wide locals and empty slots with frequent deoptimization
 * @requires vm.debug
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:+DeoptimizeALot -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions
 *      -XX:+WhiteBoxAPI -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=100
 *      -XX:+JeandleDumpIR -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopAnchorWideLocals::test*
 *      compiler.jeandle.checks.TestLoopAnchorWideLocals
 */
package compiler.jeandle.checks;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestLoopAnchorWideLocals {
    // Slots 3 and 4 hold the accumulator. Slot 5 has no value on entry.
    static long testLong(int[] a, int n, int i, long sum) {
        while (i < n) {
            int x = a[i];
            sum += x;
            i++;
        }
        return sum;
    }

    static double testDouble(int[] a, int n, int i, double sum) {
        while (i < n) {
            int x = a[i];
            sum += x;
            i++;
        }
        return sum;
    }

    static long testHighOnly(int[] a, int n, int i, long sum) {
        while (i < n) {
            sum += a[i++];
        }
        return sum;
    }

    private static void exercise(int[] a) {
        Asserts.assertEquals(testLong(a, a.length, 0, 11L), 11L + a.length);
        Asserts.assertEquals(testDouble(a, a.length, 0, 0.5), 0.5 + a.length);
        Asserts.assertEquals(testHighOnly(a, a.length, 0, 13L), 13L + a.length);
    }

    public static void main(String[] args) throws Exception {
        int[] large = new int[100_000];
        Arrays.fill(large, 1);
        exercise(large);
        int[] small = {1, 1, 1, 1};
        for (int i = 0; i < 2000; i++) {
            exercise(small);
        }
        WhiteBox wb = WhiteBox.getWhiteBox();
        for (String name : new String[]{"testLong", "testDouble", "testHighOnly"}) {
            Method m = TestLoopAnchorWideLocals.class.getDeclaredMethod(name, int[].class,
                    int.class, int.class, name.equals("testDouble") ? double.class : long.class);
            Asserts.assertTrue(wb.isMethodCompiled(m, true), "OSR " + name);
            Asserts.assertTrue(wb.isMethodCompiled(m), "ordinary " + name);
            checkInputs(m, name.equals("testHighOnly"));
        }
        exercise(small);
    }

    private static void checkInputs(Method method, boolean expectAnchor) throws Exception {
        String stem = method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName();
        String descriptor = MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString();
        Pattern root = Pattern.compile("(?m)^define [^\\n]*@\"(__jeandle_osr\\.)?"
                + Pattern.quote(stem + descriptor) + "\\.[0-9]+\\.root\"\\([^\\n]* (#\\d+) gc ");
        int ordinary = 0;
        int osr = 0;
        try (var files = Files.newDirectoryStream(Path.of("."), stem + "_[0-9]*.ll")) {
            for (Path file : files) {
                if (!file.getFileName().toString().matches(Pattern.quote(stem) + "_\\d+\\.ll")) {
                    continue;
                }
                String ir = Files.readString(file);
                Matcher definition = root.matcher(ir);
                Asserts.assertTrue(definition.find(), "missing root in " + file);
                if (definition.group(1) == null) {
                    ordinary++;
                } else {
                    osr++;
                }
                String body = ir.substring(definition.start(), ir.indexOf("\n}", definition.end()));
                String group = "attributes " + definition.group(2) + " = ";
                String attributes = ir.lines().filter(line -> line.startsWith(group)).findFirst().orElseThrow();
                Asserts.assertEquals(body.contains("!jeandle.loop.anchor "), expectAnchor, "anchor in " + file);
                Asserts.assertEquals(attributes.contains("jeandle-anchor-absorption-disabled"),
                        !expectAnchor, "disabled flag in " + file);
            }
        }
        Asserts.assertTrue(ordinary > 0 && osr > 0, "both entry kinds for " + method);
    }
}
