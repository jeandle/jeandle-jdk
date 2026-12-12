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
 * @summary Coalesce polls across inlined branches and fully unrolled loops
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.utils.IRDumpParser
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver TestSafepointPollCoalescing
 */

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import compiler.jeandle.utils.IRDumpParser;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestSafepointPollCoalescing {
    static int adjust(int value) {
        int i = 0;
        while (i < 3) {
            if (value < 0) {
                value = (value * 31) ^ 0x1234;
                i++;
                continue;
            }
            value = (value * 17) ^ 0x4567;
            i++;
        }
        return value;
    }

    static int diamonds(int seed) {
        int value = adjust(seed);
        value = adjust(value + 1);
        return adjust(value ^ 0x76543210);
    }

    static int unrolled(int seed) {
        int value = seed;
        for (int i = 0; i < 4; i++) {
            value = adjust(value + i);
        }
        return value;
    }

    private static int reference(int value) {
        for (int i = 0; i < 3; i++) {
            value = value < 0 ? (value * 31) ^ 0x1234 : (value * 17) ^ 0x4567;
        }
        return value;
    }

    private static void checkProfile(String ir, String module, String mode) {
        var branch = Pattern.compile("br i1 [^\\n]+, !prof !(\\d+)").matcher(ir);
        Asserts.assertTrue(branch.find(), "missing branch profile");
        var weights = Pattern.compile("(?m)^!" + branch.group(1)
                + " = !\\{!\"branch_weights\", i32 (\\d+), i32 (\\d+)\\}").matcher(module);
        Asserts.assertTrue(weights.find(), "missing branch weights");
        long taken = Long.parseLong(weights.group(1));
        long other = Long.parseLong(weights.group(2));
        long low = Math.min(taken, other);
        long high = Math.max(taken, other);
        Asserts.assertTrue(low > 0 && (mode.equals("balanced") ? high * 9 <= low * 10 : high > low * 20),
                mode + ": unexpected " + weights.group());
        System.out.println(mode + " " + weights.group());
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            WhiteBox wb = WhiteBox.getWhiteBox();
            if (args[0].equals("balanced") || args[0].equals("biased")) {
                int period = args[0].equals("balanced") ? 2 : 100;
                for (int i = 0; i < 50_000; i++) {
                    adjust(i % period == 0 ? -1 : 0);
                }
            }
            for (String name : List.of("diamonds", "unrolled")) {
                Method method = TestSafepointPollCoalescing.class.getDeclaredMethod(name, int.class);
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), name + ": enqueue");
                Asserts.assertTrue(wb.isMethodCompiled(method), name + ": ordinary entry missing");
                Asserts.assertEquals(wb.getMethodCompilationLevel(method), 4, name + ": level");
            }
            for (int seed = -256; seed < 256; seed++) {
                int expected = reference(reference(reference(seed) + 1) ^ 0x76543210);
                Asserts.assertEquals(diamonds(seed), expected, "diamonds");
                expected = seed;
                for (int i = 0; i < 4; i++) expected = reference(expected + i);
                Asserts.assertEquals(unrolled(seed), expected, "unrolled");
            }
            System.out.println("COMPILED_SEMANTICS_OK");
            return;
        }
        for (String mode : List.of("balanced", "biased", "false", "true")) {
            boolean profile = mode.equals("balanced") || mode.equals("biased");
            // Only X86 supplies a positive misprediction penalty to TTI.
            boolean branchCuts = mode.equals("true") || (mode.equals("balanced") && Platform.isX64());
            for (int budget : new int[] {0, 32}) {
                Path log = Path.of("coalescing-" + budget + "-" + mode + ".xml").toAbsolutePath();
                List<String> cmd = new ArrayList<>(List.of(
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:+UnlockDiagnosticVMOptions",
                    "-XX:+UseJeandleCompiler", "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                    "-XX:+LogCompilation", "-XX:LogFile=" + log,
                    "-XX:JeandleLoopStripMiningIter=" + budget,
                    "-XX:CompileCommand=inline,TestSafepointPollCoalescing::adjust",
                    "-XX:CompileCommand=compileonly,TestSafepointPollCoalescing::diamonds",
                    "-XX:CompileCommand=compileonly,TestSafepointPollCoalescing::unrolled",
                    "-XX:JeandleLLVMOptions=--print-before=safepoint-poll-elimination "
                        + "--print-after=safepoint-poll-elimination "
                        + (profile ? "--print-module-scope" : "--jeandle-enable-branch-poll-coalescing=" + mode),
                    "TestSafepointPollCoalescing", mode));
                OutputAnalyzer out = ProcessTools.executeProcess(
                    ProcessTools.createLimitedTestJavaProcessBuilder(cmd));
                out.shouldHaveExitValue(0).shouldContain("COMPILED_SEMANTICS_OK");
                String xml = Files.readString(log);
                String dumps = out.getStderr();
                for (String method : List.of("diamonds", "unrolled")) {
                    String suffix = "TestSafepointPollCoalescing_" + method;
                    String before = IRDumpParser.extractNthSection(
                        dumps, "Before", "SafepointPollElimination", suffix, 0);
                    String after = IRDumpParser.extractNthSection(
                        dumps, "After", "SafepointPollElimination", suffix, 0);
                    if (profile) {
                        // Module-scope dumps include the metadata definitions.
                        int start = before.indexOf("define hotspotcc i32 @\"" + suffix);
                        String module = before;
                        before = before.substring(start, before.indexOf("\n}", start));
                        checkProfile(before, module, mode);
                        start = after.indexOf("define hotspotcc i32 @\"" + suffix);
                        after = after.substring(start, after.indexOf("\n}", start));
                    }
                    Asserts.assertTrue(IRDumpParser.countPolls(before) >= 3,
                        method + ": target did not reach pass with redundant polls");
                    if (branchCuts) {
                        Asserts.assertEquals(IRDumpParser.countPolls(after), 1,
                            method + ": must retain only the final return cut");
                    } else {
                        Asserts.assertTrue(IRDumpParser.countPolls(after) >= 3,
                            method + ": branch-local polls must remain in " + mode);
                        Asserts.assertTrue(IRDumpParser.countPolls(after) <= IRDumpParser.countPolls(before),
                            method + ": coalescing must not insert polls");
                    }
                    Asserts.assertTrue(xml.lines().anyMatch(line -> line.contains("<nmethod ")
                        && line.contains("compiler='jeandle'")
                        && line.contains("method='TestSafepointPollCoalescing " + method + " ")
                        && !line.contains("compile_kind='osr'")), method + ": Jeandle nmethod missing");
                    System.out.println("VERIFIED " + method + " budget=" + budget
                            + " mode=" + mode + " branchCuts=" + branchCuts);
                }
            }
        }
    }
}
