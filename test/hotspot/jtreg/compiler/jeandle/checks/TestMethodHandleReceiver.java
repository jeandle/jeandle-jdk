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
 * @summary Handle a profiled null MethodHandle receiver inside the compiled caller
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox jdk.test.whitebox.code.NMethod
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-OmitStackTraceInFastThrow -XX:-UseOnStackReplacement -XX:CompileThreshold=10000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestMethodHandleReceiver::test*
 *      compiler.jeandle.checks.TestMethodHandleReceiver
 */

package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

public class TestMethodHandleReceiver {
    static class Cell {
        long read(long n, double d) {
            return n + (long) d;
        }
    }

    static long nullable(Cell cell, long n, double d) {
        return cell == null ? n : n + (long) d;
    }

    private static final MethodHandle VIRTUAL;
    private static final MethodHandle STATIC;
    private static long effects;
    private static NullPointerException caught;

    static {
        try {
            var lookup = MethodHandles.lookup();
            var type = MethodType.methodType(long.class, long.class, double.class);
            VIRTUAL = lookup.findVirtual(Cell.class, "read", type);
            STATIC = lookup.findStatic(TestMethodHandleReceiver.class, "nullable", type.insertParameterTypes(0, Cell.class));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static long testVirtual(Cell cell) throws Throwable {
        try {
            return (long) VIRTUAL.invokeExact(cell, ++effects, 3.0);
        } catch (NullPointerException e) {
            caught = e;
            return -1;
        }
    }

    static long testStatic(Cell cell) throws Throwable {
        return (long) STATIC.invokeExact(cell, effects, 3.0);
    }

    private static void check(Cell cell) throws Throwable {
        long n = effects + 1;
        NullPointerException previous = caught;
        Asserts.assertEQ(testVirtual(cell), cell == null ? -1L : n + 3);
        Asserts.assertEQ(effects, n);
        if (cell == null) {
            Asserts.assertNE(caught, previous);
            Asserts.assertEquals(caught.getStackTrace()[0].getMethodName(), "testVirtual");
        }
        Asserts.assertEQ(testStatic(cell), cell == null ? n : n + 3);
    }

    private static int compiledId(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, method.toString());
        Asserts.assertEquals(code.compiler, "jeandle");
        return code.compile_id;
    }

    public static void main(String[] args) throws Throwable {
        Cell cell = new Cell();
        for (int i = 0; i < 7000; i++) {
            check((i & 1) == 0 ? cell : null);
        }
        for (String name : new String[] {"testVirtual", "testStatic"}) {
            Method method = TestMethodHandleReceiver.class.getDeclaredMethod(name, Cell.class);
            Asserts.assertTrue(WhiteBox.getWhiteBox().enqueueMethodForCompilation(method, 4));
            int id = compiledId(method);
            FileCheck ir = new FileCheck(System.getProperty("user.dir"), method, true);
            ir.selectFunction("define .*TestMethodHandleReceiver_" + name + "\\(");
            if (name.equals("testVirtual")) {
                ir.checkPatternAnywhere("@throw_null_pointer_exception");
            } else {
                ir.checkNot("@throw_null_pointer_exception");
            }
            for (int i = 0; i < 64; i++) {
                check(null);
                check(cell);
            }
            Asserts.assertEQ(compiledId(method), id);
        }
    }
}
