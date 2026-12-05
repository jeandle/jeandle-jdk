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
 * version 2 for more details (a copy of the License file accompanies this
 * file).
 *
 * Please contact Oracle, 500 Oracle Parkway, Redwood Shores, CA 94065 USA
 * or visit www.oracle.com if you have additional questions or comments.
 */

/*
 * @test
 * @summary Verify ordinary Unsafe primitive accesses use offset-aware
 *          lowering and mixed null/non-null base provenance.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -XX:+UseCompressedOops -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeAlignmentAndMixedBase*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafeAlignmentAndMixedBase*::*
 *      compiler.jeandle.intrinsic.TestUnsafeAlignmentAndMixedBase
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public class TestUnsafeAlignmentAndMixedBase {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BYTE_ARRAY_BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;

    private static final short SHORT_VALUE = (short) 0xF201;
    private static final char CHAR_VALUE = (char) 0xBEEF;
    private static final int INT_VALUE = 0x89ABCDEF;
    private static final long LONG_VALUE = 0x0102030405060708L;
    private static final float FLOAT_VALUE = Float.intBitsToFloat(0x7F123456);
    private static final double DOUBLE_VALUE =
            Double.longBitsToDouble(0x0102030405060708L);

    static short getShort(Object base, long offset) {
        return U.getShort(base, offset);
    }

    static void putShort(Object base, long offset, short value) {
        U.putShort(base, offset, value);
    }

    static char getChar(Object base, long offset) {
        return U.getChar(base, offset);
    }

    static void putChar(Object base, long offset, char value) {
        U.putChar(base, offset, value);
    }

    static int getInt(Object base, long offset) {
        return U.getInt(base, offset);
    }

    static void putInt(Object base, long offset, int value) {
        U.putInt(base, offset, value);
    }

    static long getLong(Object base, long offset) {
        return U.getLong(base, offset);
    }

    static void putLong(Object base, long offset, long value) {
        U.putLong(base, offset, value);
    }

    static float getFloat(Object base, long offset) {
        return U.getFloat(base, offset);
    }

    static void putFloat(Object base, long offset, float value) {
        U.putFloat(base, offset, value);
    }

    static double getDouble(Object base, long offset) {
        return U.getDouble(base, offset);
    }

    static void putDouble(Object base, long offset, double value) {
        U.putDouble(base, offset, value);
    }

    static int getVolatileInt(Object base, long offset) {
        return U.getIntVolatile(base, offset);
    }

    static double getVolatileDouble(Object base, long offset) {
        return U.getDoubleVolatile(base, offset);
    }

    public static void main(String[] args) throws Exception {
        mixedBaseRoundTrips();
        volatileUnprovenAlignmentUsesRuntimeGuard();
        checkPlainIR();
        checkStrongOrderingGuardIR();
        System.out.println("TestUnsafeAlignmentAndMixedBase PASSED");
    }

    private static void mixedBaseRoundTrips() {
        byte[] heap = new byte[128];
        long nativeAddress = U.allocateMemory(128);
        try {
            for (int delta : new int[] {0, 1, 2, 3, 5}) {
                roundTripShort(heap, nativeAddress, delta);
                roundTripChar(heap, nativeAddress, delta);
                roundTripInt(heap, nativeAddress, delta);
                roundTripLong(heap, nativeAddress, delta);
                roundTripFloat(heap, nativeAddress, delta);
                roundTripDouble(heap, nativeAddress, delta);
            }
        } finally {
            U.freeMemory(nativeAddress);
        }
    }

    private static void roundTripShort(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putShort(heap, heapOffset, SHORT_VALUE);
        Asserts.assertEquals(getShort(heap, heapOffset), SHORT_VALUE,
                "heap short at delta " + delta);
        putShort(null, nativeOffset, SHORT_VALUE);
        Asserts.assertEquals(getShort(null, nativeOffset), SHORT_VALUE,
                "native short at delta " + delta);
    }

    private static void roundTripChar(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putChar(heap, heapOffset, CHAR_VALUE);
        Asserts.assertEquals(getChar(heap, heapOffset), CHAR_VALUE,
                "heap char at delta " + delta);
        putChar(null, nativeOffset, CHAR_VALUE);
        Asserts.assertEquals(getChar(null, nativeOffset), CHAR_VALUE,
                "native char at delta " + delta);
    }

    private static void roundTripInt(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putInt(heap, heapOffset, INT_VALUE);
        Asserts.assertEquals(getInt(heap, heapOffset), INT_VALUE,
                "heap int at delta " + delta);
        putInt(null, nativeOffset, INT_VALUE);
        Asserts.assertEquals(getInt(null, nativeOffset), INT_VALUE,
                "native int at delta " + delta);
    }

    private static void roundTripLong(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putLong(heap, heapOffset, LONG_VALUE);
        Asserts.assertEquals(getLong(heap, heapOffset), LONG_VALUE,
                "heap long at delta " + delta);
        putLong(null, nativeOffset, LONG_VALUE);
        Asserts.assertEquals(getLong(null, nativeOffset), LONG_VALUE,
                "native long at delta " + delta);
    }

    private static void roundTripFloat(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putFloat(heap, heapOffset, FLOAT_VALUE);
        Asserts.assertTrue(
                Float.floatToIntBits(getFloat(heap, heapOffset)) ==
                        Float.floatToIntBits(FLOAT_VALUE),
                "heap float at delta " + delta);
        putFloat(null, nativeOffset, FLOAT_VALUE);
        Asserts.assertTrue(
                Float.floatToIntBits(getFloat(null, nativeOffset)) ==
                        Float.floatToIntBits(FLOAT_VALUE),
                "native float at delta " + delta);
    }

    private static void roundTripDouble(byte[] heap, long nativeAddress, int delta) {
        long heapOffset = BYTE_ARRAY_BASE + delta;
        long nativeOffset = nativeAddress + delta;
        putDouble(heap, heapOffset, DOUBLE_VALUE);
        Asserts.assertTrue(
                Double.doubleToLongBits(getDouble(heap, heapOffset)) ==
                        Double.doubleToLongBits(DOUBLE_VALUE),
                "heap double at delta " + delta);
        putDouble(null, nativeOffset, DOUBLE_VALUE);
        Asserts.assertTrue(
                Double.doubleToLongBits(getDouble(null, nativeOffset)) ==
                        Double.doubleToLongBits(DOUBLE_VALUE),
                "native double at delta " + delta);
    }

    private static void volatileUnprovenAlignmentUsesRuntimeGuard() {
        byte[] heap = new byte[64];
        long heapOffset = BYTE_ARRAY_BASE;
        U.putInt(heap, heapOffset, INT_VALUE);
        U.putDouble(heap, BYTE_ARRAY_BASE + 8, DOUBLE_VALUE);

        Asserts.assertEquals(getVolatileInt(heap, heapOffset), INT_VALUE,
                "volatile int runtime guard");
        Asserts.assertTrue(
                Double.doubleToLongBits(
                        getVolatileDouble(heap, BYTE_ARRAY_BASE + 8)) ==
                        Double.doubleToLongBits(DOUBLE_VALUE),
                "volatile double runtime guard");
    }

    private static void checkPlainIR() throws Exception {
        checkPlainAccess("Short", "short_offset_even", 1,
                "sext i16 .* to i32", "trunc i32 .* to i16");
        checkPlainAccess("Char", "short_offset_even", 1,
                "zext i16 .* to i32", "trunc i32 .* to i16");
        checkPlainAccess("Int", "int_offset_aligned4", 3, null, null);
        checkPlainAccess("Float", "int_offset_aligned4", 3,
                "bitcast i32 .* to float", "bitcast float .* to i32");
        checkPlainAccess("Long", "long_offset_aligned8", 7, null, null);
        checkPlainAccess("Double", "long_offset_aligned8", 7,
                "bitcast i64 .* to double", "bitcast double .* to i64");
    }

    private static void checkPlainAccess(String name, String predicate,
                                         int mask,
                                         String loadConversion,
                                         String storeConversion) throws Exception {
        checkAccessIR("get" + name, predicate, mask, loadConversion);
        checkAccessIR("put" + name, predicate, mask, storeConversion);
    }

    private static void checkAccessIR(String method, String predicate,
                                      int mask,
                                      String conversion) throws Exception {
        String dump = dumpFor(method);
        assertFound(dump,
                "%unsafe_base_null[0-9]* = icmp eq .* null",
                method + " mixed-base null branch");
        assertFound(dump,
                "%unsafe_raw_addr[0-9]* = inttoptr i64 .* to ptr",
                method + " native address provenance");
        assertFound(dump,
                "%unsafe_addr[0-9]* = getelementptr i8, .*",
                method + " heap address provenance");
        assertFound(dump,
                "%unsafe_unaligned_" + predicate + "[0-9]* = and i64 .*, " +
                        mask,
                method + " alignment predicate");
        if (conversion != null) {
            assertFound(dump, conversion, method + " type conversion");
        }
        Asserts.assertFalse(dump.contains("__atomic_load") ||
                             dump.contains("__atomic_store"),
                method + " must not use libatomic");
    }

    private static void checkStrongOrderingGuardIR() throws Exception {
        checkGuardedVolatile("getVolatileInt", "i32", 4);
        checkGuardedVolatile("getVolatileDouble", "double", 8);
    }

    private static void checkGuardedVolatile(String method, String type,
                                             int align) throws Exception {
        String dump = dumpFor(method);
        assertFound(dump, "unsafe_alignment_guard_fail",
                method + " runtime alignment guard");
        assertFound(dump,
                "load atomic " + type + ", ptr addrspace\\(1\\) %unsafe_addr.*seq_cst, align " + align,
                method + " direct volatile access");
        Asserts.assertFalse(dump.contains("jdk_internal_misc_Unsafe_"),
                method + " must not use a native fallback");
    }

    private static String dumpFor(String method) throws Exception {
        String prefix = TestUnsafeAlignmentAndMixedBase.class.getName()
                .replace('.', '_') + "_" + method;
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("user.dir")))) {
            List<Path> candidates = files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith(prefix) && name.endsWith(".ll") &&
                                !name.endsWith("_optimized.ll");
                    })
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            Asserts.assertFalse(candidates.isEmpty(),
                    "missing IR dump for " + method);
            return Files.readAllLines(candidates.get(candidates.size() - 1)).stream()
                    .map(line -> line.replaceAll("\\s+", " ").trim())
                    .filter(line -> !line.isEmpty())
                    .collect(Collectors.joining("\n"));
        }
    }

    private static void assertFound(String dump, String regex, String what) {
        Asserts.assertTrue(Pattern.compile(regex).matcher(dump).find(),
                "missing " + what + "; pattern: " + regex);
    }
}
