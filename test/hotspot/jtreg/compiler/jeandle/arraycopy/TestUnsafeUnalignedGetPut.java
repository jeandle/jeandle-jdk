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
 * version 2 for more details (a copy is included with the LICENSE file that
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify Unsafe primitive unaligned get/put intrinsics with runtime
 *          offset-dependent atomic decomposition and natural component alignment.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -XX:+UseCompressedOops -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeUnalignedGetPut*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafeUnalignedGetPut*::*
 *      compiler.jeandle.intrinsic.TestUnsafeUnalignedGetPut
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public class TestUnsafeUnalignedGetPut {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BYTE_ARRAY_BASE = Unsafe.ARRAY_BYTE_BASE_OFFSET;
    private static final int[] OFFSETS = {1, 2, 3, 5};

    private static final short SHORT_VALUE = (short) 0xF201;
    private static final char CHAR_VALUE = (char) 0xBEEF;
    private static final int INT_VALUE = 0x89ABCDEF;
    private static final long LONG_VALUE = 0x0102030405060708L;

    static short getShortUnaligned(byte[] b, long off) {
        return U.getShortUnaligned(b, off);
    }

    static void putShortUnaligned(byte[] b, long off, short v) {
        U.putShortUnaligned(b, off, v);
    }

    static char getCharUnaligned(byte[] b, long off) {
        return U.getCharUnaligned(b, off);
    }

    static void putCharUnaligned(byte[] b, long off, char v) {
        U.putCharUnaligned(b, off, v);
    }

    static int getIntUnaligned(byte[] b, long off) {
        return U.getIntUnaligned(b, off);
    }

    static void putIntUnaligned(byte[] b, long off, int v) {
        U.putIntUnaligned(b, off, v);
    }

    static long getLongUnaligned(byte[] b, long off) {
        return U.getLongUnaligned(b, off);
    }

    static void putLongUnaligned(byte[] b, long off, long v) {
        U.putLongUnaligned(b, off, v);
    }

    static short getShortUnalignedRaw(long addr) {
        return U.getShortUnaligned(null, addr);
    }

    static void putShortUnalignedRaw(long addr, short v) {
        U.putShortUnaligned(null, addr, v);
    }

    static char getCharUnalignedRaw(long addr) {
        return U.getCharUnaligned(null, addr);
    }

    static void putCharUnalignedRaw(long addr, char v) {
        U.putCharUnaligned(null, addr, v);
    }

    static int getIntUnalignedRaw(long addr) {
        return U.getIntUnaligned(null, addr);
    }

    static void putIntUnalignedRaw(long addr, int v) {
        U.putIntUnaligned(null, addr, v);
    }

    static long getLongUnalignedRaw(long addr) {
        return U.getLongUnaligned(null, addr);
    }

    static void putLongUnalignedRaw(long addr, long v) {
        U.putLongUnaligned(null, addr, v);
    }

    public static void main(String[] args) throws Exception {
        Asserts.assertEquals(ByteOrder.nativeOrder(), ByteOrder.LITTLE_ENDIAN,
                "unaligned byte-layout oracle requires a little-endian platform");
        roundTripAtAllOffsets();
        rawNullBaseRoundTrip();
        crossThreadEvenOffsetTearing();
        crossThreadCacheLineComponentTearing(4);
        crossThreadCacheLineComponentTearing(8);
        checkIR();
        System.out.println("TestUnsafeUnalignedGetPut PASSED");
    }

    private static void roundTripAtAllOffsets() {
        for (int off : OFFSETS) {
            roundTripShort(off);
            roundTripChar(off);
            roundTripInt(off);
            roundTripLong(off);
        }
    }

    private static void roundTripShort(int off) {
        byte[] b = new byte[16];
        putShortUnaligned(b, BYTE_ARRAY_BASE + off, SHORT_VALUE);
        Asserts.assertEquals(b[off], (byte) 0x01, "short low byte at offset " + off);
        Asserts.assertEquals(b[off + 1], (byte) 0xF2, "short high byte at offset " + off);
        Asserts.assertEquals(getShortUnaligned(b, BYTE_ARRAY_BASE + off), SHORT_VALUE,
                "short round-trip at offset " + off);
    }

    private static void roundTripChar(int off) {
        byte[] b = new byte[16];
        putCharUnaligned(b, BYTE_ARRAY_BASE + off, CHAR_VALUE);
        Asserts.assertEquals(b[off], (byte) 0xEF, "char low byte at offset " + off);
        Asserts.assertEquals(b[off + 1], (byte) 0xBE, "char high byte at offset " + off);
        Asserts.assertEquals(getCharUnaligned(b, BYTE_ARRAY_BASE + off), CHAR_VALUE,
                "char round-trip at offset " + off);
    }

    private static void roundTripInt(int off) {
        byte[] b = new byte[16];
        putIntUnaligned(b, BYTE_ARRAY_BASE + off, INT_VALUE);
        Asserts.assertEquals(b[off], (byte) 0xEF, "int byte 0 at offset " + off);
        Asserts.assertEquals(b[off + 1], (byte) 0xCD, "int byte 1 at offset " + off);
        Asserts.assertEquals(b[off + 2], (byte) 0xAB, "int byte 2 at offset " + off);
        Asserts.assertEquals(b[off + 3], (byte) 0x89, "int byte 3 at offset " + off);
        Asserts.assertEquals(getIntUnaligned(b, BYTE_ARRAY_BASE + off), INT_VALUE,
                "int round-trip at offset " + off);
    }

    private static void roundTripLong(int off) {
        byte[] b = new byte[16];
        putLongUnaligned(b, BYTE_ARRAY_BASE + off, LONG_VALUE);
        for (int i = 0; i < Long.BYTES; i++) {
            Asserts.assertEquals(b[off + i], (byte) (8 - i),
                    "long byte " + i + " at offset " + off);
        }
        Asserts.assertEquals(getLongUnaligned(b, BYTE_ARRAY_BASE + off), LONG_VALUE,
                "long round-trip at offset " + off);
    }

    private static void rawNullBaseRoundTrip() {
        long address = U.allocateMemory(32);
        try {
            putShortUnalignedRaw(address + 1, SHORT_VALUE);
            Asserts.assertEquals(getShortUnalignedRaw(address + 1), SHORT_VALUE,
                    "short raw round-trip");
            putCharUnalignedRaw(address + 3, CHAR_VALUE);
            Asserts.assertEquals(getCharUnalignedRaw(address + 3), CHAR_VALUE,
                    "char raw round-trip");
            putIntUnalignedRaw(address + 5, INT_VALUE);
            Asserts.assertEquals(getIntUnalignedRaw(address + 5), INT_VALUE,
                    "int raw round-trip");
            putLongUnalignedRaw(address + 9, LONG_VALUE);
            Asserts.assertEquals(getLongUnalignedRaw(address + 9), LONG_VALUE,
                    "long raw round-trip");
        } finally {
            U.freeMemory(address);
        }
    }

    private static void crossThreadEvenOffsetTearing() throws Exception {
        byte[] shared = new byte[64];
        long offset = BYTE_ARRAY_BASE + 2;
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong violations = new AtomicLong();
        AtomicLong reads = new AtomicLong();

        Thread writer = new Thread(() -> {
            long phase = 0;
            while (running.get()) {
                putIntUnaligned(shared, offset, (phase & 1) == 0 ? 0 : -1);
                phase++;
            }
        }, "UnsafeUnalignedWriter");

        Thread reader = new Thread(() -> {
            long torn = 0;
            long count = 0;
            while (running.get()) {
                int value = getIntUnaligned(shared, offset);
                int low = value & 0xFFFF;
                int high = (value >>> 16) & 0xFFFF;
                if ((low != 0 && low != 0xFFFF) ||
                        (high != 0 && high != 0xFFFF)) {
                    torn++;
                }
                count++;
            }
            violations.set(torn);
            reads.set(count);
        }, "UnsafeUnalignedReader");

        writer.start();
        reader.start();
        Thread.sleep(1000);
        running.set(false);
        writer.join();
        reader.join();

        Asserts.assertTrue(reads.get() > 0, "cross-thread reader made no reads");
        Asserts.assertEquals(violations.get(), 0L,
                "cross-thread even-offset 16-bit component tearing");
    }

    private static void crossThreadCacheLineComponentTearing(int size)
            throws Exception {
        long base = U.allocateMemory(256);
        try {
            // Start size/2 bytes before a 64-byte boundary. The component
            // size required by the API is size/2, and the access crosses that
            // boundary, so a legal whole-value load must still keep every
            // size/2-byte component intact.
            long address = base + Math.floorMod(-base - size / 2, 64L);
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong violations = new AtomicLong();
            AtomicLong reads = new AtomicLong();

            Thread writer = new Thread(() -> {
                long phase = 0;
                while (running.get()) {
                    if (size == 4) {
                        U.putIntUnaligned(null, address,
                                (phase & 1) == 0 ? 0 : -1);
                    } else {
                        U.putLongUnaligned(null, address,
                                (phase & 1) == 0 ? 0L : -1L);
                    }
                    phase++;
                }
            }, "UnsafeUnalignedCacheLineWriter" + size);

            Thread reader = new Thread(() -> {
                long torn = 0;
                long count = 0;
                while (running.get()) {
                    if (size == 4) {
                        int value = U.getIntUnaligned(null, address);
                        int low = value & 0xFFFF;
                        int high = (value >>> 16) & 0xFFFF;
                        if (!isAllZeroOrAllOne16(low) ||
                                !isAllZeroOrAllOne16(high)) {
                            torn++;
                        }
                    } else {
                        long value = U.getLongUnaligned(null, address);
                        int low = (int) value;
                        int high = (int) (value >>> 32);
                        if (low != 0 && low != -1) {
                            torn++;
                        }
                        if (high != 0 && high != -1) {
                            torn++;
                        }
                    }
                    count++;
                }
                violations.set(torn);
                reads.set(count);
            }, "UnsafeUnalignedCacheLineReader" + size);

            writer.start();
            reader.start();
            Thread.sleep(500);
            running.set(false);
            writer.join();
            reader.join();

            Asserts.assertTrue(reads.get() > 0,
                    "cache-line reader made no reads for size " + size);
            Asserts.assertEquals(violations.get(), 0L,
                    "cache-line component tearing for size " + size);
        } finally {
            U.freeMemory(base);
        }
    }

    private static boolean isAllZeroOrAllOne16(int value) {
        return value == 0 || value == 0xFFFF;
    }

    private static void checkIR() throws Exception {
        checkUnalignedAccess("Short", "sext", true);
        checkUnalignedAccess("Char", "zext", true);
        checkUnalignedAccess("Int", null, true);
        checkUnalignedAccess("Long", null, true);
        checkUnalignedAccess("Short", "sext", false);
        checkUnalignedAccess("Char", "zext", false);
        checkUnalignedAccess("Int", null, false);
        checkUnalignedAccess("Long", null, false);
        checkOptimizedIR();
        checkNoNativeFallbacks();
    }

    private static void checkUnalignedAccess(String name, String extension,
                                             boolean heap) throws Exception {
        String suffix = heap ? "Unaligned" : "UnalignedRaw";
        String loadDump = dumpFor("get" + name + suffix, false);
        String storeDump = dumpFor("put" + name + suffix, false);

        if (heap) {
            assertFound(loadDump, "%unsafe_addr = getelementptr i8, ptr addrspace\\(1\\)",
                    name.toLowerCase() + " heap load address");
            assertFound(storeDump, "%unsafe_addr = getelementptr i8, ptr addrspace\\(1\\)",
                    name.toLowerCase() + " heap store address");
        } else {
            assertFound(loadDump, "%unsafe_raw_addr = inttoptr i64",
                    name.toLowerCase() + " raw load address");
            assertFound(storeDump, "%unsafe_raw_addr = inttoptr i64",
                    name.toLowerCase() + " raw store address");
        }

        if (name.equals("Int") || name.equals("Long")) {
            String wholeType = name.equals("Int") ? "i32" : "i64";
            assertFound(loadDump,
                    "unsafe_unaligned_whole_load = load volatile " + wholeType +
                    "[ ,].*%(unsafe_addr|unsafe_raw_addr).*align 1",
                    name.toLowerCase() + " whole-value unaligned load");
            Asserts.assertFalse(
                    loadDump.contains("unsafe_unaligned_component_"),
                    name.toLowerCase() + " load must not decompose");
            Asserts.assertFalse(
                    loadDump.contains("unsafe_unaligned_" +
                                      name.toLowerCase() + "_offset_"),
                    name.toLowerCase() + " load must not branch on alignment");
        } else {
            assertOffsetDecomposition(loadDump, name, "load", heap ? 2 : 1);
        }
        assertOffsetDecomposition(storeDump, name, "store", heap ? 2 : 1);

        if (extension != null) {
            assertFound(loadDump, extension + " i16 .* to i32",
                    name.toLowerCase() + " " + extension + " load result");
            assertFound(storeDump, "trunc i32 .* to i16",
                    name.toLowerCase() + " truncating store operand");
        }

        assertNoWrongComponentAlignment(loadDump, name.toLowerCase() + " load");
        assertNoWrongComponentAlignment(storeDump, name.toLowerCase() + " store");
        assertNoInboundsGep(loadDump, name.toLowerCase() + " load");
        assertNoInboundsGep(storeDump, name.toLowerCase() + " store");
    }

    private static void assertCount(String text, String regex, int expected,
                                    String what) {
        Matcher matcher = Pattern.compile(regex).matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        Asserts.assertEquals(count, expected, what);
    }

    private static void assertOffsetDecomposition(String dump, String name,
                                                  String direction,
                                                  int copies) {
        String lowerName = name.toLowerCase();
        switch (name) {
            case "Short":
            case "Char":
                assertFound(dump, "unsafe_unaligned_short_offset_even = and i64 .* 1",
                        lowerName + " " + direction + " even-offset branch");
                assertCount(dump,
                        "(load|store) atomic i16[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 2",
                        copies, lowerName + " " + direction + " 2-byte component");
                assertCount(dump,
                        "(load|store) atomic i8[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 1",
                        2 * copies,
                        lowerName + " " + direction + " 1-byte components");
                break;
            case "Int":
                assertFound(dump, "unsafe_unaligned_int_offset_aligned4 = and i64 .* 3",
                        lowerName + " " + direction + " divisible-by-4 branch");
                assertFound(dump, "unsafe_unaligned_int_offset_even = and i64 .* 1",
                        lowerName + " " + direction + " even-offset branch");
                assertCount(dump,
                        "(load|store) atomic i32[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 4",
                        copies,
                        lowerName + " " + direction + " 4-byte component");
                assertCount(dump,
                        "(load|store) atomic i16[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 2",
                        2 * copies,
                        lowerName + " " + direction + " 2-byte components");
                assertCount(dump,
                        "(load|store) atomic i8[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 1",
                        4 * copies,
                        lowerName + " " + direction + " 1-byte components");
                break;
            case "Long":
                assertFound(dump, "unsafe_unaligned_long_offset_aligned8 = and i64 .* 7",
                        lowerName + " " + direction + " divisible-by-8 branch");
                assertFound(dump, "unsafe_unaligned_long_offset_aligned4 = and i64 .* 3",
                        lowerName + " " + direction + " divisible-by-4 branch");
                assertFound(dump, "unsafe_unaligned_long_offset_even = and i64 .* 1",
                        lowerName + " " + direction + " even-offset branch");
                assertCount(dump,
                        "(load|store) atomic i64[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 8",
                        copies,
                        lowerName + " " + direction + " 8-byte component");
                assertCount(dump,
                        "(load|store) atomic i32[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 4",
                        2 * copies,
                        lowerName + " " + direction + " 4-byte components");
                assertCount(dump,
                        "(load|store) atomic i16[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 2",
                        4 * copies,
                        lowerName + " " + direction + " 2-byte components");
                assertCount(dump,
                        "(load|store) atomic i8[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align 1",
                        8 * copies,
                        lowerName + " " + direction + " 1-byte components");
                break;
            default:
                throw new AssertionError("unknown unaligned type " + name);
        }
    }

    private static void assertNoWrongComponentAlignment(String dump, String what) {
        Pattern wrongAlignment = Pattern.compile(
                "(load|store) atomic i8[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align (2|4|8)");
        Asserts.assertFalse(wrongAlignment.matcher(dump).find(),
                what + " has an over-aligned byte component");
        wrongAlignment = Pattern.compile(
                "(load|store) atomic i16[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|4|8)");
        Asserts.assertFalse(wrongAlignment.matcher(dump).find(),
                what + " has a misaligned 2-byte component");
        wrongAlignment = Pattern.compile(
                "(load|store) atomic i32[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|2|8)");
        Asserts.assertFalse(wrongAlignment.matcher(dump).find(),
                what + " has a misaligned 4-byte component");
        wrongAlignment = Pattern.compile(
                "(load|store) atomic i64[ ,].*%(unsafe_addr|unsafe_raw_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|2|4)");
        Asserts.assertFalse(wrongAlignment.matcher(dump).find(),
                what + " has a misaligned 8-byte component");
    }

    private static void assertNoInboundsGep(String dump, String what) {
        Pattern inboundsGep = Pattern.compile(
                "%(unsafe_addr[0-9]*|unsafe_unaligned_byte_addr[0-9]*|unsafe_unaligned_component_addr[0-9]*) = getelementptr inbounds");
        Asserts.assertFalse(inboundsGep.matcher(dump).find(),
                what + " must not use an inbounds GEP");
    }

    private static void checkOptimizedIR() throws Exception {
        for (String name : new String[] {"Short", "Char", "Int", "Long"}) {
            String loadDump = dumpFor("get" + name + "Unaligned", true);
            String storeDump = dumpFor("put" + name + "Unaligned", true);
            assertNoAtomicRuntimeCall(loadDump, name.toLowerCase() + " optimized load");
            assertNoAtomicRuntimeCall(storeDump, name.toLowerCase() + " optimized store");
            assertNoWrongComponentAlignment(loadDump, name.toLowerCase() + " optimized load");
            assertNoWrongComponentAlignment(storeDump, name.toLowerCase() + " optimized store");
        }
    }

    private static void assertNoAtomicRuntimeCall(String dump, String what) {
        Asserts.assertFalse(dump.contains("__atomic_load") || dump.contains("__atomic_store"),
                what + " must not depend on libatomic");
    }

    private static void checkNoNativeFallbacks() throws Exception {
        Pattern unsafeCall = Pattern.compile(
                "jdk_internal_misc_Unsafe_(get|put)(Short|Char|Int|Long)Unaligned\\(");
        for (boolean optimized : new boolean[] {false, true}) {
            for (Path dump : dumpFiles(optimized)) {
                Asserts.assertFalse(unsafeCall.matcher(readDump(dump)).find(),
                        "unexpected unaligned Unsafe native fallback in " + dump.getFileName());
            }
        }
    }

    private static String dumpFor(String methodName, boolean optimized) throws Exception {
        List<Path> dumps = dumpFiles(optimized).stream()
                                      .filter(p -> p.getFileName().toString()
                                                    .matches(".*_" + Pattern.quote(methodName) + "_.*"))
                                      .toList();
        Asserts.assertFalse(dumps.isEmpty(), "missing IR dump for " + methodName);
        return dumps.stream()
                    .flatMap(p -> readDump(p).lines())
                    .collect(Collectors.joining("\n"));
    }

    private static List<Path> dumpFiles(boolean optimized) throws Exception {
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("user.dir")))) {
            return files.filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return optimized == name.endsWith("_optimized.ll")
                                    && name.endsWith(".ll");
                        })
                        .toList();
        }
    }

    private static String readDump(Path path) {
        try {
            return Files.readAllLines(path).stream()
                         .map(line -> line.replaceAll("\\s+", " ").trim())
                         .collect(Collectors.joining("\n"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void assertFound(String text, String regex, String what) {
        Asserts.assertTrue(Pattern.compile(regex).matcher(text).find(),
                "missing expected IR for " + what + "; pattern: " + regex);
    }
}
