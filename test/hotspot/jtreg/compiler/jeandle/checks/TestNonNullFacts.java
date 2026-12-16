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
 * @summary Non-null VM facts remove redundant checks while nullable Java values remain observable
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck
 * @run main/othervm -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:+JeandleDoPEA -XX:+UseSerialGC
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNonNullFacts::test*
 *      compiler.jeandle.checks.TestNonNullFacts
 * @run main/othervm -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:-JeandleDoPEA -XX:+UseG1GC
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNonNullFacts::test*
 *      compiler.jeandle.checks.TestNonNullFacts
 * @run main/othervm -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR -XX:+JeandleDoPEA -XX:-UseCompressedOops -XX:-UseCompressedClassPointers
 *      -XX:+UseG1GC
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNonNullFacts::test*
 *      compiler.jeandle.checks.TestNonNullFacts
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;

public class TestNonNullFacts {
    private static volatile Object slot;
    private static volatile Object escaped;

    public static int testClassConstant() {
        Class<?> value = TestNonNullFacts.class;
        escaped = value;
        return value == null ? -1234567 : 1;
    }

    public static int testStringConstant() {
        String value = "nonnull source";
        escaped = value;
        return value == null ? -1234567 : 1;
    }

    public static int testCurrentThread() {
        Thread value = Thread.currentThread();
        escaped = value;
        return value == null ? -1234567 : 1;
    }

    public static int testGetClass(Object receiver) {
        Class<?> value = receiver.getClass();
        escaped = value;
        return value == null ? -1234567 : 1;
    }

    public static int testLength(int[] array) {
        return array.length;
    }

    public static String testInvoke(Object receiver) {
        return receiver.toString();
    }

    public static String testCast(Object value) {
        return (String) value;
    }

    public static boolean testInstanceOf(Object value) {
        return value instanceof String;
    }

    public static Class<?> testSuperclass(Class<?> mirror) {
        return mirror.getSuperclass();
    }

    public static boolean testPrimitive(Class<?> mirror) {
        return mirror.isPrimitive();
    }

    public static int testNullable(Object value) {
        return value == null ? 0 : 1;
    }

    public static int testSelect(boolean condition, Object nullable) {
        Object value = condition ? "nonnull source" : nullable;
        escaped = value;
        return value == null ? 0 : 1;
    }

    public static int testReload() {
        Object value = slot;
        if (value == null) {
            return 0;
        }
        clearSlot();
        return slot == null ? 1 : -1;
    }

    private static void clearSlot() {
        slot = null;
    }

    public static boolean testReference(Reference<Object> reference, Object value) {
        return reference.get() == value && reference.refersTo(value);
    }

    public static Object testStore(Object[] array, Object value) {
        array[0] = value;
        return array[0];
    }

    private static FileCheck ir(String name, boolean optimized, Class<?>... parameters) throws Exception {
        Method method = TestNonNullFacts.class.getDeclaredMethod(name, parameters);
        return new FileCheck(System.getProperty("user.dir"), method, optimized);
    }

    private static void checkSource(String name) throws Exception {
        FileCheck input = ir(name, false);
        input.selectFunction("define.*TestNonNullFacts_" + name + ".*root");
        input.checkPattern("load ptr addrspace\\(1\\).*?(?=.*!nonnull)(?=.*!noundef)");
        checkFolded(name);
    }

    private static void checkFolded(String name, Class<?>... parameters) throws Exception {
        FileCheck optimized = ir(name, true, parameters);
        optimized.selectFunction("define.*TestNonNullFacts_" + name + ".*root");
        optimized.checkNotPattern("-1234567");
        optimized.checkPattern("ret i32 1");
    }

