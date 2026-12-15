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
 * @summary Only a nonnegative displacement can replace a Jeandle null check with a fault
 * @requires os.family == "linux" & os.arch == "amd64"
 * @modules java.base/jdk.internal.misc java.management
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+ImplicitNullChecks
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNegativeNullDisplacement::checkedRead*
 *      compiler.jeandle.checks.TestNegativeNullDisplacement
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.regex.Pattern;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.dcmd.JMXExecutor;
import jdk.test.whitebox.WhiteBox;

public class TestNegativeNullDisplacement {
    private static final Unsafe UNSAFE = Unsafe.getUnsafe();

    static int checkedReadNegative(Object obj) {
        obj.getClass();
        return UNSAFE.getByte(obj, -8L);
    }

    static int checkedReadPositive(Object obj) {
        obj.getClass();
        return UNSAFE.getByte(obj, Unsafe.ARRAY_BYTE_BASE_OFFSET);
    }

    private static void checkNull(JMXExecutor commands, boolean positive) throws Exception {
        String name = positive ? "checkedReadPositive" : "checkedReadNegative";
        Method target = TestNegativeNullDisplacement.class.getDeclaredMethod(name, Object.class);
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4));
        Asserts.assertEQ(wb.getMethodCompilationLevel(target), 4);
        if (positive) {
            Asserts.assertEQ(checkedReadPositive(new byte[] {42}), 42);
        }
        Object[] nm = wb.getNMethod(target, false);
        Asserts.assertNotNull(nm, name);
        long start = (long) nm[4];
        long end = start + ((byte[]) nm[2]).length;
        int traps = wb.getMethodTrapCount(target, "null_check");
        String before = commands.execute("VM.events log=exc").getOutput();
        try {
            if (positive) {
                checkedReadPositive(null);
            } else {
                // Only pass null here so getClass throws before the invalid read.
                checkedReadNegative(null);
            }
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), name);
        }
        String after = commands.execute("VM.events log=exc").getOutput();
        Asserts.assertGT(wb.getMethodTrapCount(target, "null_check"), traps, name);
        Pattern fault = Pattern.compile("Implicit null exception at 0x([0-9a-fA-F]+)");
        boolean faulted = after.lines().filter(line -> !before.contains(line)).anyMatch(line -> {
            var match = fault.matcher(line);
            if (!match.find()) return false;
            long pc = Long.parseUnsignedLong(match.group(1), 16);
            return pc >= start && pc < end;
        });
        Asserts.assertEQ(faulted, positive, "implicit null exception in " + name + " nmethod " + nm[3]);
    }

    public static void main(String[] args) throws Exception {
        JMXExecutor commands = new JMXExecutor();
        checkNull(commands, false);
        checkNull(commands, true);
    }
}
