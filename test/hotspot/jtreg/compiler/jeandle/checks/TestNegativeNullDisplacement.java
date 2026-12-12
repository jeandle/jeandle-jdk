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
 * @summary Recover a Jeandle implicit null check with a negative x86 displacement
 * @requires os.family == "linux" & os.arch == "amd64"
 * @modules java.base/jdk.internal.misc java.management
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+ImplicitNullChecks
 *      -XX:+JeandleDumpObjects -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNegativeNullDisplacement::checkedRead
 *      compiler.jeandle.checks.TestNegativeNullDisplacement
 */

package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.dcmd.JMXExecutor;
import jdk.test.whitebox.WhiteBox;

public class TestNegativeNullDisplacement {
    private static final Unsafe UNSAFE = Unsafe.getUnsafe();

    static int checkedRead(Object obj) {
        obj.getClass();
        return UNSAFE.getByte(obj, -8L);
    }

    public static void main(String[] args) throws Exception {
        Method target = TestNegativeNullDisplacement.class.getDeclaredMethod("checkedRead", Object.class);
        WhiteBox wb = WhiteBox.getWhiteBox();
        wb.enqueueMethodForCompilation(target, 4);
        Asserts.assertTrue(wb.isMethodCompiled(target));
        String prefix = TestNegativeNullDisplacement.class.getName().replace('.', '_') + "_checkedRead_";
        try (Stream<Path> files = Files.list(Path.of("."))) {
            Path object = files.filter(p -> p.getFileName().toString().startsWith(prefix) &&
                                            p.toString().endsWith(".o")).findFirst().orElseThrow();
            Asserts.assertTrue(Files.readString(object, StandardCharsets.ISO_8859_1).contains(".llvm_faultmaps"),
                               "compiled null check must have a fault-map entry");
        }
        JMXExecutor commands = new JMXExecutor();
        Object[] nm = wb.getNMethod(target, false);
        long start = (long) nm[4];
        long end = start + ((byte[]) nm[2]).length;
        String before = commands.execute("VM.events log=exc").getOutput();
        // The sole invocation must throw at getClass. The Java program never
        // executes an Unsafe read outside an object.
        try {
            checkedRead(null);
            throw new AssertionError("missing NullPointerException");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "checkedRead");
        }
        String after = commands.execute("VM.events log=exc").getOutput();
        Pattern fault = Pattern.compile("Implicit null exception at 0x([0-9a-fA-F]+)");
        Asserts.assertTrue(after.lines().filter(line -> !before.contains(line)).anyMatch(line -> {
            var match = fault.matcher(line);
            if (!match.find()) return false;
            long pc = Long.parseUnsignedLong(match.group(1), 16);
            return pc >= start && pc < end;
        }), "missing new implicit null exception in checkedRead nmethod " + nm[3]);
    }
}
