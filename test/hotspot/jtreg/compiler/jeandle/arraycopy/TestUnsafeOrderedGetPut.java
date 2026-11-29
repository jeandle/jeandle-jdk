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
 * @summary Verify Unsafe acquire, release, and opaque get/put intrinsics for
 *          every primitive and reference type, including ordered publication
 *          and the exact LLVM atomic memory ordering.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -XX:+UseCompressedOops -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeOrderedGetPut*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafeOrderedGetPut*::*
 *      compiler.jeandle.intrinsic.TestUnsafeOrderedGetPut
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUnsafeOrderedGetPut {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final int FINAL_VALUE = 0x76543210;
    private static final long ORDERED_TIMEOUT_MILLIS = TimeUnit.SECONDS.toMillis((long) Math.ceil(
            20 * Double.parseDouble(System.getProperty("test.timeout.factor", "1"))));
    private static final byte[] ALIGNED_BYTES = new byte[64];
    private static final long ALIGNED_OFFSET = 16L;
    private static final Payload ALIGNED_PAYLOAD = new Payload();
    private static final long ALIGNED_REFERENCE_OFFSET;

    static {
        try {
            ALIGNED_REFERENCE_OFFSET = U.objectFieldOffset(
                    Payload.class.getDeclaredField("o"));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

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

    static class Ordered {
        int data;
        int flag;
    }

    static void releaseStore(Unsafe u, Ordered o, long dataOff, long flagOff, int v) {
        u.putInt(o, dataOff, v);
        u.putIntRelease(o, flagOff, v);
    }

    static int acquireLoad(Unsafe u, Ordered o, long dataOff, long flagOff) {
        int flag = u.getIntAcquire(o, flagOff);
        if (flag != 0) {
            int data = u.getInt(o, dataOff);
            return data < flag ? -2 : data;
        }
        return -1;
    }

    private static void alignedAcquireIR() throws Exception {
        U.getBooleanAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getByteAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getShortAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getCharAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getIntAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getLongAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getFloatAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getDoubleAcquire(ALIGNED_BYTES, ALIGNED_OFFSET);
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        U.getReferenceAcquire(nonNull, ALIGNED_REFERENCE_OFFSET);
    }

    private static void alignedReleaseIR() throws Exception {
        U.putBooleanRelease(ALIGNED_BYTES, ALIGNED_OFFSET, true);
        U.putByteRelease(ALIGNED_BYTES, ALIGNED_OFFSET, (byte) 1);
        U.putShortRelease(ALIGNED_BYTES, ALIGNED_OFFSET, (short) 1);
        U.putCharRelease(ALIGNED_BYTES, ALIGNED_OFFSET, 'A');
        U.putIntRelease(ALIGNED_BYTES, ALIGNED_OFFSET, 1);
        U.putLongRelease(ALIGNED_BYTES, ALIGNED_OFFSET, 1L);
        U.putFloatRelease(ALIGNED_BYTES, ALIGNED_OFFSET, 1.0f);
        U.putDoubleRelease(ALIGNED_BYTES, ALIGNED_OFFSET, 1.0);
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        U.putReferenceRelease(nonNull, ALIGNED_REFERENCE_OFFSET, new Object());
    }

    private static void alignedOpaqueGetIR() throws Exception {
        U.getBooleanOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getByteOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getShortOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getCharOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getIntOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getLongOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getFloatOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        U.getDoubleOpaque(ALIGNED_BYTES, ALIGNED_OFFSET);
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        U.getReferenceOpaque(nonNull, ALIGNED_REFERENCE_OFFSET);
    }

    private static void alignedOpaquePutIR() throws Exception {
        U.putBooleanOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, true);
        U.putByteOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, (byte) 1);
        U.putShortOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, (short) 1);
        U.putCharOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, 'A');
        U.putIntOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, 1);
        U.putLongOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, 1L);
        U.putFloatOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, 1.0f);
        U.putDoubleOpaque(ALIGNED_BYTES, ALIGNED_OFFSET, 1.0);
        Payload nonNull = (Payload) U.allocateInstance(Payload.class);
        U.putReferenceOpaque(nonNull, ALIGNED_REFERENCE_OFFSET, new Object());
    }

    public static boolean getBooleanAcquireField(Payload p, long off) {
        return U.getBooleanAcquire(p, off);
    }

    public static byte getByteAcquireField(Payload p, long off) {
        return U.getByteAcquire(p, off);
    }

    public static short getShortAcquireField(Payload p, long off) {
        return U.getShortAcquire(p, off);
    }

    public static char getCharAcquireField(Payload p, long off) {
        return U.getCharAcquire(p, off);
    }

    public static int getIntAcquireField(Payload p, long off) {
        return U.getIntAcquire(p, off);
    }

    public static long getLongAcquireField(Payload p, long off) {
        return U.getLongAcquire(p, off);
    }

    public static float getFloatAcquireField(Payload p, long off) {
        return U.getFloatAcquire(p, off);
    }

    public static double getDoubleAcquireField(Payload p, long off) {
        return U.getDoubleAcquire(p, off);
    }

    public static Object getReferenceAcquireField(Payload p, long off) {
        return U.getReferenceAcquire(p, off);
    }

    public static void putBooleanReleaseField(Payload p, long off, boolean v) {
        U.putBooleanRelease(p, off, v);
    }

    public static void putByteReleaseField(Payload p, long off, byte v) {
        U.putByteRelease(p, off, v);
    }

    public static void putShortReleaseField(Payload p, long off, short v) {
        U.putShortRelease(p, off, v);
    }

    public static void putCharReleaseField(Payload p, long off, char v) {
        U.putCharRelease(p, off, v);
    }

    public static void putIntReleaseField(Payload p, long off, int v) {
        U.putIntRelease(p, off, v);
    }

    public static void putLongReleaseField(Payload p, long off, long v) {
        U.putLongRelease(p, off, v);
    }

    public static void putFloatReleaseField(Payload p, long off, float v) {
        U.putFloatRelease(p, off, v);
    }

    public static void putDoubleReleaseField(Payload p, long off, double v) {
        U.putDoubleRelease(p, off, v);
    }

    public static void putReferenceReleaseField(Payload p, long off, Object v) {
        U.putReferenceRelease(p, off, v);
    }

    public static boolean getBooleanOpaqueField(Payload p, long off) {
        return U.getBooleanOpaque(p, off);
    }

    public static void putBooleanOpaqueField(Payload p, long off, boolean v) {
        U.putBooleanOpaque(p, off, v);
    }

    public static byte getByteOpaqueField(Payload p, long off) {
        return U.getByteOpaque(p, off);
    }

    public static void putByteOpaqueField(Payload p, long off, byte v) {
        U.putByteOpaque(p, off, v);
    }

    public static short getShortOpaqueField(Payload p, long off) {
        return U.getShortOpaque(p, off);
    }

    public static void putShortOpaqueField(Payload p, long off, short v) {
        U.putShortOpaque(p, off, v);
    }

    public static char getCharOpaqueField(Payload p, long off) {
        return U.getCharOpaque(p, off);
    }

    public static void putCharOpaqueField(Payload p, long off, char v) {
        U.putCharOpaque(p, off, v);
    }

    public static int getIntOpaqueField(Payload p, long off) {
        return U.getIntOpaque(p, off);
    }

    public static void putIntOpaqueField(Payload p, long off, int v) {
        U.putIntOpaque(p, off, v);
    }

    public static long getLongOpaqueField(Payload p, long off) {
        return U.getLongOpaque(p, off);
    }

    public static void putLongOpaqueField(Payload p, long off, long v) {
        U.putLongOpaque(p, off, v);
    }

    public static float getFloatOpaqueField(Payload p, long off) {
        return U.getFloatOpaque(p, off);
    }

    public static void putFloatOpaqueField(Payload p, long off, float v) {
        U.putFloatOpaque(p, off, v);
    }

    public static double getDoubleOpaqueField(Payload p, long off) {
        return U.getDoubleOpaque(p, off);
    }

    public static void putDoubleOpaqueField(Payload p, long off, double v) {
        U.putDoubleOpaque(p, off, v);
    }

    public static Object getReferenceOpaqueField(Payload p, long off) {
        return U.getReferenceOpaque(p, off);
    }

    public static void putReferenceOpaqueField(Payload p, long off, Object v) {
        U.putReferenceOpaque(p, off, v);
    }

    public static void main(String[] args) throws Exception {
        roundtripAcquireRelease();
        roundtripOpaque();
        orderedPublication();
        alignedAcquireIR();
        alignedReleaseIR();
        alignedOpaqueGetIR();
        alignedOpaquePutIR();
        checkIR();
        System.out.println("TestUnsafeOrderedGetPut PASSED");
    }

    private static void roundtripAcquireRelease() throws Exception {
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

        putBooleanReleaseField(p, offZ, true);
        Asserts.assertTrue(getBooleanAcquireField(p, offZ) && p.z,
                "boolean acquire/release round-trip");
        putByteReleaseField(p, offB, (byte) -5);
        Asserts.assertEquals(getByteAcquireField(p, offB), (byte) -5,
                "byte acquire/release round-trip");
        putShortReleaseField(p, offS, (short) -1234);
        Asserts.assertEquals(getShortAcquireField(p, offS), (short) -1234,
                "short acquire/release round-trip");
        putCharReleaseField(p, offC, 'J');
        Asserts.assertEquals(getCharAcquireField(p, offC), 'J',
                "char acquire/release round-trip");
        putIntReleaseField(p, offI, 0xCAFEBABE);
        Asserts.assertEquals(getIntAcquireField(p, offI), 0xCAFEBABE,
                "int acquire/release round-trip");
        putLongReleaseField(p, offJ, 0x1234567890ABCDEFL);
        Asserts.assertEquals(getLongAcquireField(p, offJ), 0x1234567890ABCDEFL,
                "long acquire/release round-trip");
        putFloatReleaseField(p, offF, 1.25f);
        Asserts.assertEquals(getFloatAcquireField(p, offF), 1.25f,
                "float acquire/release round-trip");
        putDoubleReleaseField(p, offD, -0.5);
        Asserts.assertEquals(getDoubleAcquireField(p, offD), -0.5,
                "double acquire/release round-trip");

        Object obj = new Object();
        putReferenceReleaseField(p, offO, obj);
        Asserts.assertSame(getReferenceAcquireField(p, offO), obj,
                "reference acquire/release round-trip");
    }

    private static void roundtripOpaque() throws Exception {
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

        putBooleanOpaqueField(p, offZ, true);
        Asserts.assertTrue(getBooleanOpaqueField(p, offZ) && p.z,
                "boolean opaque round-trip");
        putByteOpaqueField(p, offB, (byte) -5);
        Asserts.assertEquals(getByteOpaqueField(p, offB), (byte) -5,
                "byte opaque round-trip");
        putShortOpaqueField(p, offS, (short) -1234);
        Asserts.assertEquals(getShortOpaqueField(p, offS), (short) -1234,
                "short opaque round-trip");
        putCharOpaqueField(p, offC, 'J');
        Asserts.assertEquals(getCharOpaqueField(p, offC), 'J',
                "char opaque round-trip");
        putIntOpaqueField(p, offI, 0xCAFEBABE);
        Asserts.assertEquals(getIntOpaqueField(p, offI), 0xCAFEBABE,
                "int opaque round-trip");
        putLongOpaqueField(p, offJ, 0x1234567890ABCDEFL);
        Asserts.assertEquals(getLongOpaqueField(p, offJ), 0x1234567890ABCDEFL,
                "long opaque round-trip");
        putFloatOpaqueField(p, offF, 1.25f);
        Asserts.assertEquals(getFloatOpaqueField(p, offF), 1.25f,
                "float opaque round-trip");
        putDoubleOpaqueField(p, offD, -0.5);
        Asserts.assertEquals(getDoubleOpaqueField(p, offD), -0.5,
                "double opaque round-trip");

        Object obj = new Object();
        putReferenceOpaqueField(p, offO, obj);
        Asserts.assertSame(getReferenceOpaqueField(p, offO), obj,
                "reference opaque round-trip");
    }

    private static void orderedPublication() throws Exception {
        Ordered o = new Ordered();
        long dataOff = fieldOffset(Ordered.class, "data");
        long flagOff = fieldOffset(Ordered.class, "flag");
        AtomicReference<Throwable> consumerFailure = new AtomicReference<>();

        Thread consumer = new Thread(() -> {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ORDERED_TIMEOUT_MILLIS);
            int last = 0;
            while (System.nanoTime() < deadline) {
                int current = acquireLoad(U, o, dataOff, flagOff);
                if (current == -2) {
                    consumerFailure.set(new AssertionError(
                            "release store was observed without its data value"));
                    return;
                }
                if (current > last) {
                    last = current;
                }
                if (current == FINAL_VALUE) {
                    return;
                }
            }
            consumerFailure.set(new AssertionError("ordered pair was not observed"));
        });

        consumer.start();
        for (int v = 1; v <= 100_000; v++) {
            releaseStore(U, o, dataOff, flagOff, v);
        }
        releaseStore(U, o, dataOff, flagOff, FINAL_VALUE);

        consumer.join(ORDERED_TIMEOUT_MILLIS + TimeUnit.SECONDS.toMillis(1));
        Asserts.assertFalse(consumer.isAlive(), "ordered-pair consumer timed out");
        Throwable failure = consumerFailure.get();
        if (failure != null) {
            throw new RuntimeException(failure);
        }
    }

    private static void checkIR() throws Exception {
        checkAlignedAcquireReleaseOrdering();
        checkAlignedOpaqueOrdering();
        checkUnprovenAlignmentFallbacks();
    }

    private static void checkAlignedAcquireReleaseOrdering() throws Exception {
        String loadDump = dumpFor("alignedAcquireIR");
        String storeDump = dumpFor("alignedReleaseIR");
        assertAcquireLoad(loadDump, "i8", 1, "boolean");
        assertAcquireLoad(loadDump, "i8", 1, "byte");
        assertAcquireLoad(loadDump, "i16", 2, "short");
        assertAcquireLoad(loadDump, "i16", 2, "char");
        assertAcquireLoad(loadDump, "i32", 4, "int");
        assertAcquireLoad(loadDump, "i64", 8, "long");
        assertAcquireLoad(loadDump, "float", 4, "float");
        assertAcquireLoad(loadDump, "double", 8, "double");
        assertAcquireLoad(loadDump, "ptr addrspace\\(3\\)", 4, "reference");

        assertReleaseStore(storeDump, "i8", 1, "boolean");
        assertReleaseStore(storeDump, "i8", 1, "byte");
        assertReleaseStore(storeDump, "i16", 2, "short");
        assertReleaseStore(storeDump, "i16", 2, "char");
        assertReleaseStore(storeDump, "i32", 4, "int");
        assertReleaseStore(storeDump, "i64", 8, "long");
        assertReleaseStore(storeDump, "float", 4, "float");
        assertReleaseStore(storeDump, "double", 8, "double");
        assertReleaseStore(storeDump, "ptr addrspace\\(3\\)", 4, "reference");
    }

    private static void assertAcquireLoad(String dumps, String type, int align,
                                          String what) {
        assertFound(dumps,
                "load atomic " + type + ", ptr addrspace\\(1\\) %unsafe_addr.*acquire, align " + align,
                what + " acquire load");
    }

    private static void assertReleaseStore(String dumps, String type, int align,
                                            String what) {
        assertFound(dumps,
                "store atomic " + type + " .*unsafe_addr.*release, align " + align,
                what + " release store");
    }

    private static void checkAlignedOpaqueOrdering() throws Exception {
        String loadDump = dumpFor("alignedOpaqueGetIR");
        String storeDump = dumpFor("alignedOpaquePutIR");
        assertOpaqueLoad(loadDump, "i8", 1, "boolean");
        assertOpaqueLoad(loadDump, "i8", 1, "byte");
        assertOpaqueLoad(loadDump, "i16", 2, "short");
        assertOpaqueLoad(loadDump, "i16", 2, "char");
        assertOpaqueLoad(loadDump, "i32", 4, "int");
        assertOpaqueLoad(loadDump, "i64", 8, "long");
        assertOpaqueLoad(loadDump, "float", 4, "float");
        assertOpaqueLoad(loadDump, "double", 8, "double");
        assertOpaqueLoad(loadDump, "ptr addrspace\\(3\\)", 4, "reference");

        assertOpaqueStore(storeDump, "i8", 1, "boolean");
        assertOpaqueStore(storeDump, "i8", 1, "byte");
        assertOpaqueStore(storeDump, "i16", 2, "short");
        assertOpaqueStore(storeDump, "i16", 2, "char");
        assertOpaqueStore(storeDump, "i32", 4, "int");
        assertOpaqueStore(storeDump, "i64", 8, "long");
        assertOpaqueStore(storeDump, "float", 4, "float");
        assertOpaqueStore(storeDump, "double", 8, "double");
        assertOpaqueStore(storeDump, "ptr addrspace\\(3\\)", 4, "reference");
    }

    private static void assertOpaqueLoad(String dumps, String type, int align,
                                          String what) {
        assertFound(dumps,
                "load atomic " + type + ", ptr addrspace\\(1\\) %unsafe_addr.*monotonic, align " + align,
                what + " opaque load");
        assertNotStrongerOrdering(dumps, what + " opaque load");
    }

    private static void assertOpaqueStore(String dumps, String type, int align,
                                            String what) {
        assertFound(dumps,
                "store atomic " + type + " .*unsafe_addr.*monotonic, align " + align,
                what + " opaque store");
        assertNotStrongerOrdering(dumps, what + " opaque store");
    }

    private static void checkUnprovenAlignmentFallbacks() throws Exception {
        assertOrderedFallback("getShortAcquireField", "getShortAcquire");
        assertOrderedFallback("putShortReleaseField", "putShortRelease");
        assertOrderedFallback("getShortOpaqueField", "getShortOpaque");
        assertOrderedFallback("putShortOpaqueField", "putShortOpaque");

        assertOrderedFallback("getCharAcquireField", "getCharAcquire");
        assertOrderedFallback("putCharReleaseField", "putCharRelease");
        assertOrderedFallback("getCharOpaqueField", "getCharOpaque");
        assertOrderedFallback("putCharOpaqueField", "putCharOpaque");

        assertOrderedFallback("getIntAcquireField", "getIntAcquire");
        assertOrderedFallback("putIntReleaseField", "putIntRelease");
        assertOrderedFallback("getIntOpaqueField", "getIntOpaque");
        assertOrderedFallback("putIntOpaqueField", "putIntOpaque");

        assertOrderedFallback("getLongAcquireField", "getLongAcquire");
        assertOrderedFallback("putLongReleaseField", "putLongRelease");
        assertOrderedFallback("getLongOpaqueField", "getLongOpaque");
        assertOrderedFallback("putLongOpaqueField", "putLongOpaque");

        assertOrderedFallback("getFloatAcquireField", "getFloatAcquire");
        assertOrderedFallback("putFloatReleaseField", "putFloatRelease");
        assertOrderedFallback("getFloatOpaqueField", "getFloatOpaque");
        assertOrderedFallback("putFloatOpaqueField", "putFloatOpaque");

        assertOrderedFallback("getDoubleAcquireField", "getDoubleAcquire");
        assertOrderedFallback("putDoubleReleaseField", "putDoubleRelease");
        assertOrderedFallback("getDoubleOpaqueField", "getDoubleOpaque");
        assertOrderedFallback("putDoubleOpaqueField", "putDoubleOpaque");

        assertOrderedFallback("getReferenceAcquireField", "getReferenceAcquire");
        assertOrderedFallback("putReferenceReleaseField", "putReferenceRelease");
        assertOrderedFallback("getReferenceOpaqueField", "getReferenceOpaque");
        assertOrderedFallback("putReferenceOpaqueField", "putReferenceOpaque");
    }

    private static void assertOrderedFallback(String wrapper, String method)
            throws Exception {
        String dump = dumpFor(wrapper);
        assertFound(dump, "jdk_internal_misc_Unsafe_" + method + "\\(",
                wrapper + " unproven-alignment fallback");
        Asserts.assertFalse(Pattern.compile(
                "%unsafe_addr = getelementptr").matcher(dump).find(),
                wrapper + " must not compute an Unsafe LLVM address");
        Asserts.assertFalse(Pattern.compile(
                "(load|store) atomic .*%unsafe_addr").matcher(dump).find(),
                wrapper + " must not emit an Unsafe LLVM access");
    }

    private static void assertNotStrongerOrdering(String dump, String what) {
        Pattern strongerOrdering = Pattern.compile(
                "(load|store) atomic .*%unsafe_addr.*(acquire|release|seq_cst), align");
        Asserts.assertFalse(strongerOrdering.matcher(dump).find(),
                what + " claims stronger than monotonic ordering");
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

    private static List<Path> dumpFiles() throws Exception {
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("user.dir")))) {
            return files.filter(Files::isRegularFile)
                        .filter(p -> {
                            String name = p.getFileName().toString();
                            return name.endsWith(".ll") && !name.endsWith("_optimized.ll");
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

    private static long fieldOffset(Class<?> c, String name) throws Exception {
        Field field = c.getDeclaredField(name);
        return U.objectFieldOffset(field);
    }
}
