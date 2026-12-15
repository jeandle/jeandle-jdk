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
 * @summary Check faulting loads with unscaled, zero-based and disjoint compressed references
 * @requires os.family == "linux" & os.arch == "amd64"
 * @modules java.base/jdk.internal.misc jdk.hotspot.agent/sun.jvm.hotspot.debugger.posix.elf
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestDecodedNullGuardCodegen unscaled
 * @run driver compiler.jeandle.checks.TestDecodedNullGuardCodegen zero
 * @run driver compiler.jeandle.checks.TestDecodedNullGuardCodegen shift4
 * @run driver compiler.jeandle.checks.TestDecodedNullGuardCodegen disjoint
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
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

/**
 * A field load can carry its null check in a zero-base mode, even
 * when the machine instruction compares only the low 32 bits of the address.
 * With a protected heap base, an indexed field load can carry the guard
 * of a narrow value. Explicit branches still compare the narrow value.
 * The loop variable of a list walk is merged from decoded
 * values and is compared in the narrow form with a heap base register only.
 */
public class TestDecodedNullGuardCodegen {
    private static final String TARGET = TestDecodedNullGuardCodegen.class.getName();
    private static final String PREFIX = TARGET.replace('.', '_') + "_";
    // The shift of a decode that is not folded into a memory operand.
    private static final Pattern DECODE_SHIFT =
            Pattern.compile("SHL64ri .*tied-def.* [34],");

    static class Box {
        Box first;
        int value;
    }

    static Box head;

    // Both the receiver and the decoded field are dereferenced right after
    // their guard: the access is the faulting check of the receiver's guard
    // in every heap mode. A protected heap base also permits an indexed
    // faulting load for the decoded field.
    static int chain(Box holder) {
        return holder.first.value;
    }

    static int optional(Box holder) {
        Box b = holder.first;
        return b == null ? -1 : b.value;
    }

    // A reference load can use the same register for the old address and
    // the next narrow reference. The two values have separate last uses.
    static int deep(Box holder) {
        return holder.first.first.value;
    }

    // The address of the first field also feeds a later read.
    static int shared(Box holder) {
        Box b = holder.first;
        return b.first.value + b.value;
    }

    // Independent receivers make both comparisons available at method entry.
    // Each load can carry its own null check and recovery state.
    static int fields(Box a, Box b) {
        return a.value + b.value;
    }

    static int lengthAndField(int[] a, Box b) {
        return a.length + b.value;
    }

    // The loop variable is merged from decoded values.
    static int walk() {
        int sum = 0;
        for (Box node = head; node != null; node = node.first) {
            sum += node.value;
        }
        return sum;
    }