    public static void main(String[] args) throws Exception {
        Object object = new Object();
        Asserts.assertEquals(testClassConstant(), 1);
        Asserts.assertEquals(testStringConstant(), 1);
        Asserts.assertEquals(testCurrentThread(), 1);
        Asserts.assertEquals(escaped, Thread.currentThread());
        Asserts.assertEquals(testGetClass(object), 1);
        Asserts.assertEquals(escaped, Object.class);
        Asserts.assertEquals(testLength(new int[3]), 3);
        Asserts.assertEQ(testInvoke(new Object() {
            @Override
            public String toString() {
                return null;
            }
        }), null);
        Asserts.assertEQ(testCast(null), null);
        Asserts.assertEQ(testCast("nonnull source"), "nonnull source");
        Asserts.assertFalse(testInstanceOf(null));
        Asserts.assertTrue(testInstanceOf("nonnull source"));
        Asserts.assertEQ(testSuperclass(Object.class), null);
        Asserts.assertEQ(testSuperclass(int.class), null);
        Asserts.assertEQ(testSuperclass(Runnable.class), null);
        Asserts.assertEQ(testSuperclass(String.class), Object.class);
        Asserts.assertTrue(testPrimitive(int.class));
        Asserts.assertFalse(testPrimitive(Object.class));
        Asserts.assertEquals(testNullable(null), 0);
        Asserts.assertEquals(testNullable(object), 1);
        Asserts.assertEquals(testSelect(true, null), 1);
        Asserts.assertEquals(testSelect(false, null), 0);
        Asserts.assertEquals(testSelect(false, object), 1);
        slot = object;
        Asserts.assertEquals(testReload(), 1);
        Asserts.assertEquals(testReload(), 0);
        WeakReference<Object> reference = new WeakReference<>(object);
        Asserts.assertTrue(testReference(reference, object));
        reference.clear();
        Asserts.assertTrue(testReference(reference, null));
        Asserts.assertEQ(testStore(new String[1], null), null);
        Asserts.assertEQ(testStore(new String[1], "nonnull source"), "nonnull source");
        try {
            testGetClass(null);
            throw new AssertionError("missing getClass null check");
        } catch (NullPointerException expected) { }
        try {
            testLength(null);
            throw new AssertionError("missing arraylength null check");
        } catch (NullPointerException expected) { }
        try {
            testInvoke(null);
            throw new AssertionError("missing invoke receiver null check");
        } catch (NullPointerException expected) { }
        try {
            testCast(object);
            throw new AssertionError("missing class cast check");
        } catch (ClassCastException expected) { }
        try {
            testStore(new String[1], object);
            throw new AssertionError("missing array store check");
        } catch (ArrayStoreException expected) { }
        System.out.println("NONNULL_FACTS_SEMANTICS_EXECUTED");

        checkSource("testClassConstant");
        checkSource("testStringConstant");
        checkFolded("testCurrentThread");
        checkFolded("testGetClass", Object.class);
        FileCheck arraylength = ir("testLength", false, int[].class);
        arraylength.selectFunction("define.*@jeandle.arraylength\\(");
        arraylength.checkPattern("define.*ptr addrspace\\(1\\) noundef nonnull");
        FileCheck loadKlass = ir("testGetClass", false, Object.class);
        loadKlass.selectFunction("define.*@jeandle.load_klass\\(");
        loadKlass.checkPattern("define.*noundef nonnull ptr.*ptr addrspace\\(1\\) noundef nonnull");
        FileCheck thread = ir("testCurrentThread", false);
        thread.selectFunction("define.*@jeandle.current_thread_obj\\(");
        thread.checkPattern("define.*noundef nonnull ptr");
        thread.checkPattern("load atomic ptr addrspace\\(1\\).*?(?=.*!nonnull)(?=.*!noundef)");
        FileCheck invoke = ir("testInvoke", false, Object.class);
        invoke.selectFunction("define.*TestNonNullFacts_testInvoke.*root");
        invoke.checkPattern("invoke.*@.*toString.*ptr addrspace\\(1\\) noundef nonnull");
        System.out.println("NONNULL_FACTS_IR_VERIFIED");
    }
}
