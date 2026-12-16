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
 */

package compiler.jeandle.checks;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
import sun.jvm.hotspot.debugger.posix.elf.ELFFileParser;

public class TestNegativeNullDisplacementCodegen {
    private static final String TARGET = TestNegativeNullDisplacement.class.getName();
    private static final String[] METHODS = {"checkedReadNegative", "checkedReadPositive"};

    private static String checkLoad(String output, String symbol, boolean positive) {
        String marker = "# Machine code for function ";
        int start = output.indexOf(marker + symbol + "(");
        Asserts.assertTrue(start >= 0, "missing ordinary machine function " + symbol);
        String function = output.substring(start, output.indexOf("# End machine code for function", start));
        String name = function.substring(marker.length(), function.indexOf(':'));
        Asserts.assertTrue(name.endsWith(".root"), name);
        var faults = function.lines().filter(s -> s.contains(" = FAULTING_OP ")).toList();
        Asserts.assertEQ(faults.size(), positive ? 1 : 0, "number of faulting operations in " + name);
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
        return name;
    }

    private static void checkFaultMap(Path object, String name, boolean positive) throws Exception {
        var elf = ELFFileParser.getParser().parse(object.toString());
        try {
            var header = elf.getHeader();
            var symbol = header.getELFSymbol(name);
            Asserts.assertNotNull(symbol, "missing ordinary target in object");
            for (int i = 0; i < header.getNumberOfSectionHeaders(); i++) {
                var section = header.getSectionHeader(i);
                if (!".llvm_faultmaps".equals(section.getName())) continue;
                Asserts.assertTrue(positive, "unexpected fault-map section in " + object);
                var data = ByteBuffer.wrap(Files.readAllBytes(object)).order(ByteOrder.LITTLE_ENDIAN);
                int offset = Math.toIntExact(section.getOffset());
                // LLVM v1 has an 8-byte header, a 16-byte function record and
                // 12-byte fault records (kind, faulting PC, handler PC).
                Asserts.assertEQ(data.get(offset), (byte) 1, "fault-map version");
                Asserts.assertEQ(data.getInt(offset + 4), 1, "number of functions");
                Asserts.assertEQ(data.getInt(offset + 16), 1, "number of faulting PCs");
                Asserts.assertEQ(data.getInt(offset + 24), 1, "FaultingLoad");
                long fault = Integer.toUnsignedLong(data.getInt(offset + 28));
                long handler = Integer.toUnsignedLong(data.getInt(offset + 32));
                Asserts.assertTrue(fault < symbol.getSize() && handler < symbol.getSize(),
                        "faulting PC and handler in " + name);
                Asserts.assertNE(fault, handler, "separate handler");
                return;
            }
        } finally {
            elf.close();
        }
        Asserts.assertFalse(positive, "missing fault-map section in " + object);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            var wb = WhiteBox.getWhiteBox();
            for (String name : METHODS) {
                var method = TestNegativeNullDisplacement.class.getDeclaredMethod(name, Object.class);
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4));
                Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4);
            }
            return;
        }
        Path dir = Files.createTempDirectory(Path.of("."), "checkedRead-");
        String boot = "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath();
        var builder = ProcessTools.createTestJavaProcessBuilder(boot, "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbatch", "-XX:-TieredCompilation",
                "-XX:+UseJeandleCompiler", "-XX:+ImplicitNullChecks", "-XX:+JeandleDumpObjects",
                "-XX:CompileCommand=compileonly," + TARGET + "::checkedRead*",
                "-XX:JeandleLLVMOptions=--print-after=implicit-null-checks",
                TestNegativeNullDisplacementCodegen.class.getName(), "compile");
        builder.directory(dir.toFile());
        String output = ProcessTools.executeProcess(builder).shouldHaveExitValue(0).getOutput();
        for (String method : METHODS) {
            String symbol = TARGET.replace('.', '_') + "_" + method;
            boolean positive = method.equals("checkedReadPositive");
            String name = checkLoad(output, symbol, positive);
            try (var files = Files.list(dir)) {
                var objects = files.filter(p -> p.getFileName().toString().startsWith(symbol + "_")
                        && p.toString().endsWith(".o")).toList();
                Asserts.assertEQ(objects.size(), 1, "one ordinary compilation of " + method);
                checkFaultMap(objects.getFirst(), name, positive);
            }
        }
    }
}
