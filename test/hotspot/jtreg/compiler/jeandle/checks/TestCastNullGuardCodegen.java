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
 * You should have received a copy of the GNU General Public License
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary A cast keeps an implicit null check when optimization leaves only a copy of its guard;
 *          with implicit checks off the guard is an explicit branch
 * @requires os.family == "linux" & os.arch == "amd64"
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestCastNullGuardCodegen
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

/**
 * A checkcast accepts null, so the casted value needs its own guard before
 * a field or the array length is read. Inlining the cast copies that guard,
 * and optimization can keep only the copy. The copy must still be turned
 * into a faulting access. A null test written in the method stays an
 * explicit branch. With implicit null checks switched off, the same guards
 * are explicit branches to a failed null check.
 */
public class TestCastNullGuardCodegen {
    private static final String TARGET = TestCastNullGuardCodegen.class.getName();
    private static final String PREFIX = TARGET.replace('.', '_') + "_";

    static class Box {
        int value;
    }

    static int castField(Object o) {
        return ((Box) o).value;
    }

    static int castLength(Object o) {
        return ((int[]) o).length;
    }

    static int optional(Object o) {
        return o == null ? -1 : ((Box) o).value;
    }

    // With a profile, the cast checks the profiled type; without one, the
    // exact type from the bytecode. The guard is the same in both forms.
    private static void compile(boolean profiled) throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Box box = new Box();
        box.value = 7;
        int[] array = new int[5];
        if (profiled) {
            for (int i = 0; i < 2000; i++) {
                castField(box);
                castLength(array);
                optional(box);
            }
        }
        for (String name : new String[] {"castField", "castLength", "optional"}) {
            Method method = TestCastNullGuardCodegen.class.getDeclaredMethod(name, Object.class);
            Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
            Asserts.assertTrue(wb.isMethodCompiled(method), method.toString());
        }
        Asserts.assertEquals(castField(box), 7);
        Asserts.assertEquals(castLength(array), 5);
        Asserts.assertEquals(optional(box), 7);
        Asserts.assertEquals(optional(null), -1);
        try {
            castField(null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "castField");
            Asserts.assertTrue(expected.getMessage().contains("\"value\""), expected.getMessage());
        }
        try {
            castLength(null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "castLength");
            Asserts.assertTrue(expected.getMessage().contains("array length"), expected.getMessage());
        }
        Asserts.assertEquals(castField(box), 7);
        Asserts.assertEquals(castLength(array), 5);
        try {
            castField(new Object());
            throw new AssertionError("missing ClassCastException");
        } catch (ClassCastException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "castField");
        }
    }

    private static long faultingAccesses(String code) {
        return code.lines().filter(line -> line.contains(" = FAULTING_OP ")
                || line.contains("$noreg = FAULTING_OP ")).count();
    }

    private static String machineCode(String output, String method) {
        String marker = "# Machine code for function " + PREFIX + method + "(";
        int start = output.indexOf(marker);
        Asserts.assertTrue(start >= 0, "missing machine code of " + method);
        return output.substring(start, output.indexOf("# End machine code for function", start));
    }

    // A basic block header with its number and name.
    private static final Pattern BLOCK =
            Pattern.compile("^bb\\.(\\d+)\\.([^:\\s]*):");
    // A conditional branch to a numbered block.
    private static final Pattern BRANCH = Pattern.compile("JCC_1 %bb\\.(\\d+)");

    // Equality tests of a register with itself that a conditional branch
    // uses. The null guard of a deoptimizing check ends in a failed-null-check block.
    private static int nullTests(String code, boolean guardsOnly) {
        Map<String, String> blocks = new HashMap<>();
        code.lines().forEach(line -> {
            Matcher m = BLOCK.matcher(line);
            if (m.find())
                blocks.put(m.group(1), m.group(2));
        });
        List<String> lines = code.lines().toList();
        int count = 0;
        for (int i = 0; i + 1 < lines.size(); i++) {
            Matcher branch = BRANCH.matcher(lines.get(i + 1));
            if (lines.get(i).contains("TEST32rr ") || lines.get(i).contains("TEST64rr "))
                if (branch.find() && (!guardsOnly
                        || blocks.getOrDefault(branch.group(1), "").contains("null_check_fail")))
                    count++;
        }
        return count;
    }

    private static void checkCast(String output, String method, boolean implicit) {
        String code = machineCode(output, method);
        Asserts.assertEQ(faultingAccesses(code), implicit ? 1L : 0L, "faulting accesses in " + method);
        Asserts.assertEQ(nullTests(code, true), implicit ? 0 : 1,
                "explicit null guards in " + method);
    }

    public static void main(String[] args) throws Exception {
        if (args.length > 1) {
            compile(args[0].equals("profiled"));
            return;
        }

        for (String mode : new String[] {"unprofiled", "profiled", "explicit"}) {
            // The explicit mode shows the branch the guard takes without the
            // permission to trap, and is the control for the guard pattern.
            boolean implicit = !mode.equals("explicit");
            List<String> flags = new ArrayList<>(List.of(
                    "-Xbootclasspath/a:" + java.nio.file.Path.of(".").toAbsolutePath(),
                    "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:-UseOnStackReplacement",
                    "-XX:+UseJeandleCompiler",
                    "-XX:" + (implicit ? "+" : "-") + "ImplicitNullChecks",
                    "-XX:CompileThreshold=1000000",
                    "-XX:+ShowCodeDetailsInExceptionMessages",
                    "-XX:CompileCommand=compileonly," + TARGET + "::castField",
                    "-XX:CompileCommand=compileonly," + TARGET + "::castLength",
                    "-XX:CompileCommand=compileonly," + TARGET + "::optional"));
            // Without implicit null checks that pass is not in the pipeline.
            // The machine code after the peephole optimizer shows the explicit
            // guard; a faulting access is only formed later, by that pass.
            flags.add("-XX:JeandleLLVMOptions=--print-after="
                    + (implicit ? "implicit-null-checks" : "peephole-opt"));
            flags.add(TARGET);
            flags.add(mode);
            flags.add("compile");

            var builder = ProcessTools.createTestJavaProcessBuilder(flags.toArray(String[]::new));
            String output = ProcessTools.executeProcess(builder).shouldHaveExitValue(0).getOutput();
            checkCast(output, "castField", implicit);
            checkCast(output, "castLength", implicit);
            Asserts.assertGT(nullTests(machineCode(output, "optional"), false), 0,
                    "explicit null test in optional (" + mode + ")");
        }
    }
}
