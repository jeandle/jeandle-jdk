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
 * @summary Check safepoint coverage after expanding interface tests and array hashes
 * @modules java.base/jdk.internal.util
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck
 * @run driver compiler.jeandle.bytecodeTranslate.safepoint.TestIntrinsicLoopCoverage
 */

package compiler.jeandle.bytecodeTranslate.safepoint;

import compiler.jeandle.fileCheck.FileCheck;
import java.nio.file.Files;
import java.nio.file.Path;
import jdk.internal.util.ArraysSupport;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;

public class TestIntrinsicLoopCoverage {
    interface Target {}
    interface A {}
    interface B {}
    interface C {}
    interface D {}
    interface E {}
    interface F {}
    interface G {}
    interface H {}
    static class Small implements Target {}
    static class Large implements A, B, C, D, E, F, G, H, Target {}
    static class Other implements A, B, C, D, E, F, G, H, java.io.Serializable {}

    static boolean probeInterface(Object obj) {
        return obj instanceof Target;
    }

    static int probeHash(byte[] data, int from, int length, int seed) {
        return ArraysSupport.vectorizedHashCode(data, from, length, seed, ArraysSupport.T_BYTE);
    }

    static int probeFixed(byte[] data) {
        return ArraysSupport.vectorizedHashCode(data, 3, 64, 17, ArraysSupport.T_BYTE);
    }

    private static long hashStubs(Path dir) throws Exception {
        try (var files = Files.newDirectoryStream(dir, "jeandle_hashcode_*_optimized.ll")) {
            long count = 0;
            for (Path file : files) {
                Asserts.assertTrue(file.getFileName().toString().startsWith("jeandle_hashcode_byte_"),
                                   "Unexpected hash stub " + file);
                count++;
            }
            return count;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            Path dir = Files.createTempDirectory(Path.of("."), "intrinsic-loops");
            var output = ProcessTools.executeTestJava("-XX:+UnlockDiagnosticVMOptions",
                    "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xcomp",
                    "-XX:CompileCommand=compileonly," + TestIntrinsicLoopCoverage.class.getName() + "::probe*",
                    "-XX:JeandleLoopStripMiningIter=32",
                    "-XX:JeandleLLVMOptions=-jeandle-verify-safepoint-coverage=fatal",
                    "-XX:+PrintFlagsFinal", "-XX:+JeandleDumpIR", "-XX:+JeandleDumpRuntimeStubs",
                    "-XX:JeandleDumpDirectory=" + dir,
                    "--add-exports=java.base/jdk.internal.util=ALL-UNNAMED",
                    TestIntrinsicLoopCoverage.class.getName(), dir.toString()).shouldHaveExitValue(0);
            FileCheck subtype = new FileCheck(dir.toString(), TestIntrinsicLoopCoverage.class
                    .getDeclaredMethod("probeInterface", Object.class), true);
            subtype.checkPattern("secondary_supers");
            subtype.checkPattern("call i32 inttoptr");
            FileCheck hash = new FileCheck(dir.toString(), TestIntrinsicLoopCoverage.class
                    .getDeclaredMethod("probeHash", byte[].class, int.class, int.class, int.class), true);
            String enabled = output.firstMatch("UseVectorizedHashCodeIntrinsic\\s*:?=\\s*(true|false)", 1);
            Asserts.assertNotNull(enabled);
            if (Boolean.parseBoolean(enabled)) {
                hash.checkPattern("call hotspotcc i32 @jeandle_hashcode_byte[(]");
                Asserts.assertEQ(hashStubs(dir), 1L);
            } else {
                hash.checkPattern("statepoint.*jdk_internal_util_ArraysSupport_vectorizedHashCode");
                hash.checkNot("@jeandle_hashcode_");
                Asserts.assertEQ(hashStubs(dir), 0L);
            }
            hash.checkNot("hash.loop");
            hash.checkNot("mul <");
            hash.checkNotPattern("call.*@safepoint_handler.*\"deopt\"[(]i64 1,");
            return;
        }

        // Resolve the invokestatic target before compiling probeHash under -Xcomp.
        ArraysSupport.vectorizedHashCode(new byte[1], 0, 1, 1, ArraysSupport.T_BYTE);
        Asserts.assertTrue(probeInterface(new Small()));
        Asserts.assertTrue(probeInterface(new Large()));
        Asserts.assertFalse(probeInterface(new Other()));
        Asserts.assertFalse(probeInterface(null));
        Asserts.assertEQ(hashStubs(Path.of(args[0])), 0L);
        byte[] data = new byte[262150];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte)(37 * i);
        }
        int fixed = 17;
        for (int i = 0; i < 64; i++) {
            fixed = fixed * 31 + data[3 + i];
        }
        Asserts.assertEQ(probeFixed(data), fixed);
        Asserts.assertEQ(hashStubs(Path.of(args[0])), 0L);
        for (int n : new int[] {-1, 0, 1, 63, 64, 65, 511, 512, 513, 1025, 262144}) {
            int expected = 17;
            for (int i = 0; i < n; i++) {
                expected = expected * 31 + data[3 + i];
            }
            Asserts.assertEQ(probeHash(data, 3, n, 17), expected);
        }
    }
}
