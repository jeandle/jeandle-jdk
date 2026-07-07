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
 * @summary Check Jeandle jsr/ret translation, inlining, side effects and OSR boundaries
 * @library /test/lib
 * @modules java.xml
 * @build jdk.test.whitebox.WhiteBox
 * @compile JsrRet.jasm TestJsrRet.java
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify roots
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify osr
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify osr-reject
 * @run main/othervm -Xint -Xverify:all compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet refused
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify refused
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify deopt-first
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet verify deopt-second
 * @run driver compiler.jeandle.bytecodeTranslate.jsr.TestJsrRet inline-driver
 */

package compiler.jeandle.bytecodeTranslate.jsr;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathFactory;
import org.w3c.dom.Document;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestJsrRet {
    private static final String FIXTURE = JsrRet.class.getName();
    private static final String DRIVER = TestJsrRet.class.getName();

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("verify")) {
            verify(args[1]);
            return;
        }
        if (args.length == 1 && args[0].equals("inline-driver")) {
            runInlineTest(false);
            runInlineTest(true);
            return;
        }
        if (args.length == 1 && args[0].equals("inline")) {
            checkInlineAndRoot();
            return;
        }
        if (args.length == 1 && args[0].startsWith("osr")) {
            checkOsr(args[0].equals("osr-reject"));
            return;
        }
        if (args.length == 1 && args[0].equals("refused")) {
            Asserts.assertEquals(JsrRet.aliasedReturn(41), 42);
            return;
        }
        if (args.length == 1 && args[0].startsWith("deopt-")) {
            checkDeopt(args[0].equals("deopt-first"));
            return;
        }
        Asserts.assertEquals(JsrRet.simple(5), 15);
        Asserts.assertEquals(JsrRet.twoCallSites(20, true), 31);
        Asserts.assertEquals(JsrRet.twoCallSites(20, false), 32);
        Asserts.assertEquals(JsrRet.sharedContinuation(false), 10);
        Asserts.assertEquals(JsrRet.sharedContinuation(true), 20);
        Asserts.assertEquals(JsrRet.nested(1), 111);
        Asserts.assertEquals(JsrRet.loopInSubroutine(0), 0);
        Asserts.assertEquals(JsrRet.loopInSubroutine(7), 7);
        Asserts.assertEquals(JsrRet.loopCallsSubroutine(0), 0);
        Asserts.assertEquals(JsrRet.loopCallsSubroutine(5), 10);
        Asserts.assertEquals(JsrRet.wideJsr(3), 23);
        Asserts.assertEquals(JsrRet.wideRet(3), 33);
        // Resolve the exception path before measuring it: the first -Xcomp version can
        // deopt at the unresolved allocation even though it has an installation record.
        JsrRet.exceptionFinally(true);
        Method exceptional = JsrRet.class.getDeclaredMethod("exceptionFinally", boolean.class);
        compile(exceptional);
        Asserts.assertEquals(JsrRet.exceptionFinally(false), 11);
        Asserts.assertEquals(JsrRet.exceptionFinally(true), -1);
        checkCompiled(exceptional);
        checkHandlerEntries(new RuntimeException());
        checkLockedExits();
    }

    private static void checkOsr(boolean reject) throws Exception {
        String name = reject ? "loopInSubroutine" : "loopCallsSubroutine";
        Method m = JsrRet.class.getDeclaredMethod(name, int.class);
        WhiteBox wb = WhiteBox.getWhiteBox();
        // The two loop headers in JsrRet.jasm are at BCI 10 and BCI 4, respectively.
        wb.enqueueMethodForCompilation(m, 4, reject ? 10 : 4);
        if (reject) {
            Asserts.assertEquals(JsrRet.loopInSubroutine(2_000_000), 2_000_000);
            Asserts.assertFalse(wb.isMethodCompilable(m, 4, true), "expected an OSR-only refusal");
            compile(m);
            Asserts.assertEquals(JsrRet.loopInSubroutine(7), 7);
        } else {
            Asserts.assertEquals(JsrRet.loopCallsSubroutine(2_000_000), 4_000_000);
            Asserts.assertEquals(wb.getMethodCompilationLevel(m, true), 4, "missing OSR code");
        }
    }

    private static int lockVisits;

    public static void checkLock() {
        Asserts.assertTrue(Thread.holdsLock(JsrRet.class), "lost method monitor inside jsr");
        lockVisits++;
    }

    private static void checkLockedExits() throws Exception {
        RuntimeException expected = new RuntimeException();
        JsrRet.lockedFinally(null);
        Asserts.assertFalse(Thread.holdsLock(JsrRet.class), "monitor still held after return");
        try {
            JsrRet.lockedFinally(expected);
            throw new AssertionError("expected exceptional exit");
        } catch (RuntimeException actual) {
            Asserts.assertTrue(actual == expected, "exception identity changed");
        }
        Asserts.assertFalse(Thread.holdsLock(JsrRet.class), "monitor still held after throw");
        Asserts.assertEquals(lockVisits, 2, "both exits must visit the subroutine");
        checkCompiled(JsrRet.class.getDeclaredMethod("lockedFinally", RuntimeException.class));
    }

    private static Method activeCaller;
    private static int deopts;

    private static int deoptCaller(boolean first) {
        return JsrRet.deoptBeforeRet(first);
    }

    // Interpreted and not inlined: the active compiled caller is still on the stack.
    public static void deoptPoint() {
        if (activeCaller != null) {
            WhiteBox wb = WhiteBox.getWhiteBox();
            Asserts.assertGreaterThan(wb.deoptimizeMethod(activeCaller), 0, "target not installed");
            Asserts.assertTrue(wb.isFrameDeoptimized(2), "no active deoptimized frame at the call");
            deopts++;
        }
    }

    private static void checkDeopt(boolean first) throws Exception {
        for (int i = 0; i < 100; i++) {
            deoptCaller((i & 1) == 0);
        }
        Method caller = TestJsrRet.class.getDeclaredMethod("deoptCaller", boolean.class);
        compile(caller);
        int before = JsrRet.hits;
        activeCaller = caller;
        int result = deoptCaller(first);
        activeCaller = null;
        Asserts.assertEquals(result, first ? 11 : 22, "ret resumed at the wrong call site");
        Asserts.assertEquals(JsrRet.hits, before + 1, "jsr side effect lost or replayed");
        Asserts.assertEquals(deopts, 1, "checkpoint skipped or replayed");
    }

    private static void checkHandlerEntries(RuntimeException value) {
        Asserts.assertTrue(JsrRet.jumpToHandler(value) == value, "goto handler lost the incoming value");
        Asserts.assertTrue(JsrRet.fallIntoHandler(value) == value, "fall-through handler lost the incoming value");
    }

    private static int caller(int input) {
        return JsrRet.withSideEffect(input) + JsrRet.wideRet(input);
    }

    private static void throwingCaller(RuntimeException exception) {
        JsrRet.throwAfterFinally(exception);
    }

    private static int plain(int input) {
        return input + 3;
    }

    private static void checkInlineAndRoot() throws Exception {
        RuntimeException exception = new RuntimeException("legacy exception");
        for (int i = 0; i < 1000; i++) {
            Asserts.assertEquals(caller(i), 2 * i + 31);
            checkThrow(exception, true);
        }
        Method caller = TestJsrRet.class.getDeclaredMethod("caller", int.class);
        Method throwingCaller = TestJsrRet.class.getDeclaredMethod("throwingCaller", RuntimeException.class);
        compile(caller);
        compile(throwingCaller);
        for (int i = -1000; i < 1000; i++) {
            int before = JsrRet.hits;
            Asserts.assertEquals(caller(i), 2 * i + 31);
            Asserts.assertEquals(JsrRet.hits, before + 1, "normal finally side effect");
            checkThrow(exception, true);
        }
        checkCompiled(caller);
        checkCompiled(throwingCaller);

        compile(TestJsrRet.class.getDeclaredMethod("plain", int.class));
        Asserts.assertEquals(plain(41), 44);
        compile(JsrRet.class.getDeclaredMethod("withSideEffect", int.class));
        compile(JsrRet.class.getDeclaredMethod("wideRet", int.class));
        compile(JsrRet.class.getDeclaredMethod("throwAfterFinally", RuntimeException.class));
        compile(JsrRet.class.getDeclaredMethod("jumpToHandler", RuntimeException.class));
        compile(JsrRet.class.getDeclaredMethod("fallIntoHandler", RuntimeException.class));
        checkHandlerEntries(exception);
        int before = JsrRet.hits;
        Asserts.assertEquals(JsrRet.withSideEffect(41), 42);
        Asserts.assertEquals(JsrRet.hits, before + 1, "root finally side effect");
        Asserts.assertEquals(JsrRet.wideRet(41), 71);
        checkThrow(exception, false);
    }

    private static void compile(Method method) {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), "enqueue " + method);
        checkCompiled(method);
    }

    private static void checkCompiled(Method method) {
        Asserts.assertEquals(WhiteBox.getWhiteBox().getMethodCompilationLevel(method), 4,
                "expected level 4 compilation: " + method);
    }

    private static void checkThrow(RuntimeException expected, boolean throughCaller) {
        int before = JsrRet.hits;
        try {
            if (throughCaller) {
                throwingCaller(expected);
            } else {
                JsrRet.throwAfterFinally(expected);
            }
            throw new AssertionError("expected the original exception");
        } catch (RuntimeException actual) {
            Asserts.assertTrue(actual == expected, "exception identity changed");
        }
        Asserts.assertEquals(JsrRet.hits, before + 1, "exceptional finally side effect");
    }

    private static Document runLogged(String mode, String... options) throws Exception {
        Path log = Files.createTempFile(Path.of("."), "jsr-" + mode + "-", ".xml").toAbsolutePath();
        var args = new ArrayList<>(List.of("-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler", "-Xbatch",
                "-XX:+LogCompilation", "-XX:LogFile=" + log));
        args.addAll(List.of(options));
        args.add(DRIVER);
        args.add(mode);
        ProcessTools.executeProcess(ProcessTools.createLimitedTestJavaProcessBuilder(args)).shouldHaveExitValue(0);
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(log.toFile());
    }

    private static String runWithInlineTree(String mode, String... options) throws Exception {
        var args = new ArrayList<>(List.of("-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler", "-Xbatch",
                "-XX:+JeandlePrintInlineTree"));
        args.addAll(List.of(options));
        args.add(DRIVER);
        args.add(mode);
        var output = ProcessTools.executeProcess(ProcessTools.createLimitedTestJavaProcessBuilder(args));
        output.shouldHaveExitValue(0);
        return output.getOutput();
    }

    private static void require(Document log, String expression) throws Exception {
        Asserts.assertTrue(XPathFactory.newInstance().newXPath().evaluateExpression(
                expression, log, Boolean.class), "missing compilation evidence: " + expression);
    }

    private static void verify(String mode) throws Exception {
        String only = "-XX:CompileCommand=compileonly," + FIXTURE + "::";
        switch (mode) {
            case "roots" -> {
                Document log = runLogged(mode, "-XX:-TieredCompilation", "-Xcomp", only + "*");
                for (String signature : List.of("simple (I)I", "twoCallSites (IZ)I", "nested (I)I",
                        "sharedContinuation (Z)I", "wideJsr (I)I", "exceptionFinally (Z)I", "loopInSubroutine (I)I",
                        "loopCallsSubroutine (I)I", "lockedFinally (Ljava/lang/RuntimeException;)V")) {
                    require(log, "//nmethod[@compiler='jeandle' and not(@compile_kind='osr') and @method='"
                            + FIXTURE + " " + signature + "']");
                }
            }
            case "osr", "osr-reject" -> {
                boolean reject = mode.equals("osr-reject");
                String name = reject ? "loopInSubroutine" : "loopCallsSubroutine";
                Document log = runLogged(mode, "-XX:+TieredCompilation", "-XX:CompileThreshold=1000",
                        "-XX:OnStackReplacePercentage=100", only + name);
                String method = "@method='" + FIXTURE + " " + name + " (I)I'";
                String task = "//task[" + method + " and @compile_kind='osr' and @osr_bci='"
                        + (reject ? 10 : 4) + "']";
                if (reject) {
                    require(log, task + "[method_not_compilable_at_tier[@level='4']"
                            + " and failure[@reason='OSR in finally clause'] and task_done[@success='0']]");
                    require(log, "//nmethod[" + method + " and @compiler='jeandle' and not(@compile_kind='osr')]");
                } else {
                    require(log, task + "[@compile_id=//nmethod[" + method
                            + " and @compiler='jeandle' and @compile_kind='osr']/@compile_id]");
                }
            }
            case "refused" -> {
                Document log = runLogged(mode, "-Xverify:all", "-XX:-TieredCompilation", "-Xcomp",
                        only + "aliasedReturn");
                String method = "@method='" + FIXTURE + " aliasedReturn (I)I'";
                require(log, "//task[" + method + " and failure[@reason='can not handle complicated jsr/ret constructs']"
                        + " and task_done[@success='0']]");
                require(log, "not(//nmethod[" + method + "])");
            }
            case "deopt-first", "deopt-second" -> {
                String output = runWithInlineTree(mode, "-XX:-TieredCompilation",
                        "-XX:CompileCommand=compileonly," + DRIVER + "::deoptCaller",
                        "-XX:CompileCommand=inline," + FIXTURE + "::deoptBeforeRet",
                        "-XX:CompileCommand=dontinline," + DRIVER + "::deoptPoint");
                assertInlined(output, "TestJsrRet::deoptCaller", "deoptBeforeRet");
            }
            default -> throw new IllegalArgumentException(mode);
        }
    }

    private static void runInlineTest(boolean tiered) throws Exception {
        String driver = TestJsrRet.class.getName();
        String fixture = JsrRet.class.getName();
        String output = runWithInlineTree("inline", "-XX:" + (tiered ? "+" : "-") + "TieredCompilation",
                "-XX:CompileCommand=compileonly," + driver + "::caller",
                "-XX:CompileCommand=compileonly," + driver + "::throwingCaller",
                "-XX:CompileCommand=compileonly," + driver + "::plain",
                "-XX:CompileCommand=compileonly," + fixture + "::*",
                "-XX:CompileCommand=inline," + fixture + "::*");
        assertInlined(output, "TestJsrRet::caller", "withSideEffect", "wideRet");
        assertInlined(output, "TestJsrRet::throwingCaller", "throwAfterFinally");
    }

    private static void assertInlined(String output, String root, String... expectedCallees) {
        List<String> lines = List.of(output.split("\\R"));
        List<String> lastTree = null;
        for (int i = 0; i < lines.size(); i++) {
            if (!"Jeandle inline tree:".equals(lines.get(i)) || ++i >= lines.size()) {
                continue;
            }
            List<String> tree = new ArrayList<>();
            tree.add(lines.get(i));
            for (int j = i + 1; j < lines.size(); j++) {
                String line = lines.get(j);
                if (line.startsWith("`- ") || line.startsWith("|- ") ||
                        line.startsWith("   ") || line.startsWith("|  ")) {
                    tree.add(line);
                } else {
                    break;
                }
            }
            if (tree.get(0).contains(root)) {
                lastTree = tree;
            }
        }
        Asserts.assertTrue(lastTree != null, "missing Jeandle inline tree for " + root + "\n" + output);
        for (String callee : expectedCallees) {
            boolean inlined = lastTree.stream().skip(1)
                    .anyMatch(line -> !line.contains("[failed:") && line.contains("::" + callee));
            Asserts.assertTrue(inlined, root + " did not inline " + callee + "\n"
                    + String.join(System.lineSeparator(), lastTree));
        }
    }
}
