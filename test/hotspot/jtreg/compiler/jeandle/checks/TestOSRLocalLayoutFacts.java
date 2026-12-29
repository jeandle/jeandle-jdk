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
 * If not, write to the Free Software Foundation, Inc.,
 * 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *

/*
 * @test
 * @summary OSR entry locals of instance type carry their layout, and the OSR buffer is released after the entry type checks
 * @library /test/lib /
 * @build compiler.jeandle.checks.CheckLoopShape jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.checks.TestOSRLocalLayoutFacts
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestOSRLocalLayoutFacts {
    private static final int N = 1 << 16;

    static final class Data {
        int[] values = new int[N];
        int[] other = new int[N];
        int size = N;
    }

    static final class Late {
        int value = 7;

        public int hashCode() {
            return 1234567;
        }
    }

    static int pairs(Data d) {
        int sum = 0;
        for (int i = 0; i < d.size; i++) {
            sum += d.values[i] + d.other[i];
        }
        return sum;
    }

    // The type flow does not see Late until the first call with flag set.
    static int lateType(boolean flag, int n) {
        Object x = flag ? new Late() : "";
        int sum = 0;
        for (int i = 0; i < n; i++) {
            sum += i;
        }
        return sum + x.hashCode();
    }

    private static String block(String ir, String label) {
        int start = ir.indexOf("\n" + label + ":");
        Asserts.assertTrue(start >= 0, "block " + label + " in the OSR entry:\n" + ir);
        int end = ir.indexOf("\n\n", start + 1);
        return ir.substring(start, end < 0 ? ir.length() : end);
    }

    // Both exits of the type checks release the OSR buffer before anything else.
    private static void checkEntry(Method method) throws Exception {
        String ir = CheckLoopShape.osrInput(method);
        String migration = block(ir, "osr_migration");
        // The load carries the size and the alignment of the class.
        Pattern layout = Pattern.compile("load atomic ptr addrspace\\(1\\), ptr %\\S+ unordered, align 8"
                + "(?=.*!dereferenceable_or_null !\\d+)(?=.*!align !\\d+)");
        Asserts.assertTrue(layout.matcher(migration).find(),
                "an instance local carries the layout of its class:\n" + migration);
        Asserts.assertFalse(migration.contains("call void inttoptr"),
                "the buffer stays allocated until the type checks decide:\n" + migration);

        String release = "call void inttoptr \\(i64 \\d+ to ptr\\)\\(ptr %\\d+\\)";
        Asserts.assertTrue(Pattern.compile(release).matcher(block(ir, "osr_entry_check_locals_done")).find(),
                "the checked path releases the buffer");
        String trap = block(ir, "osr_entry_trap_block");
        int releaseAt = trap.indexOf("call void inttoptr");
        Asserts.assertTrue(releaseAt >= 0, "the failing path releases the buffer:\n" + trap);
        Asserts.assertTrue(trap.indexOf("llvm.experimental.deoptimize") > releaseAt,
                "the buffer is released before the trap:\n" + trap);
    }

    private static int sumUpTo(int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) {
            sum += i;
        }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            Path dir = Files.createTempDirectory(Path.of("."), "osr-layout-");
            String name = TestOSRLocalLayoutFacts.class.getName();
            var child = ProcessTools.createTestJavaProcessBuilder(
                    "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(), "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                    "-XX:+UseOnStackReplacement", "-XX:CompileThreshold=1000", "-XX:+JeandleDumpIR",
                    "-XX:CompileCommand=compileonly," + name + "::pairs",
                    "-XX:CompileCommand=compileonly," + name + "::lateType",
                    name, "child");
            var output = ProcessTools.executeProcess(child.directory(dir.toFile()));
            output.shouldHaveExitValue(0);
            output.shouldContain("OSR_LOCAL_LAYOUT_EXECUTED");
            return;
        }

        WhiteBox wb = WhiteBox.getWhiteBox();
        Method pairs = TestOSRLocalLayoutFacts.class.getDeclaredMethod("pairs", Data.class);
        Data d = new Data();
        int expected = 0;
        for (int i = 0; i < N; i++) {
            d.values[i] = i;
            d.other[i] = 2 * i;
            expected += i + 2 * i;
        }
        int result = 0;
        for (int t = 0; t < 20 && !wb.isMethodCompiled(pairs, true); t++) {
            result = pairs(d);
        }
        Asserts.assertTrue(wb.isMethodCompiled(pairs, true), "OSR entry installed for pairs");
        checkEntry(pairs);
        Asserts.assertEquals(result, expected, "the call that entered the OSR code");
        Asserts.assertEquals(pairs(d), expected, "the OSR entry");

        Method lateType = TestOSRLocalLayoutFacts.class.getDeclaredMethod("lateType", boolean.class, int.class);
        int n = 100_000;
        int warm = 0;
        for (int t = 0; t < 60 && !wb.isMethodCompiled(lateType, true); t++) {
            warm = lateType(false, n);
        }
        Asserts.assertTrue(wb.isMethodCompiled(lateType, true), "OSR entry installed for lateType");
        checkEntry(lateType);
        Asserts.assertEquals(warm, sumUpTo(n) + "".hashCode(), "the call that entered the OSR code");
        Asserts.assertEquals(lateType(false, n), sumUpTo(n) + "".hashCode(), "the OSR entry");
        int traps = wb.getMethodTrapCount(lateType, "constraint");
        Asserts.assertEquals(lateType(true, n), sumUpTo(n) + new Late().hashCode(),
                "an unexpected local type fails the entry check and restarts in the interpreter");
        Asserts.assertTrue(wb.getMethodTrapCount(lateType, "constraint") > traps,
                "the failing entry check reached the constraint trap");
        System.out.println("OSR_LOCAL_LAYOUT_EXECUTED");
    }
}
