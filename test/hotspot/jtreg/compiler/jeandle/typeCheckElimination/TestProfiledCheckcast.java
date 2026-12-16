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
 * @summary Check monomorphic interface casts, nulls and reexecution on a class miss
 * @run main/othervm -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UseJeandleCompiler -XX:+JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestProfiledCheckcast::test*
 *      TestProfiledCheckcast profile
 * @run main/othervm -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UnlockDiagnosticVMOptions -XX:-ImplicitNullChecks
 *      -XX:+UseJeandleCompiler -XX:+JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestProfiledCheckcast::test*
 *      TestProfiledCheckcast profile
 * @run main/othervm -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UseJeandleCompiler -XX:-JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestProfiledCheckcast::test*
 *      TestProfiledCheckcast generic
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public class TestProfiledCheckcast {
    interface Left {}
    interface Right {}
    static class Both implements Left, Right {}
    static class Other implements Left, Right {}

    static int effects;
    static int failures;

    static boolean testPair(Object x, Object y) {
        ++effects;
        return (Left) x == (Right) y;
    }

    static Left testFirstNull(Object o) {
        ++effects;
        return (Left) o;
    }

    static boolean testInstanceof(Object o) {
        return o instanceof Left;
    }

    static Left testNullable(Object o) {
        return (Left) o;
    }

    static Left testMixed(Object o) {
        return (Left) o;
    }

    static Left testFailure(Object o) {
        ++effects;
        try {
            return (Left) o;
        } catch (ClassCastException expected) {
            ++failures;
            return null;
        }
    }

    static void check(boolean condition) {
        if (!condition) {
            throw new AssertionError();
        }
    }

    private static String root(String method, boolean optimized) throws Exception {
        String name = "TestProfiledCheckcast_" + method;
        String pattern = name + "_[0-9]+" + (optimized ? "_optimized" : "") + "\\.ll";
        String header = " entry_bci=-1 pid=" + ProcessHandle.current().pid();
        try (var files = Files.list(Path.of("."))) {
            for (Path file : files.filter(f -> f.getFileName().toString().matches(pattern))
                                  .sorted(Comparator.reverseOrder()).toList()) {
                String ir = Files.readString(file);
                if (ir.lines().findFirst().orElse("").endsWith(header)) {
                    int start = ir.indexOf("@\"" + name + "(");
                    return ir.substring(start, ir.indexOf("\n}", start));
                }
            }
        }
        throw new AssertionError("no IR for " + name);
    }

    private static void checkGuards(String method, int expected, boolean nonNull) throws Exception {
        String before = root(method, false);
        long actual = before.lines().filter(line -> line.contains("@jeandle.check_exact_klass(")).count();
        if (actual != expected) {
            throw new AssertionError("expected " + expected + " exact class guards\n" + before);
        }
        if (before.contains("!jeandle.null.check") != nonNull) {
            throw new AssertionError("unexpected null speculation\n" + before);
        }
        String after = root(method, true);
        if (after.contains("store atomic ptr") != (expected == 0)) {
            throw new AssertionError("unexpected secondary super lookup\n" + after);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean profile = args[0].equals("profile");
        Both a = new Both();
        Both b = new Both();
        Other other = new Other();
        for (int i = 0; i < 10000; ++i) {
            boolean even = (i & 1) == 0;
            check(testPair(a, even ? a : b) == even);
            check(testFirstNull(a) == a);
            check(testInstanceof(a));
            Left nullable = even ? a : null;
            Left mixed = even ? a : other;
            check(testNullable(nullable) == nullable);
            check(testMixed(mixed) == mixed);
            check(testFailure(a) == a);
        }
        checkGuards("testPair", profile ? 2 : 0, profile);
        checkGuards("testFirstNull", profile ? 1 : 0, profile);
        checkGuards("testInstanceof", profile ? 1 : 0, profile);
        checkGuards("testNullable", profile ? 1 : 0, false);
        checkGuards("testMixed", 0, false);
        checkGuards("testFailure", profile ? 1 : 0, profile);

        // An unexpected null is legal even if the class load faults.
        check(testFirstNull(null) == null);
        check(!testInstanceof(null));
        check(effects == 30001);

        // A new implementation can satisfy the cast. An incompatible class must
        // throw at the original bytecode, with the preceding effects preserved.
        check(!testPair(a, other));
        check(testPair(other, other));
        check(testFailure(new Object()) == null);
        check(failures == 1);
        check(effects == 30004);
        for (int i = 0; i < 10000; ++i) {
            boolean even = (i & 1) == 0;
            check(!testPair(even ? a : other, even ? other : b));
            Left nullable = even ? a : null;
            check(testFirstNull(nullable) == nullable);
            check(testInstanceof(nullable) == even);
        }
        check(effects == 50004);
        checkGuards("testPair", 0, false);
        checkGuards("testFirstNull", profile ? 1 : 0, false);
        checkGuards("testInstanceof", profile ? 1 : 0, false);
        check(testPair(null, null));
        check(!testPair(a, null));
    }
}
