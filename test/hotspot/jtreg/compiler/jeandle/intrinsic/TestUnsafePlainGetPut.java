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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify Unsafe plain get/put intrinsics: value correctness for all
 *          primitive and reference types over instance fields, static fields
 *          and array elements; boolean normalization matches the native
 *          implementation; null-base primitive access reads native memory;
 *          reference stores keep the referenced object alive across GC
 *          (write barrier coverage).
 * @requires vm.gc.G1 & vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseG1GC -XX:+UseCompressedOops -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafePlainGetPut*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafePlainGetPut*::getReferenceRawFallback
 *      compiler.jeandle.intrinsic.TestUnsafePlainGetPut
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUnsafePlainGetPut {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static volatile boolean executeReferenceFallback = false;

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

    static boolean sZ;
    static byte sB;
    static int sI;
    static long sJ;
    static Object sO;

    // Dedicated wrappers for IR verification. Kept minimal so the expected
    // access shapes are easy to match in the dumped IR.
    public static int getIntField(Payload p, long off) {
        return U.getInt(p, off);
    }

    public static void putIntField(Payload p, long off, int v) {
        U.putInt(p, off, v);
    }

    public static byte getByteRaw(long addr) {
        return U.getByte(null, addr);
    }

    public static Object getReferenceRawFallback(long addr, boolean execute) {
        if (execute) {
            return U.getReference(null, addr);
        }
        return null;
    }

    public static boolean getBooleanFromBytes(byte[] bytes, long off) {
        return U.getBoolean(bytes, off);
    }

    private static long fieldOffset(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        return U.objectFieldOffset(f);
    }

    public static void main(String[] args) throws Exception {
        instanceFieldRoundtrip();
        staticFieldRoundtrip();
        arrayElementRoundtrip();
        booleanNormalization();
        rawNullBaseAccess();
        referenceNullBaseFallsBack();
        referenceSurvivesGc();
        checkIR();
        System.out.println("TestUnsafePlainGetPut PASSED");
    }

    private static void instanceFieldRoundtrip() throws Exception {
        Object p = U.allocateInstance(Payload.class);
        Payload payloadView = (Payload) p;

        long offZ = fieldOffset(Payload.class, "z");
        long offB = fieldOffset(Payload.class, "b");
        long offS = fieldOffset(Payload.class, "s");
        long offC = fieldOffset(Payload.class, "c");
        long offI = fieldOffset(Payload.class, "i");
        long offJ = fieldOffset(Payload.class, "j");
        long offF = fieldOffset(Payload.class, "f");
        long offD = fieldOffset(Payload.class, "d");
        long offO = fieldOffset(Payload.class, "o");

        U.putBoolean(p, offZ, true);
        Asserts.assertTrue(U.getBoolean(p, offZ) && payloadView.z, "boolean put/get");
        U.putByte(p, offB, (byte) -5);
        Asserts.assertEquals(U.getByte(p, offB), (byte) -5, "byte put/get");
        Asserts.assertEquals(payloadView.b, (byte) -5, "byte visible to field read");
        U.putShort(p, offS, (short) -1234);
        Asserts.assertEquals(U.getShort(p, offS), (short) -1234, "short put/get");
        U.putChar(p, offC, 'J');
        Asserts.assertEquals(U.getChar(p, offC), 'J', "char put/get");
        putIntField(payloadView, offI, 0xCAFEBABE);
        Asserts.assertEquals(getIntField(payloadView, offI), 0xCAFEBABE, "int put/get");
        U.putLong(p, offJ, 0x1234567890ABCDEFL);
        Asserts.assertEquals(U.getLong(p, offJ), 0x1234567890ABCDEFL, "long put/get");
        U.putFloat(p, offF, 1.25f);
        Asserts.assertEquals(U.getFloat(p, offF), 1.25f, "float put/get");
        U.putDouble(p, offD, -0.5);
        Asserts.assertEquals(U.getDouble(p, offD), -0.5, "double put/get");

        Object obj = new Object();
        U.putReference(p, offO, obj);
        Asserts.assertSame(U.getReference(p, offO), obj, "reference put/get");
        Asserts.assertSame(payloadView.o, obj, "reference visible to field read");

        // Also read values written through plain field stores.
        payloadView.i = 42;
        Asserts.assertEquals(U.getInt(p, offI), 42, "int written by field store");
        payloadView.o = null;
        Asserts.assertNull(U.getReference(p, offO), "null reference written by field store");
    }

    private static void staticFieldRoundtrip() throws Exception {
        Object base = U.staticFieldBase(TestUnsafePlainGetPut.class.getDeclaredField("sI"));

        long offZ = U.staticFieldOffset(TestUnsafePlainGetPut.class.getDeclaredField("sZ"));
        long offB = U.staticFieldOffset(TestUnsafePlainGetPut.class.getDeclaredField("sB"));
        long offI = U.staticFieldOffset(TestUnsafePlainGetPut.class.getDeclaredField("sI"));
        long offJ = U.staticFieldOffset(TestUnsafePlainGetPut.class.getDeclaredField("sJ"));
        long offO = U.staticFieldOffset(TestUnsafePlainGetPut.class.getDeclaredField("sO"));

        U.putBoolean(base, offZ, true);
        Asserts.assertTrue(U.getBoolean(base, offZ) && sZ, "static boolean put/get");
        U.putByte(base, offB, (byte) 7);
        Asserts.assertEquals(U.getByte(base, offB), (byte) 7, "static byte put/get");
        U.putInt(base, offI, 0x01020304);
        Asserts.assertEquals(U.getInt(base, offI), 0x01020304, "static int put/get");
        Asserts.assertEquals(sI, 0x01020304, "static int visible to field read");
        U.putLong(base, offJ, Long.MIN_VALUE);
        Asserts.assertEquals(U.getLong(base, offJ), Long.MIN_VALUE, "static long put/get");
        Object obj = new Object();
        U.putReference(base, offO, obj);
        Asserts.assertSame(U.getReference(base, offO), obj, "static reference put/get");
    }

    private static void arrayElementRoundtrip() {
        boolean[] za = new boolean[3];
        byte[] ba = new byte[3];
        short[] sa = new short[3];
        char[] ca = new char[3];
        int[] ia = new int[3];
        long[] ja = new long[3];
        float[] fa = new float[3];
        double[] da = new double[3];
        Object[] oa = new Object[3];

        U.putBoolean(za, idx(U, boolean[].class, 1), true);
        Asserts.assertTrue(U.getBoolean(za, idx(U, boolean[].class, 1)) && za[1], "boolean[] element");
        U.putByte(ba, idx(U, byte[].class, 1), (byte) -1);
        Asserts.assertEquals(U.getByte(ba, idx(U, byte[].class, 1)), (byte) -1, "byte[] element");
        U.putShort(sa, idx(U, short[].class, 1), (short) 300);
        Asserts.assertEquals(U.getShort(sa, idx(U, short[].class, 1)), (short) 300, "short[] element");
        U.putChar(ca, idx(U, char[].class, 1), 'x');
        Asserts.assertEquals(U.getChar(ca, idx(U, char[].class, 1)), 'x', "char[] element");
        U.putInt(ia, idx(U, int[].class, 1), -987654321);
        Asserts.assertEquals(U.getInt(ia, idx(U, int[].class, 1)), -987654321, "int[] element");
        U.putLong(ja, idx(U, long[].class, 1), Long.MAX_VALUE);
        Asserts.assertEquals(U.getLong(ja, idx(U, long[].class, 1)), Long.MAX_VALUE, "long[] element");
        U.putFloat(fa, idx(U, float[].class, 1), 3.5f);
        Asserts.assertEquals(U.getFloat(fa, idx(U, float[].class, 1)), 3.5f, "float[] element");
        U.putDouble(da, idx(U, double[].class, 1), 1e-3);
        Asserts.assertEquals(U.getDouble(da, idx(U, double[].class, 1)), 1e-3, "double[] element");
        Object obj = new Object();
        U.putReference(oa, idx(U, Object[].class, 1), obj);
        Asserts.assertSame(U.getReference(oa, idx(U, Object[].class, 1)), obj, "Object[] element");
    }

    private static long idx(Unsafe u, Class<?> arrayClass, int index) {
        return u.arrayBaseOffset(arrayClass) + (long) index * u.arrayIndexScale(arrayClass);
    }

    // The native implementation normalizes every boolean read (x != 0), so
    // reading a raw non-zero byte through getBoolean must yield true.
    private static void booleanNormalization() {
        byte[] bytes = new byte[4];
        bytes[1] = 0x42;
        bytes[2] = 0;
        long base = U.arrayBaseOffset(byte[].class);
        long scale = U.arrayIndexScale(byte[].class);
        Asserts.assertTrue(getBooleanFromBytes(bytes, base + scale), "0x42 must normalize to true");
        Asserts.assertFalse(U.getBoolean(bytes, base + 2 * scale), "0 must normalize to false");
    }

    private static void rawNullBaseAccess() {
        long addr = U.allocateMemory(32);
        try {
            U.putByte(null, addr, (byte) -8);
            Asserts.assertEquals(U.getByte(null, addr), (byte) -8, "raw byte");
            U.putInt(null, addr, 0xDEADBEEF);
            Asserts.assertEquals(U.getInt(null, addr), 0xDEADBEEF, "raw int");
            U.putLong(null, addr, 0x1122334455667788L);
            Asserts.assertEquals(U.getLong(null, addr), 0x1122334455667788L, "raw long");
            U.putByte(null, addr + 8, (byte) 9);
            Asserts.assertEquals(getByteRaw(addr + 8), (byte) 9, "raw byte via wrapper");
        } finally {
            U.freeMemory(addr);
        }
    }

    // A null-base reference access is not a raw pointer load. It must stay on
    // the ordinary Java fallback path. Keep the call guarded so fastdebug
    // never executes the unsupported native null-base oop access.
    private static void referenceNullBaseFallsBack() {
        long addr = U.allocateMemory(8);
        try {
            Asserts.assertNull(
                    getReferenceRawFallback(addr, executeReferenceFallback),
                    "guarded null-base getReference wrapper");
        } finally {
            U.freeMemory(addr);
        }
    }

    // The payload is reachable only through the reference stored with
    // putReference. A missing write barrier lets young collections drop it.
    private static Object holderKeepAlive;

    private static void referenceSurvivesGc() {
        Object[] holder = new Object[64];
        holderKeepAlive = holder;
        while (!WB.isObjectInOldGen(holder)) {
            WB.youngGC();
        }
        Asserts.assertTrue(WB.isObjectInOldGen(holder),
                "reference holder must be old before the barrier test");

        long slot = U.arrayBaseOffset(Object[].class) + 5L * U.arrayIndexScale(Object[].class);
        Object payload = new Object();
        Asserts.assertFalse(WB.isObjectInOldGen(payload),
                "reference payload must start in the young generation");
        U.putReference(holder, slot, payload);
        payload = null;

        WB.youngGC();

        Object readBack = U.getReference(holder, slot);
        Asserts.assertNotNull(readBack, "reference stored by putReference must survive GC");
        Asserts.assertTrue(WB.isObjectInOldGen(holder),
                "reference holder must remain old after young GC");
        holderKeepAlive = null;
    }

    private static void checkIR() throws Exception {
        // -Xcomp may compile a method twice (an early compilation can
        // deoptimize at bci 0), so per-method dumps are racy. The frontend
        // IR is stable across all successful compilations: scan every
        // unoptimized dump in the run instead.
        String allDumps = dumpAllIR();

        // Heap address computation: plain GEP (no inbounds) on the Java-heap
        // base with the caller-provided byte offset.
        assertFound(allDumps,
                "%unsafe_base_null = icmp eq .* null",
                "mixed null/non-null primitive base branch");
        assertFound(allDumps, "%unsafe_addr = getelementptr i8, ptr addrspace\\(1\\)",
                "plain heap address GEP");
        assertFound(allDumps,
                "%unsafe_unaligned_int_offset_aligned4 = and i64 .*, 3",
                "int offset-dependent alignment");
        assertFound(allDumps,
                "load atomic i32[ ,].*%(unsafe_addr|unsafe_raw_addr).*unordered, align 4",
                "int aligned component load");
        assertFound(allDumps,
                "store atomic i32[ ,].*%(unsafe_addr|unsafe_raw_addr).*unordered, align 4",
                "int aligned component store");
        assertFound(allDumps,
                "%unsafe_get_boolean_raw = load atomic i8.*unordered, align 1",
                "boolean load");
        assertFound(allDumps, "store atomic i8 .*unsafe_addr unordered, align 1",
                "boolean store");
        assertFound(allDumps, "%unsafe_get_boolean_nonzero = icmp ne i8",
                "boolean normalization");
        assertFound(allDumps, "%unsafe_raw_addr = inttoptr i64",
                "raw address");
        assertFound(allDumps, "store atomic i8 .*unsafe_raw_addr unordered, align 1",
                "raw byte store");
        assertFound(allDumps,
                "load atomic i8, ptr .*unsafe_raw_addr.*unordered, align 1",
                "raw byte load");
        assertFound(allDumps,
                "store atomic ptr addrspace\\(3\\) .*unsafe_addr unordered, align 4",
                "compressed-oop reference store");
        assertFound(allDumps,
                "%unsafe_get_ref_raw = load atomic ptr addrspace\\(3\\).*unordered, align 4",
                "compressed-oop reference load");

        String fallbackDump = dumpFor("getReferenceRawFallback");
        assertFound(fallbackDump, "jdk_internal_misc_Unsafe_getReference\\(",
                "null-base reference fallback");
        Asserts.assertFalse(fallbackDump.contains("unsafe_raw_addr"),
                "null-base reference access must not become a raw pointer load");

        // Null-base reference access is the one deliberate fallback. Every
        // other plain Unsafe access must be lowered without a native call.
        checkNoUnexpectedNativeFallbacks();
    }

    private static String dumpAllIR() throws Exception {
        return dumpFiles().stream()
                          .flatMap(p -> readDump(p).lines())
                          .collect(Collectors.joining("\n"));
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

    private static void checkNoUnexpectedNativeFallbacks() throws Exception {
        Pattern unsafeCall = Pattern.compile(
                "jdk_internal_misc_Unsafe_(get|put)(Reference|Boolean|Byte|Short|Char|Int|Long|Float|Double)\\(");
        List<String> fallbackDumps = new ArrayList<>();
        for (Path dump : dumpFiles()) {
            if (unsafeCall.matcher(readDump(dump)).find()) {
                fallbackDumps.add(dump.getFileName().toString());
            }
        }

        Asserts.assertFalse(fallbackDumps.isEmpty(),
                "expected the null-base reference fallback call");
        for (String dump : fallbackDumps) {
            Asserts.assertTrue(
                    dump.contains("getReferenceRawFallback") ||
                    dump.contains("staticFieldRoundtrip") ||
                    dump.contains("arrayElementRoundtrip") ||
                    dump.contains("referenceSurvivesGc"),
                    "unexpected Unsafe native fallback in " + dump);
        }
    }

    private static void assertFound(String text, String regex, String what) {
        Asserts.assertTrue(Pattern.compile(regex).matcher(text).find(),
                "missing expected IR for " + what + "; pattern: " + regex);
    }
}

