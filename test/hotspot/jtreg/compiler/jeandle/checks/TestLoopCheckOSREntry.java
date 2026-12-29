/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * General Public License version 2 for more details (a copy is included
 * in the LICENSE file that accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 */

/*
 * @test
 * @summary An OSR compilation entered at a loop header that its initialization block flows into gets a loop-entry anchor
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestLoopCheckOSREntry
 */
package compiler.jeandle.checks;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestLoopCheckOSREntry {
    // The header of the loop in sum starts with iload 4 at BCI 5; its profiled branch is BCI 8.
    private static final int ENTRY_BCI = 5;
    private static final int RESUME_BCI = 8;

    private static final String STEM = TestLoopCheckOSREntry.class.getName().replace('.', '_') + "_sum";
    private static final Pattern ROOT = Pattern.compile("(?m)^define [^\\n]*@\"(?:__jeandle_osr\\.)?"
            + Pattern.quote(STEM + MethodType.methodType(int.class, Cell.class, int[].class, int.class)
                    .descriptorString()) + "\\.[0-9]+\\.root\"\\(");
    private static final String ANCHOR = "!{i1 true, i32 " + ENTRY_BCI + ", i32 " + RESUME_BCI + "}";

    static class Cell { int value; }

    // The block that initializes i precedes the header, so a compilation
    // entered at the header has an unreachable block targeting the header.
    static int sum(Cell cell, int[] a, int n) {
        int total = 0;
        for (int i = 0; i < n; i++) {
            total += cell.value + a[i];
        }
        return total;
    }

    static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "osr-entry-");
        ArrayList<String> options = new ArrayList<>(List.of(
                "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                "-XX:CompileThreshold=10000", "-XX:+JeandleDumpIR",
                "-XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckOSREntry::sum"));
        options.add(TestLoopCheckOSREntry.class.getName() + "$Worker");
        var child = ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new));
        ProcessTools.executeProcess(child.directory(dir.toFile()))
                .shouldHaveExitValue(0).shouldContain("OSR_ENTRY_ANCHOR");

        int ordinary = 0;
        int osr = 0;
        try (var files = Files.newDirectoryStream(dir, STEM + "_[0-9]*.ll")) {
            for (Path file : files) {
                if (!file.getFileName().toString().matches(Pattern.quote(STEM) + "_\\d+\\.ll")) {
                    continue;
                }
                String ir = Files.readString(file);
                String body = rootBody(ir, file);
                require(ANCHOR.equals(anchorMetadata(ir, body, file)), "open entry anchor in " + file);
                if (!body.contains("@\"__jeandle_osr.")) {
                    ordinary++;
                    continue;
                }
                osr++;
                // The null checks of cell and a are loop invariant and widen the
                // entry anchor. The optimized code must still reach the fail block
                // of that anchor: a null cell or array deoptimizes there on the
                // first iteration.
                Path optimized = Path.of(file.toString().replaceFirst("\\.ll$", "_optimized.ll"));
                String lowered = rootBody(Files.readString(optimized), optimized);
                require(Pattern.compile("(?m)^loop_anchor_fail:").matcher(lowered).find(),
                        "the OSR entry anchor absorbs a check in " + optimized);
            }
        }
        require(ordinary > 0 && osr > 0, "both entry kinds of sum");
    }

    // The text of a dump's root function, from its definition to its closing brace.
    static String rootBody(String ir, Path file) {
        Matcher definition = ROOT.matcher(ir);
        require(definition.find(), "missing root in " + file);
        int end = ir.indexOf("\n}", definition.end());
        require(end >= 0, "unterminated root in " + file);
        return ir.substring(definition.start(), end);
    }

    // The metadata node of the root function's entry anchor: "<open>, <header>, <resume>".
    static String anchorMetadata(String ir, String body, Path file) {
        Matcher branch = Pattern.compile("!jeandle\\.loop\\.anchor !(\\d+)").matcher(body);
        require(branch.find(), "entry anchor in " + file);
        Matcher node = Pattern.compile("(?m)^!" + branch.group(1) + " = (!\\{[^\\n]*\\})").matcher(ir);
        require(node.find(), "anchor metadata in " + file);
        return node.group(1);
    }

    public static class Worker {
        private static final WhiteBox WB = WhiteBox.getWhiteBox();

        public static void main(String[] args) throws Exception {
            Method method = TestLoopCheckOSREntry.class.getDeclaredMethod("sum", Cell.class, int[].class, int.class);
            Cell cell = new Cell();
            cell.value = 3;
            int[] a = new int[200000];
            int sum = 0;
            for (int i = 0; i < a.length; i++) {
                a[i] = i & 1023;
                sum += a[i];
            }
            int rounds = a.length;
            for (int i = 0; i < 6000; i++) {
                require(sum(cell, a, 2) == 7, "training result");
            }
            require(WB.enqueueMethodForCompilation(method, 4), "enqueue ordinary compilation");
            require(WB.isMethodCompiled(method), "ordinary target installed");
            WB.deoptimizeMethod(method, false);
            WB.deoptimizeMethod(method, true);
            require(WB.enqueueMethodForCompilation(method, 4, ENTRY_BCI), "enqueue OSR");
            require(WB.isMethodCompiled(method, true), "OSR target installed");
            require(WB.getMethodEntryBci(method) == ENTRY_BCI, "requested OSR entry installed");
            require(!WB.isMethodCompiled(method), "the long invocations must start in interpreter");

            int expected = rounds * cell.value + sum;
            require(sum(cell, a, rounds) == expected, "long invocation result");
            require(sum(cell, a, rounds) == expected, "second long invocation result");
            System.out.println("OSR_ENTRY_ANCHOR");
        }
    }
}
