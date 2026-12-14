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
 * @test id=direct
 * @summary Let one inlined field read check a profiled argument for null
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox jdk.test.whitebox.code.NMethod
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestProfiledFieldRead direct
 */

/*
 * @test id=handle
 * @summary Let an inlined method handle target check its profiled receiver for null
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox jdk.test.whitebox.code.NMethod
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestProfiledFieldRead handle
 */

package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

public class TestProfiledFieldRead {
    private static final String NAME = TestProfiledFieldRead.class.getName();
    private static final MethodHandle READ;
    private static int effects;

    static final class Cell {
        int value = 7;

        int read() {
            return value;
        }
    }

    static {
        try {
            READ = MethodHandles.lookup().findVirtual(Cell.class, "read", MethodType.methodType(int.class));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static int field(Cell cell) {
        return cell.value;
    }

    static int direct(Cell cell) {
        effects++;
        return field(cell);
    }

    static int handle(Cell cell) throws Throwable {
        effects++;
        return (int) READ.invokeExact(cell);
    }

    private static int invoke(boolean handle, Cell cell) throws Throwable {
        return handle ? handle(cell) : direct(cell);
    }

    private static void checkNull(boolean handle) throws Throwable {
        int before = effects;
        try {
            invoke(handle, null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            var trace = expected.getStackTrace();
            Asserts.assertEquals(trace[0].getMethodName(), handle ? "handle" : "field");
            Asserts.assertEquals(trace[1].getMethodName(), handle ? "invoke" : "direct");
            Asserts.assertEquals(effects, before + 1, "the store before the call must not be replayed");
        }
    }

    private static int installed(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, method.toString());
        Asserts.assertEquals(code.compiler, "jeandle");
        Asserts.assertEquals(code.comp_level, 4);
        return code.compile_id;
    }

    private static void exercise(String name) throws Throwable {
        boolean handle = name.equals("handle");
        WhiteBox wb = WhiteBox.getWhiteBox();
        Method target = TestProfiledFieldRead.class.getDeclaredMethod(name, Cell.class);
        Cell cell = new Cell();
        for (int i = 0; i < 7000; i++) {
            Asserts.assertEQ(invoke(handle, cell), 7);
        }
        Asserts.assertFalse(wb.isMethodCompiled(target));
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4));
        int id = installed(target);
        cell.value = 19;
        Asserts.assertEQ(invoke(handle, cell), 19);
        Asserts.assertEQ(installed(target), id);
        System.out.println("FIRST_NULL id=" + id);
        checkNull(handle);
        // A null_check trap may leave the entry valid until the site is hot.
        for (int i = 0; i < 32 && wb.isMethodCompiled(target); i++) {
            checkNull(handle);
        }
        Asserts.assertFalse(wb.isMethodCompiled(target), "entry invalidated after repeated nulls");
        for (int i = 0; i < 100; i++) {
            checkNull(handle);
            Asserts.assertEQ(invoke(handle, cell), 19);
        }
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4));
        int replacement = installed(target);
        Asserts.assertNE(replacement, id);
        Asserts.assertEQ(invoke(handle, cell), 19);
        Asserts.assertEQ(installed(target), replacement);
        for (int i = 0; i < 64; i++) {
            checkNull(handle);
            Asserts.assertEQ(invoke(handle, cell), 19);
        }
        Asserts.assertEQ(installed(target), replacement, "hot field check stays compiled");
        System.out.println("REINSTALLED id=" + replacement);
    }

    private static String section(String text, String start, String end) {
        int index = text.indexOf(start);
        Asserts.assertTrue(index >= 0, "missing " + start);
        return text.substring(index, text.indexOf(end, index));
    }

    private static void checkCode(Path dir, String name, String dump, boolean implicit) throws Exception {
        String root = NAME.replace('.', '_') + "_" + name + "(";
        // The method handle's argument profile is visible only after inlining.
        String before = section(dump, "IR Dump Before CheckPreparation on " + root, "\n}");
        Asserts.assertTrue(before.contains("@jeandle.argument.null.profile(ptr addrspace(1) %0, i1 true)"),
                "inlined NeverNull profile on the field base");
        Method method = TestProfiledFieldRead.class.getDeclaredMethod(name, Cell.class);
        FileCheck optimized = new FileCheck(dir.toString(), method, true, 0);
        optimized.selectFunction("define .*" + Pattern.quote(root));
        optimized.checkPattern("getelementptr .*ptr addrspace\\(1\\) %0, i64 [0-9]+");
        optimized.checkNextPattern("load atomic i32, ptr addrspace\\(1\\)");
        if (implicit) {
            optimized.checkNot("argument_null_profile_fail");
            optimized.checkPatternAnywhere("!make.implicit");
            if (Platform.isX64()) {
                String code = section(dump, "# Machine code for function " + root, "# End machine code");
                var faults = code.lines().filter(line -> line.contains("FAULTING_OP")).toList();
                Asserts.assertEQ(faults.size(), 1, "one implicit check");
                Asserts.assertTrue(faults.getFirst().contains("load unordered (s32)"), "faulting field load");
                String entry = code.substring(0, code.indexOf("FAULTING_OP"));
                Asserts.assertFalse(entry.contains("TEST64rr") || entry.contains("JCC_1"), "explicit null guard");
            }
        } else {
            optimized.checkPatternAnywhere("argument_null_profile_fail");
            optimized.checkNot("!make.implicit");
        }
        FileCheck replacement = new FileCheck(dir.toString(), method, true, 1);
        replacement.selectFunction("define .*" + Pattern.quote(root));
        replacement.checkNot("argument_null_profile_fail");
        replacement.checkNot("!make.implicit");
        if (name.equals("handle")) {
            replacement.checkPatternAnywhere("@throw_null_pointer_exception");
        }
    }

    private static void run(String name, boolean implicit, boolean fastThrow) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), name + "-");
        var flags = new ArrayList<>(List.of(
                "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+WhiteBoxAPI", "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:CompileThreshold=10000", "-XX:-UseOnStackReplacement",
                fastThrow ? "-XX:+OmitStackTraceInFastThrow" : "-XX:-OmitStackTraceInFastThrow",
                "-XX:+LogCompilation", "-XX:LogFile=compilation.xml", "-XX:+JeandleDumpIR",
                "-XX:JeandleLLVMOptions=-print-before=jeandle-check-preparation -print-after=implicit-null-checks",
                "-XX:CompileCommand=compileonly," + NAME + "::" + name,
                implicit ? "-XX:+ImplicitNullChecks" : "-XX:-ImplicitNullChecks"));
        if (name.equals("direct")) {
            flags.add("-XX:TypeProfileLevel=222");
        }
        flags.add(NAME);
        flags.add(name);
        flags.add("child");
        var child = ProcessTools.createTestJavaProcessBuilder(flags.toArray(String[]::new));
        var result = ProcessTools.executeProcess(child.directory(dir.toFile()));
        result.shouldHaveExitValue(0).shouldContain("REINSTALLED");
        checkCode(dir, name, result.getStderr(), implicit);

        String id = result.firstMatch("FIRST_NULL id=(\\d+)", 1);
        String log = Files.readString(dir.resolve("compilation.xml"));
        String firstTrap = log.lines().filter(line -> line.startsWith("<uncommon_trap ")
                && line.contains("compile_id='" + id + "'")).findFirst().orElseThrow();
        boolean expected = implicit ? firstTrap.contains("reason='null_check'")
                || (name.equals("handle") && firstTrap.contains("reason='predicate'"))
                : firstTrap.contains("reason='speculate_null_check'");
        Asserts.assertTrue(expected, firstTrap);
        if (name.equals("handle")) {
            String replacement = result.firstMatch("REINSTALLED id=(\\d+)", 1);
            Asserts.assertFalse(log.lines().anyMatch(line -> line.startsWith("<uncommon_trap ")
                    && line.contains("compile_id='" + replacement + "'")), "hot throws must stay in compiled code");
        }
        System.out.println(name + " implicit=" + implicit + " " + firstTrap);
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 2) {
            exercise(args[0]);
        } else {
            run(args[0], false, false);
            run(args[0], true, false);
            if (args[0].equals("handle")) {
                run(args[0], true, true);
            }
        }
    }
}
