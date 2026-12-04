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
 *
 */

/**
 * @test
 * @summary Share the next inline round between CHA and profile targets at a real VM bytecode budget
 * @requires vm.debug == true
 * @library /test/lib /
 * @modules jdk.jdeps/com.sun.tools.classfile
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.TestInlineMixedBudget
 */

package compiler.jeandle;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.sun.tools.classfile.ClassFile;
import com.sun.tools.classfile.Code_attribute;
import com.sun.tools.classfile.Instruction;
import com.sun.tools.classfile.Opcode;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestInlineMixedBudget {
    private static final String CLASS = TestInlineMixedBudget.class.getName();
    private static volatile Object coldReceiver;
    private static volatile int sink;

    interface Op {
        int apply(int value);
    }

    static final class A implements Op {
        public int apply(int value) {
            return value * 31 + 7;
        }
    }

    static final class BHot implements Op {
        public int apply(int value) {
            return value * 17 + 3;
        }
    }

    static final class BCold implements Op {
        public int apply(int value) {
            return value * 19 - 5;
        }
    }

    static int helper(Op b, Op a, int value) {
        return b.apply(value) + a.apply(value);
    }

    static int root(Op b, A a, int value) {
        return helper(b, a, value);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            runWorkload();
            return;
        }

        Code_attribute rootCode = code(TestInlineMixedBudget.class, "root");
        Code_attribute helperCode = code(TestInlineMixedBudget.class, "helper");
        int r = rootCode.code_length;
        int h = helperCode.code_length;
        int a = code(A.class, "apply").code_length;
        int b = code(BHot.class, "apply").code_length;
        int limit = Math.max(r + h, Math.max(h + a, h + b)) + 1;
        Asserts.assertTrue(limit <= h + a + b,
                "fixture must allow either target, but not both: R=" + r + " H=" + h + " A=" + a + " B=" + b);
        List<Integer> invokeBCIs = new ArrayList<>();
        for (Instruction instruction : helperCode.getInstructions()) {
            if (instruction.getOpcode() == Opcode.INVOKEINTERFACE) {
                invokeBCIs.add(instruction.getPC());
            }
        }
        Asserts.assertEquals(invokeBCIs.size(), 2, "helper must contain exactly the B and A dispatches");
        System.out.println("BUDGET R=" + r + " H=" + h + " A=" + a + " B=" + b + " limit=" + limit);
        for (String mode : List.of("off", "converged")) {
            runChild(mode, limit, invokeBCIs.get(0), invokeBCIs.get(1));
        }
    }

    private static Code_attribute code(Class<?> holder, String name) throws Exception {
        String resource = "/" + holder.getName().replace('.', '/') + ".class";
        try (InputStream input = holder.getResourceAsStream(resource)) {
            Asserts.assertNotNull(input, resource);
            ClassFile classFile = ClassFile.read(input);
            for (com.sun.tools.classfile.Method method : classFile.methods) {
                if (method.getName(classFile.constant_pool).equals(name)) {
                    return (Code_attribute) method.attributes.get("Code");
                }
            }
        }
        throw new AssertionError("missing method " + holder.getName() + "::" + name);
    }

    private static void runChild(String mode, int limit, int bBCI, int aBCI) throws Exception {
        Path dumps = Files.createTempDirectory(Path.of("."), "mixed-budget-" + mode + "-").toAbsolutePath();
        OutputAnalyzer output = ProcessTools.executeProcess(
                ProcessTools.createLimitedTestJavaProcessBuilder(
                        "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                        "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch",
                        "-XX:CompileThreshold=1000000", "-XX:+ClipInlining",
                        "-XX:DesiredMethodLimit=" + limit, "-XX:JeandleNodeCountInliningCutoff=1000000",
                        "-XX:MaxInlineSize=1000", "-XX:FreqInlineSize=1000",
                        "-XX:+JeandlePrintInlineTree", "-XX:+JeandleDumpIR", "-XX:+JeandleRecordVMCallbacks",
                        "-XX:JeandleDumpDirectory=" + dumps, "-Xlog:jeandle=debug",
                        "-XX:JeandleLLVMOptions=-jeandle-inline-pea=" + mode + " -print-after=recover-type-info",
                        "-XX:CompileCommand=quiet", "-XX:CompileCommand=compileonly," + CLASS + "::root",
                        "-XX:CompileCommand=inline," + CLASS + "::helper", CLASS, "run"));
        Files.writeString(dumps.resolve("child.log"), output.getOutput());
        output.shouldHaveExitValue(0);
        output.shouldContain("BUDGET-TARGET-COMPILED");
        output.shouldContain("BUDGET-VERIFIED");
        output.shouldMatch("profile_devirt_candidate: caller=helper bci=" + bBCI
                + " receiver=.*\\$BHot target=apply count=[1-9][0-9]* total=[1-9][0-9]* morphism=1");

        List<String> tree = inlineTree(output.getOutput());
        Asserts.assertTrue(tree.stream().anyMatch(line -> line.contains("::helper") && !line.contains("[failed:")),
                "root must inline helper\n" + tree);
        Asserts.assertTrue(tree.stream().anyMatch(line -> line.contains("$BHot::apply") && !line.contains("[failed:")),
                "the earlier profile target must win the shared budget\n" + tree);
        Asserts.assertTrue(tree.stream().anyMatch(line -> line.contains("$A::apply")
                && line.contains("[failed: size > DesiredMethodLimit]")),
                "the later CHA target must be rejected by the real VM bytecode budget\n" + tree);

        String callbacks = Files.readString(onlyDump(dumps, ".cblog"));
        Matcher cha = requireMatch(callbacks,
                "(?m)^GetCHAOptInfo (\\d+) \\d+ \\d+ ([1-9]\\d*) (?:true|false) 3 -1 = \\([^,]+, (\\d+), [^,]+, \"[^\"]*\\$A_apply[^\"]*\"\\)$");
        String helperMethod = cha.group(1);
        String aMethod = cha.group(3);
        Matcher profile = requireMatch(callbacks,
                "(?m)^GetProfileDevirtualizationInfo " + helperMethod + " \\d+ \\d+ " + bBCI
                        + " 3 = \\(\\((\\d+), (\\d+), ([1-9]\\d*), \"[^\"]*\\$BHot_apply[^\"]*\"\\).*$");
        String bMethod = profile.group(2);
        requireMatch(callbacks, "(?m)^IsOkToInline 0 " + bBCI + " " + bMethod + " = true$");
        requireMatch(callbacks, "(?m)^RecordInlineResult 0 " + bBCI + " " + bMethod + " 0 = true$");
        requireMatch(callbacks, "(?m)^IsOkToInline 0 " + aBCI + " " + aMethod + " = false$");

        String inlinees = Files.readString(onlyDump(dumps, "_inline_callees.ll"));
        String helperIR = functions(inlinees, "_helper(").get(0);
        assertReceiverOrder(helperIR);
        for (String line : dispatches(helperIR)) {
            Matcher group = requireMatch(line, "\\) #(\\d+) ");
            String attributes = requireMatch(inlinees,
                    "(?m)^attributes #" + group.group(1) + " = \\{([^\\n]*)\\}$").group(1);
            Asserts.assertFalse(attributes.contains("monomorphic-target"),
                    "helper dispatch must initially be virtual: " + line);
        }
        Asserts.assertTrue(functions(output.getOutput(), "_root(").stream().anyMatch(ir -> {
            if (dispatches(ir).size() != 2 || !ir.lines().findFirst().orElseThrow().contains("java-klass-exact")) {
                return false;
            }
            assertReceiverOrder(ir);
            return true;
        }), "missing root cleanup IR with B before A and the propagated exact A receiver\n" + output.getOutput());
        System.out.println("BUDGET-ORACLE mode=" + mode + " dumps=" + dumps);
    }

    private static List<String> inlineTree(String output) {
        List<String> lines = output.lines().toList();
        for (int i = 0; i + 1 < lines.size(); i++) {
            if (lines.get(i).equals("Jeandle inline tree:") && lines.get(i + 1).contains("TestInlineMixedBudget::root")) {
                List<String> tree = new ArrayList<>();
                tree.add(lines.get(++i));
                while (++i < lines.size()) {
                    String line = lines.get(i);
                    if (!(line.startsWith("`- ") || line.startsWith("|- ")
                            || line.startsWith("   ") || line.startsWith("|  "))) {
                        break;
                    }
                    tree.add(line);
                }
                return tree;
            }
        }
        throw new AssertionError("missing root Jeandle inline tree\n" + output);
    }

    private static Path onlyDump(Path directory, String suffix) throws Exception {
        try (Stream<Path> files = Files.list(directory)) {
            List<Path> matches = files.filter(path -> path.getFileName().toString().endsWith(suffix)).toList();
            Asserts.assertEquals(matches.size(), 1, "expected one root compilation artifact: " + matches);
            return matches.get(0);
        }
    }

    private static Matcher requireMatch(String text, String pattern) {
        Matcher matcher = Pattern.compile(pattern).matcher(text);
        Asserts.assertTrue(matcher.find(), "missing pattern " + pattern + "\n" + text);
        return matcher;
    }

    private static List<String> functions(String text, String name) {
        List<String> result = new ArrayList<>();
        StringBuilder current = null;
        for (String line : text.lines().toList()) {
            if (line.startsWith("define ") && line.contains(name)) {
                current = new StringBuilder();
            }
            if (current != null) {
                current.append(line).append('\n');
                if (line.equals("}")) {
                    result.add(current.toString());
                    current = null;
                }
            }
        }
        return result;
    }

    private static List<String> dispatches(String ir) {
        return ir.lines().filter(line -> line.contains("invoke hotspotcc i32 @") && line.contains("$Op_apply(")).toList();
    }

    private static void assertReceiverOrder(String ir) {
        String header = ir.lines().findFirst().orElseThrow();
        Matcher args = Pattern.compile("%[-a-zA-Z$._0-9]+").matcher(header);
        Asserts.assertTrue(args.find(), header);
        String b = args.group();
        Asserts.assertTrue(args.find(), header);
        String a = args.group();
        List<String> calls = dispatches(ir);
        Asserts.assertEquals(calls.size(), 2, ir);
        Asserts.assertTrue(calls.get(0).contains("ptr addrspace(1) " + b + ","), "B must precede A\n" + ir);
        Asserts.assertTrue(calls.get(1).contains("ptr addrspace(1) " + a + ","), "A must follow B\n" + ir);
    }

    private static void runWorkload() throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        A a = new A();
        BHot b = new BHot();
        coldReceiver = new BCold();
        Method rootMethod = TestInlineMixedBudget.class.getDeclaredMethod("root", Op.class, A.class, int.class);
        Method helperMethod = TestInlineMixedBudget.class.getDeclaredMethod("helper", Op.class, Op.class, int.class);
        wb.markMethodProfiled(helperMethod);
        for (int i = 0; i < 20_000; i++) {
            Asserts.assertEquals(helper(b, a, i), i * 48 + 10);
        }
        for (int i = 0; i < 32; i++) {
            Asserts.assertEquals(root(b, a, i), i * 48 + 10);
        }
        Asserts.assertFalse(wb.isMethodCompiled(helperMethod), "train the helper in the interpreter");
        Asserts.assertFalse(wb.isMethodCompiled(rootMethod), "compile the root only after training");
        Asserts.assertTrue(wb.enqueueMethodForCompilation(rootMethod, 4), "enqueue the normal root entry");
        Asserts.assertTrue(wb.isMethodCompiled(rootMethod), "root must have a normal compiled entry");
        Asserts.assertEquals(wb.getMethodCompilationLevel(rootMethod), 4, "root compilation level");
        System.out.println("BUDGET-TARGET-COMPILED");
        int digest = 0;
        for (int i = 0; i < 20_000; i++) {
            int value = i * 0x9e3779b9;
            int actual = root(b, a, value);
            Asserts.assertEquals(actual, value * 48 + 10);
            digest = digest * 31 + actual;
        }
        sink = digest;
        Asserts.assertTrue(wb.isMethodCompiled(rootMethod), "the asserted calls must retain their compiled root");
        Asserts.assertFalse(wb.isMethodCompiled(helperMethod), "the helper must remain inlined or interpreted");
        System.out.println("BUDGET-VERIFIED digest=" + sink);
    }
}
