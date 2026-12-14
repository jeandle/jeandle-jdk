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
 * @test
 * @summary OSR loop-entry recovery shares its feedback key with ordinary compilation
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestLoopCheckOSR
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestLoopCheckOSR {
    static int phases;
    static int iterations;
    static class Node { Node next; boolean use; }

    static int test(Node head, int[] a, int rounds, int n, int[] b, int m) {
        int sum = 0;
        for (int round = 0; round < rounds; round++) {
            phases++;
            Node node = head;
            for (int i = 0; i < n; i++) {
                iterations++;
                if (node.use) sum += a[0];
                node = node.next;
            }
            for (int j = 0; j < m; j++) sum += b[j];
        }
        return sum;
    }

    static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        for (String mode : List.of("default", "no-pea")) {
            Path dir = Files.createTempDirectory(Path.of("."), "osr-loop-" + mode + "-");
            Path log = dir.resolve("compilation.xml").toAbsolutePath();
            ArrayList<String> options = new ArrayList<>(List.of(
                    "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                    "-XX:CompileThreshold=10000", "-XX:JeandleLLVMOptions=-unroll-allow-peeling=false",
                    "-XX:+JeandleDumpIR", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                    "-XX:CompileCommand=compileonly,compiler.jeandle.checks.TestLoopCheckOSR::test"));
            if (mode.equals("no-pea")) options.add("-XX:-JeandleDoPEA");
            options.add(TestLoopCheckOSR.class.getName() + "$Worker");
            var child = ProcessTools.createTestJavaProcessBuilder(options.toArray(String[]::new));
            ProcessTools.executeProcess(child.directory(dir.toFile()))
                    .shouldHaveExitValue(0).shouldContain("OSR_SHARED_FEEDBACK_RECOVERED");
            String xml = Files.readString(log);
            require(Pattern.compile("(?s)<uncommon_trap[^>]*reason='profile_predicate'[^>]*"
                    + "compile_kind='osr'[^>]*>\\s*<jvms bci='29' method='"
                    + "compiler.jeandle.checks.TestLoopCheckOSR test ").matcher(xml).find(),
                    "actual OSR profile-predicate trap belongs to canonical inner resume BCI");
        }
    }

    public static class Worker {
        private static final WhiteBox WB = WhiteBox.getWhiteBox();
        public static void main(String[] args) throws Exception {
            Method method = TestLoopCheckOSR.class.getDeclaredMethod("test",
                    Node.class, int[].class, int.class, int.class, int[].class, int.class);
            Node used = new Node();
            Node other = new Node();
            used.next = other; other.next = used; used.use = true;
            Node unused = new Node(); unused.next = unused;
            int[] array = {7};
            for (int i = 0; i < 6000; i++) {
                require(test(used, array, 1, 2, array, 1) == 14, "training result");
            }
            // The inner header starts with iload 9 at BCI 26; its profiled branch is BCI 29.
            int entry = 26;
            WB.deoptimizeMethod(method, false);
            WB.deoptimizeMethod(method, true);
            require(WB.enqueueMethodForCompilation(method, 4, entry), "enqueue inner OSR");
            require(WB.isMethodCompiled(method, true), "OSR target installed");
            require(WB.getMethodEntryBci(method) == entry, "requested inner OSR entry installed");
            require(!WB.isMethodCompiled(method), "failure invocation must start in interpreter");
            System.out.println("OSR_INSTALLED entry=" + WB.getMethodEntryBci(method)
                    + " ordinary=" + WB.isMethodCompiled(method));
            int before = WB.getMethodTrapCount(method, "profile_predicate");
            phases = 0; iterations = 0;
            int result = test(unused, null, 1, 200000, array, 1);
            System.out.println("OSR_AFTER result=" + result + " phases=" + phases + " iterations=" + iterations
                    + " predicates=" + before + "->" + WB.getMethodTrapCount(method, "profile_predicate")
                    + " ordinary=" + WB.isMethodCompiled(method) + " osr=" + WB.isMethodCompiled(method, true));
            require(result == 7 && phases == 1 && iterations == 200000, "OSR recovered state");
            require(WB.getMethodTrapCount(method, "profile_predicate") > before, "actual OSR entry failure");
            WB.deoptimizeMethod(method, false);
            require(WB.enqueueMethodForCompilation(method, 4), "ordinary recompile after OSR failure");
            require(WB.isMethodCompiled(method), "ordinary target installed after OSR failure");
            new FileCheck(System.getProperty("user.dir"), method, false)
                    .checkPattern("!\\{i1 false, i32 26, i32 29\\}");
            before = WB.getMethodTrapCount(method, "profile_predicate");
            Object id = WB.getNMethod(method, false)[3];
            phases = iterations = 0;
            require(test(unused, null, 1, 0, array, 1) == 7, "ordinary closed entry");
            require(phases == 1 && iterations == 0, "closed entry effects");
            phases = iterations = 0;
            require(test(unused, null, 1, 2, array, 1) == 7, "ordinary open entry");
            require(phases == 1 && iterations == 2, "open entry effects");
            require(WB.isMethodCompiled(method) && id.equals(WB.getNMethod(method, false)[3]),
                    "ordinary recompile must handle both inputs");
            require(WB.getMethodTrapCount(method, "profile_predicate") == before, "OSR feedback shared with ordinary entry");
            System.out.println("OSR_SHARED_FEEDBACK_RECOVERED");
        }
}
}
