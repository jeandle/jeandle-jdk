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
 * @summary Leaf string scans leave poll placement to the enclosing Java loop
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=240 compiler.jeandle.bytecodeTranslate.safepoint.TestStringLoopCoverage
 */

package compiler.jeandle.bytecodeTranslate.safepoint;

import java.nio.file.Files;
import java.util.Arrays;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.code.NMethod;

public class TestStringLoopCoverage {
    private static final int COUNT = 1000;

    public static int count(String[] a, String b) {
        int result = 0;
        for (int i = 0; i < COUNT; i++) {
            if (a[i].equals(b)) result++;
        }
        return result;
    }

    public static int scan(String s, int ch, int from) {
        return s.indexOf(ch, from);
    }

    private static int compileId(String name, Class<?>... params) throws Exception {
        NMethod code = NMethod.get(TestStringLoopCoverage.class.getMethod(name, params), false);
        if (code == null || !"jeandle".equalsIgnoreCase(code.compiler)) {
            throw new AssertionError("Missing Jeandle nmethod for " + name);
        }
        return code.compile_id;
    }

    private static void exercise() throws Exception {
        // Resolve both indexOf implementations before -Xcomp compiles scan.
        if ("xyz".indexOf('y', 1) != 1 || "\u0100z".indexOf('z', 0) != 1) {
            throw new AssertionError("Unexpected reference result");
        }
        String[] strings = new String[COUNT];
        Arrays.fill(strings, "a".repeat(1024));
        if (count(strings, "a".repeat(1024)) != COUNT || scan("xyz", 'y', 1) != 1
                || scan("\u0100z", 'z', 0) != 1) {
            throw new AssertionError("Warmup failed");
        }
        int countId = compileId("count", String[].class, String.class);
        int scanId = compileId("scan", String.class, int.class, int.class);
        for (int n : new int[] {1023, 1024, 1025}) {
            Arrays.fill(strings, "a".repeat(n));
            strings[COUNT - 1] = "a".repeat(n - 1) + "b";
            if (count(strings, "a".repeat(n)) != COUNT - 1) {
                throw new AssertionError("Wrong equality count for length " + n);
            }
        }
        for (String fill : new String[] {"a", "\u0100"}) {
            for (int n : new int[] {0, 1, 7, 8, 15, 16, 31, 32, 63, 64, 127, 128, 255, 256,
                                    511, 512, 1023, 1024, 1025, 2047, 2048, 2049}) {
                String s = "zz_" + fill.repeat(n) + "zz";
                int end = n + 3;
                if (scan(s, 'z', 3) != end || scan(s, 'z', end + 1) != end + 1
                        || scan(s, 'z', end + 2) != -1 || scan(s, 'x', 3) != -1
                        || scan(s, fill.charAt(0), 3) != (n == 0 ? -1 : 3)) {
                    throw new AssertionError("Wrong index for length " + n + " and fill " + fill);
                }
            }
        }
        if (countId != compileId("count", String[].class, String.class)
                || scanId != compileId("scan", String.class, int.class, int.class)) {
            throw new AssertionError("Compilation changed during checks");
        }
        System.out.println("String loops passed");
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            exercise();
            return;
        }
        String name = TestStringLoopCoverage.class.getName();
        for (int interval : new int[] {1000, 0, 1, 2, 4, 32}) {
            var dump = Files.createTempDirectory("string-loop-ir");
            var output = ProcessTools.executeTestJava("-Xbatch", "-Xcomp", "-XX:-TieredCompilation",
                    "-XX:+UnlockDiagnosticVMOptions", "-XX:+UseJeandleCompiler", "-XX:+CompactStrings",
                    "-Xbootclasspath/a:.", "-XX:+WhiteBoxAPI",
                    "-XX:JeandleLoopStripMiningIter=" + interval,
                    "-XX:JeandleLLVMOptions=-jeandle-verify-safepoint-coverage=fatal",
                    "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                    "-XX:CompileCommand=compileonly," + name + "::count",
                    "-XX:CompileCommand=compileonly," + name + "::scan",
                    "-XX:CompileCommand=inline,java.lang.String::equals",
                    "-XX:CompileCommand=inline,java.lang.String::indexOf",
                    "-XX:CompileCommand=inline,java.lang.StringLatin1::indexOf",
                    "-XX:CompileCommand=inline,java.lang.StringUTF16::indexOf",
                    name, "child");
            output.shouldHaveExitValue(0).shouldNotContain("SafepointCoverageVerifier:")
                  .shouldContain("String loops passed");
            String count = optimizedBody(dump, "count");
            String scan = optimizedBody(dump, "scan");
            if (hasPoll(count, 15) || hasPoll(scan, 3)) {
                throw new AssertionError("Unexpected poll inside a string intrinsic in " + dump);
            }
            // A version with a retained array check may still be strip-mined
            // at COUNT. Smaller intervals require a poll even on the fast path.
            boolean backedge = hasPoll(count, 27);
            if ((interval == 0 && backedge) || (interval > 0 && interval < COUNT && !backedge)) {
                throw new AssertionError("Wrong backedge policy for interval " + interval + " in " + dump);
            }
            if (!count.contains("load <32 x i8>") || !scan.contains("load <16 x i8>")
                    || !scan.contains("load <16 x i16>")) {
                throw new AssertionError("Missing string intrinsic expansion in " + dump);
            }
        }
    }

    private static boolean hasPoll(String body, int bci) {
        return body.lines().anyMatch(line -> line.contains("@safepoint_handler,")
                && line.contains("\"deopt\"(i64 0, i32 " + bci + ", i32 " + bci + ","));
    }

    private static String optimizedBody(java.nio.file.Path dump, String name) throws Exception {
        try (var files = Files.list(dump)) {
            var bodies = files.filter(p -> p.toString().endsWith("_optimized.ll")
                    && p.getFileName().toString().contains("_" + name + "_")).toList();
            if (bodies.size() != 1) {
                throw new AssertionError("Expected one compilation of " + name + " in " + dump);
            }
            String ir = Files.readString(bodies.getFirst());
            int start = ir.indexOf("define hotspotcc");
            return ir.substring(start, ir.indexOf("\n}", start));
        }
    }
}
