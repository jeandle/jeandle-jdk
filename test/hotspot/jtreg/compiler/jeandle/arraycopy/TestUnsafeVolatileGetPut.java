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
 * @summary Verify Unsafe volatile get/put intrinsics for every primitive
 *          and reference type, including cross-thread visibility and the
 *          seq_cst LLVM memory ordering.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -XX:+UseCompressedOops -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeVolatileGetPut*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafeVolatileGetPut*::getReferenceVolatileRawFallback
 *      compiler.jeandle.intrinsic.TestUnsafeVolatileGetPut
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUnsafeVolatileGetPut {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final int FINAL_VALUE = 0x76543210;
    private static final long VOLATILE_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis((long) Math.ceil(
            20 * Double.parseDouble(System.getProperty("test.timeout.factor", "1"))));
    private static volatile boolean executeReferenceVolatileFallback = false;

    static class Payload {
        boolean z;
        byte b;
        short s;
        char c;
        int i;
        long j;
        float f;
        double d;
        Object o;
    }

    // Dedicated wrappers keep the access shape visible in the frontend IR.
    public static boolean getBooleanVolatileField(Payload p, long off) {
        return U.getBooleanVolatile(p, off);
    }

    public static void putBooleanVolatileField(Payload p, long off, boolean v) {
        U.putBooleanVolatile(p, off, v);
    }

    public static byte getByteVolatileField(Payload p, long off) {
        return U.getByteVolatile(p, off);
    }

    public static void putByteVolatileField(Payload p, long off, byte v) {
        U.putByteVolatile(p, off, v);
    }

    public static short getShortVolatileField(Payload p, long off) {
        return U.getShortVolatile(p, off);
    }

    public static void putShortVolatileField(Payload p, long off, short v) {
        U.putShortVolatile(p, off, v);
    }

    public static char getCharVolatileField(Payload p, long off) {
        return U.getCharVolatile(p, off);
    }

    public static void putCharVolatileField(Payload p, long off, char v) {
        U.putCharVolatile(p, off, v);
    }

    public static int getIntVolatileField(Payload p, long off) {
        return U.getIntVolatile(p, off);
    }

    public static void putIntVolatileField(Payload p, long off, int v) {
        U.putIntVolatile(p, off, v);
    }

    public static long getLongVolatileField(Payload p, long off) {
        return U.getLongVolatile(p, off);
    }

    public static void putLongVolatileField(Payload p, long off, long v) {
        U.putLongVolatile(p, off, v);
    }

    public static float getFloatVolatileField(Payload p, long off) {
        return U.getFloatVolatile(p, off);
    }

    public static void putFloatVolatileField(Payload p, long off, float v) {
        U.putFloatVolatile(p, off, v);
    }

    public static double getDoubleVolatileField(Payload p, long off) {
        return U.getDoubleVolatile(p, off);
    }

    public static void putDoubleVolatileField(Payload p, long off, double v) {
        U.putDoubleVolatile(p, off, v);
    }

    public static Object getReferenceVolatileField(Payload p, long off)
            throws Exception {
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        nonNull.o = p.o;
        return U.getReferenceVolatile(nonNull, off);
    }

    public static void putReferenceVolatileField(Payload p, long off, Object v)
            throws Exception {
        p.o = v;
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        U.putReferenceVolatile(nonNull, off, v);
        Asserts.assertSame(nonNull.o, v, "volatile reference store");
    }

    public static Object getReferenceVolatileRawFallback(long addr, boolean execute) {
        if (execute) {
            return U.getReferenceVolatile(null, addr);
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        roundtrip();
        crossThreadVisibility();
        referenceVolatileNullBaseFallsBack();
        checkIR();
        System.out.println("TestUnsafeVolatileGetPut PASSED");
    }

    private static void roundtrip() throws Exception {
        Payload p = new Payload();

        long offZ = fieldOffset(Payload.class, "z");
        long offB = fieldOffset(Payload.class, "b");
        long offS = fieldOffset(Payload.class, "s");
        long offC = fieldOffset(Payload.class, "c");
        long offI = fieldOffset(Payload.class, "i");
        long offJ = fieldOffset(Payload.class, "j");
        long offF = fieldOffset(Payload.class, "f");
        long offD = fieldOffset(Payload.class, "d");
        long offO = fieldOffset(Payload.class, "o");

        putBooleanVolatileField(p, offZ, true);
        Asserts.assertTrue(getBooleanVolatileField(p, offZ) && p.z, "boolean volatile put/get");
        putByteVolatileField(p, offB, (byte) -5);
        Asserts.assertEquals(getByteVolatileField(p, offB), (byte) -5, "byte volatile put/get");
        putShortVolatileField(p, offS, (short) -1234);
        Asserts.assertEquals(getShortVolatileField(p, offS), (short) -1234, "short volatile put/get");
        putCharVolatileField(p, offC, 'J');
        Asserts.assertEquals(getCharVolatileField(p, offC), 'J', "char volatile put/get");
        putIntVolatileField(p, offI, 0xCAFEBABE);
        Asserts.assertEquals(getIntVolatileField(p, offI), 0xCAFEBABE, "int volatile put/get");
        putLongVolatileField(p, offJ, 0x1234567890ABCDEFL);
        Asserts.assertEquals(getLongVolatileField(p, offJ), 0x1234567890ABCDEFL, "long volatile put/get");
        putFloatVolatileField(p, offF, 1.25f);
        Asserts.assertEquals(getFloatVolatileField(p, offF), 1.25f, "float volatile put/get");
        putDoubleVolatileField(p, offD, -0.5);
        Asserts.assertEquals(getDoubleVolatileField(p, offD), -0.5, "double volatile put/get");

        Object obj = new Object();
        putReferenceVolatileField(p, offO, obj);
        Asserts.assertSame(getReferenceVolatileField(p, offO), obj, "reference volatile put/get");
        Asserts.assertSame(p.o, obj, "reference volatile store visible to field read");
    }

    private static void crossThreadVisibility() throws Exception {
        Payload p = new Payload();
        long off = fieldOffset(Payload.class, "i");
        AtomicReference<Throwable> readerFailure = new AtomicReference<>();

        Thread reader = new Thread(() -> {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(VOLATILE_TIMEOUT_MILLIS);
            int last = 0;
            while (System.nanoTime() < deadline) {
                int current = getIntVolatileField(p, off);
                if (current < last) {
                    readerFailure.set(new AssertionError(
                            "volatile read went backwards: " + last + " -> " + current));
                    return;
                }
                last = current;
                if (current == FINAL_VALUE) {
                    return;
                }
            }
            readerFailure.set(new AssertionError("volatile read did not observe final value"));
        });

        reader.start();
        for (int v = 1; v <= 100_000; v++) {
            putIntVolatileField(p, off, v);
        }
        putIntVolatileField(p, off, FINAL_VALUE);

        reader.join(VOLATILE_TIMEOUT_MILLIS + TimeUnit.SECONDS.toMillis(1));
        Asserts.assertFalse(reader.isAlive(), "volatile reader timed out");
        Throwable failure = readerFailure.get();
        if (failure != null) {
            throw new RuntimeException(failure);
        }
    }

    // A null-base reference access must stay on the ordinary Java fallback
    // path rather than becoming a raw pointer load.
    private static void referenceVolatileNullBaseFallsBack() {
        long addr = U.allocateMemory(8);
        try {
            Asserts.assertNull(
                    getReferenceVolatileRawFallback(addr, executeReferenceVolatileFallback),
                    "guarded null-base getReferenceVolatile wrapper");
        } finally {
            U.freeMemory(addr);
        }
    }

    private static void checkIR() throws Exception {
        // -Xcomp may compile a method more than once, so scan every frontend
        // dump instead of relying on one racy per-method file.
        String allDumps = dumpAllIR();

        assertVolatileLoad(allDumps, "i8", 1, "boolean");
        assertVolatileStore(allDumps, "i8", 1, "boolean");
        assertVolatileLoad(allDumps, "i8", 1, "byte");
        assertVolatileStore(allDumps, "i8", 1, "byte");
        assertVolatileFallback(allDumps, "getShortVolatile");
        assertVolatileFallback(allDumps, "putShortVolatile");
        assertVolatileFallback(allDumps, "getCharVolatile");
        assertVolatileFallback(allDumps, "putCharVolatile");
        assertVolatileFallback(allDumps, "getIntVolatile");
        assertVolatileFallback(allDumps, "putIntVolatile");
        assertVolatileFallback(allDumps, "getLongVolatile");
        assertVolatileFallback(allDumps, "putLongVolatile");
        assertVolatileFallback(allDumps, "getFloatVolatile");
        assertVolatileFallback(allDumps, "putFloatVolatile");
        assertVolatileFallback(allDumps, "getDoubleVolatile");
        assertVolatileFallback(allDumps, "putDoubleVolatile");
        assertVolatileLoad(allDumps, "ptr addrspace\\(3\\)", 4, "reference");
        assertVolatileStore(allDumps, "ptr addrspace\\(3\\)", 4, "reference");

        String fallbackDump = dumpFor("getReferenceVolatileRawFallback");
        assertFound(fallbackDump, "jdk_internal_misc_Unsafe_getReferenceVolatile\\(",
                "null-base reference volatile fallback");
        Asserts.assertFalse(fallbackDump.contains("unsafe_raw_addr"),
                "null-base reference volatile access must not become a raw pointer load");

        checkOnlyExpectedNativeFallbacks();
    }

    private static void assertVolatileLoad(String dumps, String type, int align, String what) {
        assertFound(dumps, "load atomic " + type + ", ptr addrspace\\(1\\) %unsafe_addr.*seq_cst, align " + align,
                what + " volatile load");
    }

    private static void assertVolatileStore(String dumps, String type, int align, String what) {
        assertFound(dumps, "store atomic " + type + " .*unsafe_addr.*seq_cst, align " + align,
                what + " volatile store");
    }

    private static void assertVolatileFallback(String dumps, String method) {
        assertFound(dumps, "jdk_internal_misc_Unsafe_" + method + "\\(",
                method + " unproven-alignment fallback");
    }

    private static String dumpAllIR() throws Exception {
        return dumpFiles().stream()
                          .flatMap(p -> readDump(p).lines())
                          .collect(Collectors.joining("\n"));
    }

    private static List<Path> dumpFiles() throws Exception {
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("user.dir")))) {
            return files.filter(Files::isRegularFile)
                        .filter(p -> p.getFileName().toString().endsWith(".ll"))
                        .filter(p -> !p.getFileName().toString().endsWith("_optimized.ll"))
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

    private static void checkOnlyExpectedNativeFallbacks() throws Exception {
        Pattern unsafeCall = Pattern.compile(
                "jdk_internal_misc_Unsafe_(get|put)(Reference|Boolean|Byte|Short|Char|Int|Long|Float|Double)Volatile\\(");
        List<String> fallbackDumps = new ArrayList<>();
        for (Path dump : dumpFiles()) {
            if (unsafeCall.matcher(readDump(dump)).find()) {
                fallbackDumps.add(dump.getFileName().toString());
            }
        }
        Asserts.assertFalse(fallbackDumps.isEmpty(),
                "expected reference and unproven-alignment volatile fallback calls");
        for (String dump : fallbackDumps) {
            Asserts.assertTrue(
                    dump.contains("getReferenceVolatileRawFallback") ||
                    isUnprovenAlignmentVolatileWrapper(dump),
                    "unexpected volatile Unsafe native fallback in " + dump);
        }
    }

    private static boolean isUnprovenAlignmentVolatileWrapper(String dump) {
        return dump.contains("ShortVolatileField") ||
               dump.contains("CharVolatileField") ||
               dump.contains("IntVolatileField") ||
               dump.contains("LongVolatileField") ||
               dump.contains("FloatVolatileField") ||
               dump.contains("DoubleVolatileField");
    }

    private static String dumpFor(String methodName) throws Exception {
        List<Path> dumps = dumpFiles().stream()
                                      .filter(p -> p.getFileName().toString().contains(methodName))
                                      .toList();
        Asserts.assertFalse(dumps.isEmpty(), "missing IR dump for " + methodName);
        return dumps.stream()
                    .flatMap(p -> readDump(p).lines())
                    .collect(Collectors.joining("\n"));
    }

    private static long fieldOffset(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        return U.objectFieldOffset(f);
    }

    private static void assertFound(String text, String regex, String what) {
        Asserts.assertTrue(Pattern.compile(regex).matcher(text).find(),
                "missing expected IR for " + what + "; pattern: " + regex);
    }
}
