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
 * @summary Check exact class speculation and secondary super scans for instanceof
 * @run main/othervm -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UseJeandleCompiler -XX:+JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestProfiledInstanceof::test*
 *      -XX:CompileCommand=inline,TestProfiledInstanceof::helper*
 *      TestProfiledInstanceof profile
 * @run main/othervm -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UseJeandleCompiler -XX:-JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestProfiledInstanceof::test*
 *      -XX:CompileCommand=inline,TestProfiledInstanceof::helper*
 *      TestProfiledInstanceof generic
 */

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public class TestProfiledInstanceof {
    interface A {}
    interface B {}
    interface C {}
    interface D {}
    interface E {}
    interface F {}
    interface G {}
    interface H {}
    interface I {}
    public static class Both implements C, D, E, F, G, H, I, B, A {}
    static class OnlyA implements C, D, E, F, G, H, I, A {}
    static class OnlyB implements C, D, E, F, G, H, I, B {}
    static class Neither implements C, D, E, F, G, H, I {}

    static class L1 {}
    static class L2 extends L1 {}
    static class L3 extends L2 {}
    static class L4 extends L3 {}
    static class L5 extends L4 {}
    static class L6 extends L5 {}
    static class L7 extends L6 {}
    static class L8 extends L7 {}
    static class L9 extends L8 {}

    static int testBoth(Object o) {
        return (o instanceof A ? 1 : 0) | (o instanceof B ? 2 : 0);
    }

    static int testMixed(Object o) {
        return (o instanceof A ? 1 : 0) | (o instanceof B ? 2 : 0);
    }

    // Both helpers check at BCI 1, with distinct receiver profiles.
    static boolean helperA(Object o) { return o instanceof A; }
    static boolean helperB(Object o) { return o instanceof B; }

    static int testScopes(Object x, Object y) {
        return (helperA(x) ? 1 : 0) | (helperB(y) ? 2 : 0);
    }

    // Arrays of interfaces and classes beyond the primary chain also
    // need identity checks, even when the secondary table is empty.
    static int testSecondary(Object o) {
        return (o instanceof A[] ? 1 : 0) | (o instanceof L8 ? 2 : 0);
    }

    private static int effects;

    static long testState(Object o) {
        ++effects;
        return 0x100000000L + (o instanceof A ? 1 : 0);
    }

    private static void check(long actual, long expected) {
        if (actual != expected) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }

    private static String root(String method, boolean optimized) throws Exception {
        String name = "TestProfiledInstanceof_" + method;
        String pattern = name + "_[0-9]+" + (optimized ? "_optimized" : "") + "\\.ll";
        try (var files = Files.list(Path.of("."))) {
            Path file = files.filter(f -> f.getFileName().toString().matches(pattern))
                             .max(Path::compareTo).orElseThrow(() -> new AssertionError("no IR for " + name));
            String ir = Files.readString(file);
            int start = ir.indexOf("@\"" + name + "(");
            return ir.substring(start, ir.indexOf("\n}", start));
        }
    }

    private static void checkScan(Object[] objects) {
        for (int i = 0; i < 10000; ++i) {
            int bits = i & 3;
            check(testMixed(objects[bits]), bits);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean profile = args[0].equals("profile");
        Object[] objects = { new Neither(), new OnlyA(), new OnlyB(), new Both() };
        Object[] secondary = { new A[0], new Both[0], new B[0], new L7(),
                               new L8(), new L9(), new Object(), null };
        int[] expected = { 1, 1, 0, 0, 2, 2, 0, 0 };
        for (int i = 0; i < 10000; ++i) {
            check(testBoth(objects[3]), 3);
            check(testState(objects[3]), 0x100000001L);
            check(testScopes(objects[1], objects[2]), 3);
            check(testSecondary(secondary[i & 7]), expected[i & 7]);
        }
        checkScan(objects);
        String before = root("testBoth", false);
        String after = root("testBoth", true);
        if (before.contains("@jeandle.check_exact_klass(") != profile ||
            root("testMixed", false).contains("@jeandle.check_exact_klass(")) {
            throw new AssertionError("unexpected instanceof guard\n" + before);
        }
        if (profile && (!after.contains("ret i32 3") || after.contains("store atomic ptr"))) {
            throw new AssertionError("expected constant result without secondary super lookup\n" + after);
        }
        String scopes = root("testScopes", true);
        if (profile && (!scopes.contains("ret i32 3") || scopes.contains("store atomic ptr"))) {
            throw new AssertionError("expected both inline scopes to specialize\n" + scopes);
        }
        String mixed = root("testMixed", true);
        if (!mixed.contains("store atomic ptr") || mixed.contains("call i32 inttoptr")) {
            throw new AssertionError("expected inline lookup and cache update\n" + mixed);
        }
        URL url = TestProfiledInstanceof.class.getProtectionDomain().getCodeSource().getLocation();
        try (var isolated = new URLClassLoader(new URL[] {url}, null)) {
            Object other = isolated.loadClass(Both.class.getName()).getConstructor().newInstance();
            check(testBoth(other), 0);
            check(testState(other), 0x100000000L);
        }
        check(testBoth(null), 0);
        check(testState(null), 0x100000000L);
        check(testScopes(objects[1], objects[1]), 1);
        check(testScopes(objects[2], objects[2]), 2);
        check(testScopes(null, null), 0);
        check(effects, 10002);

        for (int i = 0; i < 10000; ++i) {
            int bits = i & 3;
            check(testBoth(objects[bits]), bits);
            check(testState(objects[bits]), 0x100000000L + (bits & 1));
        }
        check(effects, 20002);
        if (root("testBoth", false).contains("@jeandle.check_exact_klass(")) {
            throw new AssertionError("class mismatch did not retire the speculation");
        }

        // Concurrent checks on the same class can overwrite the one-entry cache.
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> checkScan(objects));
        checkScan(objects);
        other.join();
    }
}