    private static void compile(String mode) throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        String expectedMode = switch (mode) {
            case "unscaled" -> "32-bit";
            case "zero", "shift4" -> "Zero based";
            case "disjoint" -> "Non-zero disjoint base";
            default -> throw new IllegalArgumentException(mode);
        };
        Asserts.assertEquals(System.getProperty("java.vm.compressedOopsMode"),
                expectedMode, "compressed oop mode");
        Asserts.assertEquals(wb.getIntVMFlag("ObjectAlignmentInBytes"),
                mode.equals("shift4") ? 16L : 8L, "object alignment");
        Box holder = new Box();
        holder.first = new Box();
        holder.first.value = 7;
        holder.first.first = new Box();
        holder.first.first.value = 13;
        head = holder;
        Method chain = TestDecodedNullGuardCodegen.class.getDeclaredMethod("chain", Box.class);
        Method optional = TestDecodedNullGuardCodegen.class.getDeclaredMethod("optional", Box.class);
        Method deep = TestDecodedNullGuardCodegen.class.getDeclaredMethod("deep", Box.class);
        Method shared = TestDecodedNullGuardCodegen.class.getDeclaredMethod("shared", Box.class);
        Method fields = TestDecodedNullGuardCodegen.class.getDeclaredMethod("fields", Box.class, Box.class);
        Method lengthAndField = TestDecodedNullGuardCodegen.class.getDeclaredMethod("lengthAndField",
                int[].class, Box.class);
        for (Method method : new Method[] {
                chain, optional, deep, shared, fields, lengthAndField,
                TestDecodedNullGuardCodegen.class.getDeclaredMethod("walk")}) {
            Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
            Asserts.assertTrue(wb.isMethodCompiled(method), method.toString());
        }
        Asserts.assertEquals(chain(holder), 7);
        Asserts.assertEquals(optional(holder), 7);
        Asserts.assertEquals(optional(new Box()), -1);
        Asserts.assertEquals(deep(holder), 13);
        wb.fullGC();
        Asserts.assertTrue(wb.isMethodCompiled(deep), "deep compiled after GC");
        Asserts.assertEquals(deep(holder), 13);
        try {
            deep(holder.first);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "deep");
            Asserts.assertTrue(expected.getMessage().contains("\"value\""), expected.getMessage());
        }
        Asserts.assertEquals(shared(holder), 20);
        Asserts.assertEquals(walk(), 20);
        Asserts.assertEquals(fields(holder, holder.first), 7);
        Asserts.assertEquals(lengthAndField(new int[5], holder.first), 12);
        try {
            fields(holder, null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "fields");
        }
        try {
            lengthAndField(null, null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertTrue(expected.getMessage().contains("array length"), expected.getMessage());
        }
        try {
            chain(new Box());
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "chain");
            Asserts.assertTrue(expected.getMessage().contains("\"value\""), expected.getMessage());
        }
        // The null receiver takes the faulting guard of the compiled code.
        Asserts.assertTrue(wb.isMethodCompiled(chain), "chain compiled");
        try {
            chain(null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "chain");
            Asserts.assertTrue(expected.getMessage().contains("\"first\""), expected.getMessage());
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
    private static final Pattern FAULTING_BRANCH = Pattern.compile("JCC_1 %bb\\.(\\d+)");

    // The first line of the machine code names the root function, which is
    // the ELF symbol of the dump.
    private static String rootName(String code) {
        String header = code.substring(0, code.indexOf('\n'));
        String name = header.substring(header.indexOf("function ") + "function ".length(),
                header.indexOf(':'));
        Asserts.assertTrue(name.startsWith(PREFIX) && name.endsWith(".root"), name);
        return name;
    }

    // A test that branches to a failed null guard. The null-safe decode
    // of a heap base register can select instead of branching.
    private static int explicitGuards(String code, String test) {
        int count = 0;
        Map<String, String> blocks = new HashMap<>();
        code.lines().forEach(line -> {
            Matcher m = BLOCK.matcher(line);
            if (m.find())
                blocks.put(m.group(1), m.group(2));
        });
        List<String> lines = code.lines().toList();
        for (int i = 0; i + 1 < lines.size(); i++) {
            Matcher branch = FAULTING_BRANCH.matcher(lines.get(i + 1));
            if (lines.get(i).contains(test + " ") && branch.find()
                    && blocks.getOrDefault(branch.group(1), "").contains("null_check_fail"))
                count++;
        }
        return count;
    }

    private static long narrowTests(String code) {
        return code.lines().filter(line -> line.contains("TEST32rr ")).count();
    }

    private static int checkChain(String code, int accesses, boolean shift4) {
        // The receiver is a wide argument: its guard takes the faulting form
        // in every mode. A shift by four does not fit the address scale.
        // The selector can use its flags directly for the null branch.
        int expected = accesses - (shift4 ? explicitGuards(code, "SHL64ri") : 0);
        Asserts.assertTrue(expected >= 1, "the receiver has a faulting load");
        Asserts.assertEQ(faultingAccesses(code), (long) expected, "faulting accesses in chain");
        Asserts.assertEquals(code.contains("CMOV"), false, "no null-safe decode");
        Asserts.assertEquals(explicitGuards(code, "TEST32rr"), 0,
                "explicit guard of the decoded field");
        Asserts.assertEQ(narrowTests(code), 0L, "narrow tests in chain");
        Asserts.assertEquals(DECODE_SHIFT.matcher(code).find(), shift4,
                "the scale of a field address is limited to eight");
        return expected;
    }

    private static void checkWalk(String code, boolean disjoint, boolean unscaled) {
        Asserts.assertEquals(code.contains("CMOV"), false, "no null-safe decode in the walk");
        if (!disjoint) {
            // The loop variable stays wide: shifting it is all its decode costs.
            Asserts.assertEquals(DECODE_SHIFT.matcher(code).find(), !unscaled, "wide loop variable");
            return;
        }
        Asserts.assertEquals(DECODE_SHIFT.matcher(code).find(), false,
                "the decode of the loop variable is folded into the addressing");
        Asserts.assertTrue(narrowTests(code) >= 2, "narrow loop tests");
    }

    // LLVM v1 has an 8-byte header, a 16-byte function record and 12-byte
    // fault records. A compiled method without a faulting access has no section.
    private static void checkFaultMap(List<Path> objects, String name, int expected)
            throws Exception {
        String prefix = name.substring(0, name.indexOf('(')) + "_";
        List<Path> dumps = objects.stream()
                .filter(p -> p.getFileName().toString().startsWith(prefix))
                .toList();
        Asserts.assertEQ(dumps.size(), 1, "one ordinary compilation of " + name);
        Path object = dumps.getFirst();
        var elf = ELFFileParser.getParser().parse(object.toString());
        try {
            var header = elf.getHeader();
            var symbol = header.getELFSymbol(name);
            Asserts.assertNotNull(symbol, "missing " + name);
            for (int i = 0; i < header.getNumberOfSectionHeaders(); i++) {
                var section = header.getSectionHeader(i);
                if (!".llvm_faultmaps".equals(section.getName())) {
                    continue;
                }
                var data = ByteBuffer.wrap(Files.readAllBytes(object)).order(ByteOrder.LITTLE_ENDIAN);
                int offset = Math.toIntExact(section.getOffset());
                Asserts.assertEQ(data.get(offset), (byte) 1, "fault-map version");
                Asserts.assertEQ(data.getInt(offset + 4), 1, "number of functions");
                Asserts.assertEQ(data.getInt(offset + 16), expected, "number of faulting PCs");
                for (int fault = 0; fault < expected; fault++) {
                    long pc = Integer.toUnsignedLong(data.getInt(offset + 28 + 12 * fault));
                    long handler = Integer.toUnsignedLong(data.getInt(offset + 32 + 12 * fault));
                    Asserts.assertTrue(pc < symbol.getSize() && handler < symbol.getSize(),
                            "faulting PC and handler in " + name);
                }
                return;
            }
            Asserts.assertEQ(expected, 0, "fault-map entries of " + name);
        } finally {
            elf.close();
        }
    }

    public static void main(String[] args) throws Exception {
        boolean disjoint = args[0].equals("disjoint");
        boolean unscaled = args[0].equals("unscaled");
        boolean shift4 = args[0].equals("shift4");
        if (args.length > 1) {
            compile(args[0]);
            return;
        }

        Path dir = Files.createTempDirectory(Path.of("."), "decoded-guard-");
        List<String> flags = new ArrayList<>(List.of(
                "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(),
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler", "-XX:+ImplicitNullChecks",
                "-XX:+JeandleDumpObjects", "-XX:+ShowCodeDetailsInExceptionMessages",
                unscaled ? "-Xmx512m" : "-Xmx4g",
                "-XX:+UseCompressedOops", "-XX:ObjectAlignmentInBytes=" + (shift4 ? 16 : 8),
                "-XX:HeapBaseMinAddress=" + (disjoint ? "64g" : "1g"),
                "-XX:CompileCommand=compileonly," + TARGET + "::chain",
                "-XX:CompileCommand=compileonly," + TARGET + "::optional",
                "-XX:CompileCommand=compileonly," + TARGET + "::deep",
                "-XX:CompileCommand=compileonly," + TARGET + "::shared",
                "-XX:CompileCommand=compileonly," + TARGET + "::fields",
                "-XX:CompileCommand=compileonly," + TARGET + "::lengthAndField",
                "-XX:CompileCommand=compileonly," + TARGET + "::walk"));
        flags.add("-XX:JeandleLLVMOptions=--print-after=implicit-null-checks");
        flags.add(TARGET);
        flags.add(args[0]);
        flags.add("compile");

        var builder = ProcessTools.createTestJavaProcessBuilder(flags.toArray(String[]::new));
        builder.directory(dir.toFile());
        String output = ProcessTools.executeProcess(builder).shouldHaveExitValue(0).getOutput();
        String chain = machineCode(output, "chain");
        int chainFaults = checkChain(chain, 2, shift4);
        checkWalk(machineCode(output, "walk"), disjoint, unscaled);
        String optional = machineCode(output, "optional");
        String deep = machineCode(output, "deep");
        int deepFaults = checkChain(deep, 3, shift4);
        if (!shift4) {
            Asserts.assertTrue(narrowTests(optional) >= 1, "explicit null check uses a narrow comparison");
        }
        Asserts.assertEquals(DECODE_SHIFT.matcher(optional).find(), shift4,
                "optional field decode uses a legal scale");

        try (var files = Files.list(dir)) {
            List<Path> objects = files.filter(p -> p.getFileName().toString().startsWith(PREFIX))
                    .filter(p -> p.toString().endsWith(".o")).toList();
            checkFaultMap(objects, rootName(chain), chainFaults);
            checkFaultMap(objects, rootName(optional), 1);
            checkFaultMap(objects, rootName(deep), deepFaults);
            checkFaultMap(objects, rootName(machineCode(output, "fields")), 2);
            checkFaultMap(objects, rootName(machineCode(output, "lengthAndField")), 2);
            checkFaultMap(objects, rootName(machineCode(output, "walk")), 0);
        }
    }
}
