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

/*
 * @test
 * @summary A missing late oop helper rejects one Jeandle compilation and preserves its replay data.
 * @requires os.family == "linux" & vm.gc.Serial & vm.bits == "64"
 * @library /test/lib
 * @run driver compiler.jeandle.checks.TestOopExpansionFailure
 */

package compiler.jeandle.checks;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;

public class TestOopExpansionFailure {
    private static Object field;

    public static void store(Object value) {
        field = value;
    }

    public static int independent(int value) {
        return value + 1;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            Object a = new Object();
            for (int i = 0; i < 10000; ++i) {
                Object expected = (i & 1) == 0 ? a : null;
                store(expected);
                Asserts.assertTrue(field == expected);
            }
            for (int i = 0; i < 10000; ++i) {
                Asserts.assertEQ(independent(i), i + 1);
            }
            return;
        }

        Path jdk = Path.of(System.getProperty("test.jdk"));
        Path server = jdk.resolve("lib/server");
        Path scratch = Files.createTempDirectory(Path.of("."), "oop-expansion-").toAbsolutePath();
        Files.copy(server.resolve("libjvm.so"), scratch.resolve("libjvm.so"));
        // Late expansion looks up this helper by name. Removing its llvm.used
        // root lets normal template pruning discard it before it is needed.
        String template = Files.readString(server.resolve("template.ll"));
        String entry = "  ptr @jeandle.encode_heap_oop,";
        Asserts.assertTrue(template.contains(entry));
        Matcher used = Pattern.compile("(@llvm\\.used = .*?global )\\[(\\d+) x ptr\\]").matcher(template);
        Asserts.assertTrue(used.find());
        template = used.replaceFirst("$1[" + (Integer.parseInt(used.group(2)) - 1) + " x ptr]")
                       .replace(entry, "");
        Files.writeString(scratch.resolve("template.ll"), template);
        Path log = scratch.resolve("compilation.xml");
        String name = TestOopExpansionFailure.class.getName();
        ProcessBuilder child = ProcessTools.createLimitedTestJavaProcessBuilder(
                "-XXaltjvm=" + scratch, "-Dsun.java.launcher.is_altjvm=true",
                "-XX:+UseJeandleCompiler", "-XX:+UseSerialGC", "-XX:+UseCompressedOops",
                "-Xms32m", "-Xmx64m", "-Xbatch", "-XX:-TieredCompilation",
                "-XX:CompileThreshold=100", "-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation",
                "-XX:LogFile=" + log, "-XX:+JeandleRecordVMCallbacks", "-XX:+JeandleDumpIR",
                "-XX:JeandleDumpDirectory=" + scratch,
                "-XX:CompileCommand=compileonly," + name + "::store",
                "-XX:CompileCommand=compileonly," + name + "::independent", name, "child");
        child.environment().put("JAVA_HOME", jdk.toString());
        ProcessTools.executeProcess(child).shouldHaveExitValue(0);
        String xml = Files.readString(log);
        Asserts.assertTrue(xml.contains("missing @jeandle.encode_heap_oop"));
        Asserts.assertFalse(xml.lines().anyMatch(l -> l.contains("<nmethod ") && l.contains(" store ")));
        Asserts.assertTrue(xml.lines().anyMatch(l -> l.contains("<nmethod ") && l.contains("compiler='jeandle'")
                                                  && l.contains(" independent ")));
        try (var files = Files.list(scratch)) {
            Path callbacks = files.filter(p -> p.getFileName().toString().contains("_store_") &&
                                          p.toString().endsWith(".cblog")).findFirst().orElseThrow();
            Asserts.assertTrue(Files.size(callbacks) > 0);
            String stem = callbacks.toString().replaceFirst("\\.cblog$", "");
            Asserts.assertTrue(Files.exists(Path.of(stem + ".ll")));
            Asserts.assertFalse(Files.exists(Path.of(stem + "_optimized.ll")));
        }
    }
}
