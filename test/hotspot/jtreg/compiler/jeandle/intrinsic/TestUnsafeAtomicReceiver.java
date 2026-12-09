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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify ordinary receiver nonnull removes impossible native atomics and preserves caller null checks.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeAtomicReceiver
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
public class TestUnsafeAtomicReceiver {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long OFFSET = U.objectFieldOffset(Payload.class, "value");

    public static void main(String[] args) throws Exception {
        Path dump = Files.createTempDirectory("unsafe-atomic-receiver-");
        OutputAnalyzer output = ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED", "-Xbootclasspath/a:.",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler",
                "-XX:-TieredCompilation", "-Xbatch", "-XX:CompileThreshold=1000",
                "-XX:+UseOnStackReplacement", "-XX:+JeandleDumpIR",
                "-XX:JeandleDumpDirectory=" + dump,
                "-XX:CompileCommand=compileonly," + Payload.class.getName() + "::*",
                "-XX:CompileCommand=compileonly," + Calls.class.getName() + "::*",
                "-XX:CompileCommand=dontinline," + Payload.class.getName() + "::*",
                "-XX:CompileCommand=dontinline,jdk.internal.misc.Unsafe::*", Runner.class.getName()));
        output.shouldHaveExitValue(0).shouldContain("RECEIVER-EXECUTED");
        try (var files = Files.list(dump)) {
            var candidates = files.filter(p -> p.getFileName().toString().contains("Payload_add_"))
                    .filter(p -> p.toString().endsWith("_optimized.ll")).sorted().toList();
            Asserts.assertFalse(candidates.isEmpty(), "Missing ordinary receiver IR");
            String ir = Files.readString(candidates.getLast());
            Asserts.assertTrue(Pattern.compile("define [^\n]*\\(ptr addrspace\\(1\\) [^,]*nonnull")
                    .matcher(ir).find(), "Ordinary receiver needs nonnull");
            Asserts.assertFalse(ir.contains("inttoptr (i64 " + OFFSET + " to ptr)"),
                    "this-base atomic must not contain absolute native address");
            Asserts.assertTrue(ir.contains("atomicrmw add ptr addrspace(1)"), "heap atomic remains");
        }
        boolean foundOSR = false;
        try (var files = Files.list(dump)) {
            for (Path path : files.filter(p -> p.getFileName().toString().contains("Payload_osr_"))
                    .filter(p -> p.toString().endsWith(".ll") && !p.toString().endsWith("_optimized.ll"))
                    .toList()) {
                for (String line : Files.readAllLines(path)) {
                    if (line.startsWith("define ") && line.contains("__jeandle_osr.")) {
                        foundOSR = true;
                        String firstArgument = line.substring(line.indexOf("(ptr"), line.indexOf("%0"));
                        Asserts.assertFalse(firstArgument.contains("nonnull") || firstArgument.contains("java-klass"),
                                "OSR migration buffer must not receive Java receiver attributes");
                    }
                }
            }
        }
        Asserts.assertTrue(foundOSR, "OSR migration-buffer IR must be inspected");
    }

    public static class Payload {
        int value;
        public int add(int value) { return U.getAndAddInt(this, OFFSET, value); }
        public long osr(int count) {
            long sum = 0;
            for (int i = 0; i < count; i++) sum += U.getAndAddInt(this, OFFSET, 1);
            return sum;
        }
    }

    public static class Calls {
        public static int invoke(Payload receiver) { return receiver.add(1); }
        public static int nullable(Object base, long offset) { return U.getAndAddInt(base, offset, 1); }
    }

    public static class Runner {
        public static void main(String[] args) throws Exception {
            WhiteBox wb = WhiteBox.getWhiteBox();
            Payload p = new Payload();
            p.add(0);
            Calls.invoke(p);
            Calls.nullable(p, OFFSET);
            p.value = 0;
            for (Method method : List.of(Payload.class.getMethod("add", int.class),
                    Calls.class.getMethod("invoke", Payload.class),
                    Calls.class.getMethod("nullable", Object.class, long.class))) {
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
                Asserts.assertTrue(wb.isMethodCompiled(method), method.toString());
            }
            Asserts.assertEQ(p.add(2), 0);
            Asserts.assertEQ(Calls.invoke(p), 2);
            Asserts.assertEQ(Calls.nullable(p, OFFSET), 3);
            try {
                Calls.invoke(null);
                throw new AssertionError("null receiver must throw");
            } catch (NullPointerException expected) {
                Asserts.assertEQ(p.value, 4, "NPE preserves memory");
            }
            long address = U.allocateMemory(8);
            try {
                U.putInt(address, 19);
                Asserts.assertEQ(Calls.nullable(null, address), 19);
                Asserts.assertEQ(U.getInt(address), 20);
            } finally {
                U.freeMemory(address);
            }
            p.value = 0;
            int count = 300_000;
            Asserts.assertEQ(p.osr(count), (long) count * (count - 1) / 2, "OSR this-base atomic");
            Asserts.assertEQ(p.value, count);
            Asserts.assertTrue(wb.isMethodCompiled(Payload.class.getMethod("osr", int.class), true),
                    "receiver loop must execute OSR code");
            System.out.println("RECEIVER-EXECUTED");
        }
    }
}
