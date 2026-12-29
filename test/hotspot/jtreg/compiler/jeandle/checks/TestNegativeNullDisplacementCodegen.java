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
 * @summary Check Jeandle x86 null branches and fault maps for both displacement signs
 * @requires os.family == "linux" & os.arch == "amd64"
 * @modules java.base/jdk.internal.misc
 *          jdk.hotspot.agent/sun.jvm.hotspot.debugger.posix.elf
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.checks.TestNegativeNullDisplacement
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestNegativeNullDisplacementCodegen
 * @run driver compiler.jeandle.checks.TestNegativeNullDisplacementCodegen disjoint
 */

package compiler.jeandle.checks;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
import sun.jvm.hotspot.debugger.posix.elf.ELFFileParser;

public class TestNegativeNullDisplacementCodegen {
    private static final String TARGET = TestNegativeNullDisplacement.class.getName();
    private static final String DECODED = "checkedReadNegativeDecoded";
    // A basic block header with its number and name.
    private static final Pattern BLOCK = Pattern.compile("^bb\\.(\\d+)\\.([^:\\s]*):");
    // A conditional branch to a numbered block.
    private static final Pattern BRANCH = Pattern.compile("JCC_1 %bb\\.(\\d+)");

    private static String machineCode(String output, String symbol) {
        String marker = "# Machine code for function ";
        int start = output.indexOf(marker + symbol + "(");
        Asserts.assertTrue(start >= 0, "missing ordinary machine function " + symbol);
        return output.substring(start, output.indexOf("# End machine code for function", start));
    }

    // The first line of the machine code names the root function.
    private static String rootName(String function) {
        String header = function.substring(0, function.indexOf(':'));
        String name = header.substring(header.indexOf("function ") + "function ".length());
        Asserts.assertTrue(name.endsWith(".root"), name);
        return name;
    }

    // Returns the number of faulting operations: the fault map must agree.
    private static long checkLoad(String output, String symbol, boolean positive) {
        String function = machineCode(output, symbol);
        rootName(function);
        var faults = function.lines().filter(s -> s.contains(" = FAULTING_OP ")).toList();
        Asserts.assertEQ(faults.size(), positive ? 1 : 0, "number of faulting operations in " + symbol);
        // The x86 memory operands are base, scale, index, displacement, segment.
        String load = ", 1, \\$noreg, " + (positive ? "[1-9]\\d*" : "-8")
                + ", \\$noreg :: \\(load (?:unordered )?\\(s8\\)";
        if (positive) {
            Asserts.assertTrue(Pattern.compile("FAULTING_OP 1, %bb\\.\\d+, \\d+, [^,]+" + load)
                    .matcher(faults.getFirst()).find(), "expected faulting byte load in " + function);
        } else {
            var byteLoad = Pattern.compile(load).matcher(function);
            Asserts.assertTrue(byteLoad.find(), "missing negative-displacement byte load in " + function);
            // A safepoint poll after the load also has a conditional branch.
            Asserts.assertTrue(function.substring(0, byteLoad.start()).contains("JCC_"),
                    "missing explicit null branch before byte load in " + function);
        }
        return faults.size();
    }

    // The reference is decoded from a field. With a disjoint heap base its
    // guard compares the narrow value, and the read addresses through the
    // decode: heap base, scale 8, index, displacement, segment. A null narrow
    // reference would fault below the guarded heap base page, so the read
    // must keep an explicit null branch. Returns the number of faulting
    // operations, which the fault map has to agree with.
    private static long checkDecodedLoad(String output, String symbol) {
        String function = machineCode(output, symbol);
        rootName(function);
        List<String> lines = function.lines().toList();
        var byteLoad = Pattern.compile(", 8, [^,]+, -8, \\$noreg :: \\(load (?:unordered )?\\(s8\\)");
        int load = -1;
        for (int i = 0; i < lines.size() && load < 0; i++) {
            load = byteLoad.matcher(lines.get(i)).find() ? i : -1;
        }
        Asserts.assertTrue(load >= 0, "missing negative-displacement byte load in " + function);
        Asserts.assertFalse(lines.get(load).contains("FAULTING_OP"), "faulting byte load in " + function);
        // A test followed by a conditional branch to a failed null guard.
        Map<String, String> blocks = new HashMap<>();
        for (String line : lines) {
            Matcher block = BLOCK.matcher(line);
            if (block.find()) {
                blocks.put(block.group(1), block.group(2));
            }
        }
        int guards = 0;
        for (int i = 1; i < load; i++) {
            Matcher branch = BRANCH.matcher(lines.get(i));
            if ((lines.get(i - 1).contains("TEST32rr ") || lines.get(i - 1).contains("TEST64rr "))
                    && branch.find() && blocks.getOrDefault(branch.group(1), "").contains("null_check_fail")) {
                guards++;
            }
        }
        Asserts.assertGT(guards, 0, "explicit null branches before the byte load in " + function);
        return lines.stream().filter(s -> s.contains(" = FAULTING_OP ")).count();
    }

