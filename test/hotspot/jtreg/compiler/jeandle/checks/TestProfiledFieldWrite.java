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
 * version 2 for more details.
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this code; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Drop a redundant speculative null guard for an inlined cold field store
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox jdk.test.whitebox.code.NMethod
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestProfiledFieldWrite
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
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

public class TestProfiledFieldWrite {
    private static final String NAME = TestProfiledFieldWrite.class.getName();
    private static int effects;

    static final class Cell {
        int value = 7;
    }

    static void write(Cell cell) {
        cell.value = 19;
    }

    static int direct(Cell cell) {
        effects++;
        write(cell);
        return cell.value;
    }

    private static int installed(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, method.toString());
        Asserts.assertEquals(code.compiler, "jeandle");
        Asserts.assertEquals(code.comp_level, 4);
        return code.compile_id;
    }

    private static void checkNull() {
        int before = effects;
        try {
            direct(null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(effects, before + 1, "the store before the call must not be replayed");
        }
    }

    private static void exercise() throws Throwable {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Method target = TestProfiledFieldWrite.class.getDeclaredMethod("direct", Cell.class);
        Cell cell = new Cell();
        for (int i = 0; i < 7000; i++) {
            Asserts.assertEQ(direct(cell), 19);
        }
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4));
        int id = installed(target);
        Asserts.assertEQ(direct(cell), 19);
        Asserts.assertEQ(installed(target), id);
        System.out.println("FIRST_NULL id=" + id);
        checkNull();
        for (int i = 0; i < 32 && wb.isMethodCompiled(target); i++) {
            checkNull();
        }
        Asserts.assertFalse(wb.isMethodCompiled(target), "entry invalidated after repeated nulls");
        for (int i = 0; i < 100; i++) {
            checkNull();
            Asserts.assertEQ(direct(cell), 19);
        }
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4));
        int replacement = installed(target);
        Asserts.assertNE(replacement, id);
        Asserts.assertEQ(direct(cell), 19);
        System.out.println("REINSTALLED id=" + replacement);
    }

    private static String section(String text, String start, String end) {
        int index = text.indexOf(start);
        Asserts.assertTrue(index >= 0, "missing " + start);
        return text.substring(index, text.indexOf(end, index));
    }

    private static void checkCode(Path dir, String dump) throws Exception {
        String root = NAME.replace('.', '_') + "_direct(";
        String before = section(dump, "IR Dump Before CheckPreparation on " + root, "\n}");
        Asserts.assertTrue(before.contains("@jeandle.argument.null.profile(ptr addrspace(1) %0, i1 true)"),
                "inlined NeverNull profile on the field base");
        Method method = TestProfiledFieldWrite.class.getDeclaredMethod("direct", Cell.class);
        FileCheck optimized = new FileCheck(dir.toString(), method, true, 0);
        optimized.selectFunction("define .*" + Pattern.quote(root));
        optimized.checkNot("argument_null_profile_fail");
        optimized.checkPatternAnywhere("!make.implicit");
        optimized.checkPatternAnywhere("store atomic i32 .*ptr addrspace\\(1\\)");
        if (Platform.isX64()) {
            String code = section(dump, "# Machine code for function " + root, "# End machine code");
            var faults = code.lines().filter(line -> line.contains("FAULTING_OP")).toList();
            Asserts.assertEQ(faults.size(), 1, "one implicit check");
            Asserts.assertTrue(faults.getFirst().contains("store unordered (s32)"), "faulting field store");
            String entry = code.substring(0, code.indexOf("FAULTING_OP"));
            Asserts.assertFalse(entry.contains("TEST64rr") || entry.contains("JCC_1"), "explicit null guard");
        }
    }

    private static void run() throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "fieldwrite-");
        var flags = new ArrayList<>(List.of(
                "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+WhiteBoxAPI", "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:CompileThreshold=10000", "-XX:-UseOnStackReplacement",
                "-XX:-OmitStackTraceInFastThrow", "-XX:+LogCompilation", "-XX:LogFile=compilation.xml",
                "-XX:+JeandleDumpIR",
                "-XX:JeandleLLVMOptions=-print-before=jeandle-check-preparation -print-after=implicit-null-checks",
                "-XX:CompileCommand=compileonly," + NAME + "::direct",
                "-XX:+ImplicitNullChecks", "-XX:TypeProfileLevel=222"));
        flags.add(NAME);
        flags.add("child");
        var child = ProcessTools.createTestJavaProcessBuilder(flags.toArray(String[]::new));
        var result = ProcessTools.executeProcess(child.directory(dir.toFile()));
        result.shouldHaveExitValue(0).shouldContain("REINSTALLED");
        checkCode(dir, result.getStderr());
        String id = result.firstMatch("FIRST_NULL id=(\\d+)", 1);
        String log = Files.readString(dir.resolve("compilation.xml"));
        String firstTrap = log.lines().filter(line -> line.startsWith("<uncommon_trap ")
                && line.contains("compile_id='" + id + "'")).findFirst().orElseThrow();
        Asserts.assertTrue(firstTrap.contains("reason='null_check'"), firstTrap);
        System.out.println("direct implicit " + firstTrap);
    }

    public static void main(String[] args) throws Throwable {
        if (args.length == 1 && args[0].equals("child")) {
            exercise();
        } else {
            run();
        }
    }
}
