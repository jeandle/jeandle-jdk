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
 * @test
 * @summary Live Java OSR locals carry definedness into guarded affine loops
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestOSRCheckFacts
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestOSRCheckFacts {
    private static int side;

    public static int scaled(int[] a, int n, int off) {
        int sum = a.length;
        for (int i = 0; i < n; i++) {
            side++;
            sum += a[3 * i + off];
        }
        return sum;
    }

    public static int shifted(int[] a, int offset, int n, int step) {
        if (offset < 0 || n < 0 || n > 1000000 || step < 1 || step >= 100 || n > a.length - offset) {
            return -1;
        }
        int sum = 0;
        for (int i = 0; i < n; i += step) sum += a[offset + i];
        return sum;
    }

    private static void checkEntry(int[] a, int n) {
        int before = side;
        Asserts.assertEquals(scaled(a, 0, Integer.MAX_VALUE), a.length);
        Asserts.assertEquals(side, before, "zero iterations have no effects");
        try {
            scaled(null, n, 1);
            throw new AssertionError("missing null check");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(side, before, "null fails before loop effects");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            for (boolean pea : new boolean[] {false, true}) {
                Path dir = Files.createTempDirectory(Path.of("."), "osr-facts-" + pea + "-");
                Path log = dir.resolve("compilation.xml").toAbsolutePath();
                String name = TestOSRCheckFacts.class.getName();
                var child = ProcessTools.createTestJavaProcessBuilder(
                        "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                        "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                        "-XX:+UseOnStackReplacement", "-XX:CompileThreshold=1000", "-XX:+JeandleDumpIR",
                        pea ? "-XX:+JeandleDoPEA" : "-XX:-JeandleDoPEA",
                        "-XX:+LogCompilation", "-XX:LogFile=" + log,
                        "-XX:CompileCommand=compileonly," + name + "::scaled",
                        "-XX:CompileCommand=compileonly," + name + "::shifted", name, "child");
                var output = ProcessTools.executeProcess(child.directory(dir.toFile()));
                output.shouldHaveExitValue(0).shouldContain("OSR_CHECK_FACTS_EXECUTED");
                String id = output.firstMatch("OSR_ENTRY id=(\\d+)", 1);
                Asserts.assertTrue(Pattern.compile("<uncommon_trap [^>]*reason='(?:range_check|predicate)'[^>]*compile_id='"
                        + id + "' compile_kind='osr' compiler='jeandle'[^>]*>\\s*<jvms bci='28' method='"
                        + Pattern.quote(name) + " scaled ").matcher(Files.readString(log)).find(),
                        "expected scaled iaload trap in OSR entry " + id);
            }
            return;
        }
        int n = 500000;
        int[] a = new int[3 * n + 1];
        Arrays.fill(a, 1);
        Asserts.assertEquals(scaled(a, n, 1), 4 * n + 1);
        Asserts.assertEquals(side, n);
        Asserts.assertEquals(shifted(a, 1, n, 3), (n + 2) / 3);
        Method slice = TestOSRCheckFacts.class.getDeclaredMethod("shifted", int[].class, int.class, int.class, int.class);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(slice, true), "dynamic slice OSR entry installed");
        Asserts.assertEquals(shifted(a, 1, n, 7), (n + 6) / 7);
        Method target = TestOSRCheckFacts.class.getDeclaredMethod("scaled", int[].class, int.class, int.class);
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.isMethodCompiled(target, true), "OSR entry installed");
        List<Path> dumps;
        try (var files = Files.list(Path.of(System.getProperty("user.dir")))) {
            dumps = files.filter(p -> p.getFileName().toString().startsWith(
                    TestOSRCheckFacts.class.getName().replace('.', '_') + "_scaled_"))
                    .filter(p -> p.toString().endsWith(".ll")).toList();
        }
        boolean inputSeen = false;
        boolean optimizedSeen = false;
        for (Path dump : dumps) {
            String ir = Files.readString(dump);
            if (!ir.lines().anyMatch(line -> line.startsWith("define ") && line.contains("__jeandle_osr"))) {
                continue;
            }
            if (dump.toString().endsWith("_optimized.ll")) {
                CheckLoopShape.assertVersioned(target, true);
                optimizedSeen = true;
            } else {
                String migration = ir.substring(ir.indexOf("osr_migration:"), ir.indexOf("\nosr_entry_check", ir.indexOf("osr_migration:")));
                long locals = migration.lines().filter(line -> line.contains("load atomic i32")).count();
                Asserts.assertTrue(locals >= 4, "live integer locals migrated");
                Asserts.assertEquals(migration.lines().filter(line -> line.contains("load atomic i32")
                        && line.contains("!noundef")).count(), locals, "every live integer local is defined");
                inputSeen = true;
            }
        }
        Asserts.assertTrue(inputSeen && optimizedSeen, "input and optimized OSR dumps examined");
        // Both inputs finish before a backedge, so exercise an ordinary nmethod.
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4), "compile ordinary entry");
        Asserts.assertTrue(wb.isMethodCompiled(target), "ordinary entry installed");
        checkEntry(a, n);
        wb.deoptimizeMethod(target, false);
        wb.makeMethodNotCompilable(target, -1, false);
        Asserts.assertFalse(wb.isMethodCompiled(target), "failure must start in the interpreter");
        Object[] osr = wb.getNMethod(target, true);
        System.out.println("OSR_ENTRY id=" + osr[3]);
        int before = side;
        try {
            scaled(new int[3 * (n / 2) + 1], n, 1);
            throw new AssertionError("missing OSR slow-loop range check");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertFalse(wb.isMethodCompiled(target), "ordinary entry excluded");
            Asserts.assertEquals(side, before + n / 2 + 1, "partial effects survive the failing iteration");
        }
        System.out.println("OSR_CHECK_FACTS_EXECUTED " + side);
    }
}
