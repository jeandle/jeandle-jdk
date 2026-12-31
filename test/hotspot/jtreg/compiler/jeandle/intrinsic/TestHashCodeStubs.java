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
 * @summary The vectorized hashCode leaf stubs are generated with the other runtime stubs, before any method compilation
 * @requires (vm.cpu.features ~= ".*avx2.*") | (vm.simpleArch == "aarch64")
 * @library /test/lib /
 * @run driver compiler.jeandle.intrinsic.TestHashCodeStubs
 */
package compiler.jeandle.intrinsic;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class TestHashCodeStubs {
    private static final String[] KINDS = {"boolean", "char", "byte", "short", "int"};
    // A PrintCompilation line of a compiled Java method: timestamp, compile id,
    // flags, kind "b". Native wrappers ("n") are printed before the compiler exists.
    private static final Pattern COMPILED = Pattern.compile("(?m)^\\s*\\d+\\s+\\d+\\s+[%! ]+\\s*b\\s+\\S");

    public static void main(String[] args) throws Exception {
        OutputAnalyzer out = new OutputAnalyzer(ProcessTools.createTestJavaProcessBuilder(
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+PrintStubCode", "-XX:+PrintCompilation",
                "-XX:+UseVectorizedHashCodeIntrinsic", "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation",
                "-Xbatch", TestHashCodeStubs.class.getName() + "$Work").start());
        out.shouldHaveExitValue(0);
        out.shouldContain("WORK_DONE");
        String stdout = out.getStdout();
        Matcher compiled = COMPILED.matcher(stdout);
        Asserts.assertTrue(compiled.find(), "a compiled Java method is reported");
        int firstCompilation = compiled.start();
        // The application never hashes an array. Each stub therefore has to be
        // one of the runtime stubs, not something a method compilation creates.
        for (String kind : KINDS) {
            int decoded = stdout.indexOf("Decoding RuntimeStub - jeandle_hashcode_" + kind + " ");
            Asserts.assertGT(decoded, 0, kind + " hash stub decoded");
            Asserts.assertLT(decoded, firstCompilation,
                    kind + " hash stub is generated before the first method compilation");
        }
    }

    public static class Work {
        static long squareSum(int n) {
            long sum = 0;
            for (int i = 0; i < n; i++) {
                sum += i * (long) i;
            }
            return sum;
        }

        public static void main(String[] args) {
            long sum = 0;
            for (int i = 0; i < 20000; i++) {
                sum += squareSum(i & 1023);
            }
            System.out.println("WORK_DONE " + sum);
        }
    }
}
