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
 * @summary Recompile an allocation after its class constant is resolved
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -XX:+LogCompilation -XX:LogFile=jeandle.xml
 *      -XX:CompileCommand=compileonly,compiler.jeandle.deoptimize.TestNewClassResolution::allocate
 *      compiler.jeandle.deoptimize.TestNewClassResolution
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:-UseJeandleCompiler -XX:-TieredCompilation -Xbatch -XX:+LogCompilation -XX:LogFile=c2.xml
 *      -XX:CompileCommand=compileonly,compiler.jeandle.deoptimize.TestNewClassResolution::allocate
 *      compiler.jeandle.deoptimize.TestNewClassResolution
 * @run driver compiler.jeandle.deoptimize.TestNewClassResolution checkLogs
 */

package compiler.jeandle.deoptimize;

import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import jdk.test.lib.Asserts;
import jdk.test.lib.ByteCodeLoader;
import jdk.test.whitebox.WhiteBox;

public class TestNewClassResolution {
    private static class Target {}

    public static Object allocate() {
        return new Target();
    }

    private static void compile(Method method) {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4));
        Asserts.assertEQ(wb.getMethodCompilationLevel(method), 4);
    }

    private static void testSuccessfulResolution() throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        // Load and initialize Target without resolving allocate's class constant.
        Class<?> target = Class.forName(TestNewClassResolution.class.getName() + "$Target");
        Method method = TestNewClassResolution.class.getDeclaredMethod("allocate");
        compile(method);

        Object first = allocate();
        Asserts.assertEQ(first.getClass(), target);
        Asserts.assertFalse(wb.isMethodCompiled(method),
                "The version compiled with an unresolved class constant is still entrant");

        compile(method);
        int traps = wb.getMethodTrapCount(method);
        Object second = allocate();
        Asserts.assertEQ(second.getClass(), target);
        Asserts.assertTrue(first != second);
        Asserts.assertTrue(wb.isMethodCompiled(method),
                "The version compiled after class resolution was invalidated");
        Asserts.assertEQ(wb.getMethodTrapCount(method), traps,
                "Allocation still traps after class resolution");
    }

    private static void assertIllegalAccess(Method method) {
        InvocationTargetException failure = Asserts.assertThrows(InvocationTargetException.class,
                () -> method.invoke(null));
        Asserts.assertTrue(failure.getCause() instanceof IllegalAccessError, failure.toString());
    }

    private static void testCachedResolutionError() throws Exception {
        // A different defining loader puts allocate outside Target's runtime package.
        Class<?> caller = TestNewClassResolution.class;
        try (InputStream bytes = caller.getResourceAsStream("TestNewClassResolution.class")) {
            Method method = ByteCodeLoader.load(caller.getName(), bytes.readAllBytes()).getMethod("allocate");
            assertIllegalAccess(method);
            compile(method);
            assertIllegalAccess(method);
            Asserts.assertFalse(WhiteBox.getWhiteBox().isMethodCompiled(method),
                    "The version compiled with a failed class constant is still entrant");
        }
    }

    private static void checkLogs() throws Exception {
        String target = TestNewClassResolution.class.getName().replace('.', '/') + "$Target";
        for (String compiler : new String[] {"jeandle", "c2"}) {
            try (var lines = Files.lines(Path.of(compiler + ".xml"))) {
                long traps = lines.filter(line -> line.startsWith("<uncommon_trap thread=")
                        && line.contains("compiler='" + compiler + "'")
                        && line.contains("reason='unloaded' action='reinterpret'")
                        && line.contains("name='" + target + "'")).count();
                // HotSpot prints the class name only when the trap carries its pool index.
                Asserts.assertEQ(traps, 2L, "Expected indexed traps for both " + compiler + " allocations");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("checkLogs")) {
            checkLogs();
        } else {
            testSuccessfulResolution();
            testCachedResolutionError();
        }
    }
}