    private static void checkFaultMap(Path object, String name, long faults) throws Exception {
        var elf = ELFFileParser.getParser().parse(object.toString());
        try {
            var header = elf.getHeader();
            var symbol = header.getELFSymbol(name);
            Asserts.assertNotNull(symbol, "missing ordinary target in object");
            for (int i = 0; i < header.getNumberOfSectionHeaders(); i++) {
                var section = header.getSectionHeader(i);
                if (!".llvm_faultmaps".equals(section.getName())) continue;
                Asserts.assertTrue(faults != 0, "unexpected fault-map section in " + object);
                var data = ByteBuffer.wrap(Files.readAllBytes(object)).order(ByteOrder.LITTLE_ENDIAN);
                int offset = Math.toIntExact(section.getOffset());
                // LLVM v1 has an 8-byte header, a 16-byte function record and
                // 12-byte fault records (kind, faulting PC, handler PC).
                Asserts.assertEQ(data.get(offset), (byte) 1, "fault-map version");
                Asserts.assertEQ(data.getInt(offset + 4), 1, "number of functions");
                Asserts.assertEquals((long) data.getInt(offset + 16), faults, "number of faulting PCs");
                for (int fault = 0; fault < faults; fault++) {
                    Asserts.assertEQ(data.getInt(offset + 24 + 12 * fault), 1, "FaultingLoad");
                    long pc = Integer.toUnsignedLong(data.getInt(offset + 28 + 12 * fault));
                    long handler = Integer.toUnsignedLong(data.getInt(offset + 32 + 12 * fault));
                    Asserts.assertTrue(pc < symbol.getSize() && handler < symbol.getSize(),
                            "faulting PC and handler in " + name);
                    Asserts.assertNE(pc, handler, "separate handler");
                }
                return;
            }
        } finally {
            elf.close();
        }
        Asserts.assertTrue(faults == 0, "missing fault-map section in " + object);
    }

    public static void main(String[] args) throws Exception {
        // The driver takes the heap mode; the child takes a command and the mode.
        if (args.length > 1) {
            var wb = WhiteBox.getWhiteBox();
            boolean disjoint = args[1].equals("disjoint");
            if (disjoint) {
                Asserts.assertEquals(System.getProperty("java.vm.compressedOopsMode"),
                        "Non-zero disjoint base", "compressed oop mode");
            }
            String[] methods = disjoint ? new String[] {DECODED}
                    : new String[] {"checkedReadNegative", "checkedReadPositive"};
            for (String name : methods) {
                var method = TestNegativeNullDisplacement.class.getDeclaredMethod(name,
                        disjoint ? TestNegativeNullDisplacement.Holder.class : Object.class);
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4));
                Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4);
            }
            return;
        }
        String mode = args.length == 0 ? "" : args[0];
        boolean disjoint = mode.equals("disjoint");
        Path dir = Files.createTempDirectory(Path.of("."), "checkedRead-");
        String boot = "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath();
        List<String> flags = new ArrayList<>(List.of(boot, "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbatch", "-XX:-TieredCompilation",
                "-XX:+UseJeandleCompiler", "-XX:+ImplicitNullChecks", "-XX:+JeandleDumpObjects"));
        if (disjoint) {
            flags.addAll(List.of("-Xmx4g", "-XX:HeapBaseMinAddress=64g"));
        }
        flags.addAll(List.of("-XX:CompileCommand=compileonly," + TARGET + "::checkedRead*",
                "-XX:JeandleLLVMOptions=--print-after=implicit-null-checks",
                TestNegativeNullDisplacementCodegen.class.getName(), "compile", mode));
        var builder = ProcessTools.createTestJavaProcessBuilder(flags.toArray(String[]::new));
        builder.directory(dir.toFile());
        String output = ProcessTools.executeProcess(builder).shouldHaveExitValue(0).getOutput();
        if (disjoint) {
            checkCompilation(output, dir, DECODED, true);
        } else {
            checkCompilation(output, dir, "checkedReadNegative", false);
            checkCompilation(output, dir, "checkedReadPositive", false);
        }
    }

    // Checks the machine code and the fault map of one ordinary compilation.
    private static void checkCompilation(String output, Path dir, String method, boolean decoded) throws Exception {
        String symbol = TARGET.replace('.', '_') + "_" + method;
        String name = rootName(machineCode(output, symbol));
        long faults = decoded ? checkDecodedLoad(output, symbol)
                : checkLoad(output, symbol, method.equals("checkedReadPositive"));
        try (var files = Files.list(dir)) {
            var objects = files.filter(p -> p.getFileName().toString().startsWith(symbol + "_")
                    && p.toString().endsWith(".o")).toList();
            Asserts.assertEQ(objects.size(), 1, "one ordinary compilation of " + method);
            checkFaultMap(objects.getFirst(), name, faults);
        }
    }
}
