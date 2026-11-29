/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it under
 * the terms of the GNU General Public License version 2 only, as published
 * by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included with the LICENSE file that
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation, Inc.,
 * 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify Unsafe reference get/put intrinsics, ordering, null-base
 *          fallback, narrow/wide oop representation, and GC write barriers.
 * @requires vm.gc.G1 & vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions
 *      -XX:+WhiteBoxAPI -XX:+UseG1GC
 *      compiler.jeandle.intrinsic.TestUnsafeReferenceGetPut
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUnsafeReferenceGetPut {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final boolean EXECUTE_NULL_REFERENCE_ACCESS = false;
    private static Object holderKeepAlive;

    static class Payload {
        Object o;
    }

    static Object staticReference;

    // Non-null allocation wrappers cover the intrinsified path. Unsafe
    // allocation is used so the successful result can carry a non-null fact.
    public static Object plainReferenceRoundTrip(long off, Object value)
            throws Exception {
        Object base = U.allocateInstance(Payload.class);
        U.putReference(base, off, value);
        return U.getReference(base, off);
    }

    public static Object volatileReferenceRoundTrip(long off, Object value)
            throws Exception {
        Object base = U.allocateInstance(Payload.class);
        U.putReferenceVolatile(base, off, value);
        return U.getReferenceVolatile(base, off);
    }

    public static Object releaseAcquireReferenceRoundTrip(long off, Object value)
            throws Exception {
        Object base = U.allocateInstance(Payload.class);
        U.putReferenceRelease(base, off, value);
        return U.getReferenceAcquire(base, off);
    }

    public static Object opaqueReferenceRoundTrip(long off, Object value)
            throws Exception {
        Object base = U.allocateInstance(Payload.class);
        U.putReferenceOpaque(base, off, value);
        return U.getReferenceOpaque(base, off);
    }

    // Nullable-argument wrappers intentionally expose a statically unknown base.
    // Each guarded call must remain an ordinary Unsafe invoke.
    public static Object getReferenceNullableBase(Object base, long off, boolean execute) {
        if (execute) {
            return U.getReference(base, off);
        }
        return null;
    }

    public static void putReferenceNullableBase(Object base, long off, Object value, boolean execute) {
        if (execute) {
            U.putReference(base, off, value);
        }
    }

    public static Object getReferenceVolatileNullableBase(Object base, long off, boolean execute) {
        if (execute) {
            return U.getReferenceVolatile(base, off);
        }
        return null;
    }

    public static void putReferenceVolatileNullableBase(Object base, long off, Object value, boolean execute) {
        if (execute) {
            U.putReferenceVolatile(base, off, value);
        }
    }

    public static Object getReferenceAcquireNullableBase(Object base, long off, boolean execute) {
        if (execute) {
            return U.getReferenceAcquire(base, off);
        }
        return null;
    }

    public static void putReferenceReleaseNullableBase(Object base, long off, Object value, boolean execute) {
        if (execute) {
            U.putReferenceRelease(base, off, value);
        }
    }

    public static Object getReferenceOpaqueNullableBase(Object base, long off, boolean execute) {
        if (execute) {
            return U.getReferenceOpaque(base, off);
        }
        return null;
    }

    public static void putReferenceOpaqueNullableBase(Object base, long off, Object value, boolean execute) {
        if (execute) {
            U.putReferenceOpaque(base, off, value);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && args[0].equals("child")) {
            childMain(args[1]);
            return;
        }

        checkChild(true);
        checkChild(false);
        System.out.println("TestUnsafeReferenceGetPut PASSED");
    }

    private static void checkChild(boolean compressedOops) throws Exception {
        String mode = compressedOops ? "compressed" : "uncompressed";
        Path dumpDir = Files.createTempDirectory("jeandle_unsafe_reference_" + mode);

        List<String> command = new ArrayList<>(List.of(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-Xbootclasspath/a:.",
                "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+WhiteBoxAPI",
                "-XX:+UseG1GC",
                compressedOops ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops",
                "-Xcomp",
                "-Xbatch",
                "-XX:-TieredCompilation",
                "-XX:+UseJeandleCompiler",
                "-XX:+JeandleDumpIR",
                "-XX:JeandleDumpDirectory=" + dumpDir,
                "-XX:CompileCommand=compileonly,*TestUnsafeReferenceGetPut*::*",
                "-XX:CompileCommand=dontinline,*TestUnsafeReferenceGetPut*::*",
                TestUnsafeReferenceGetPut.class.getName(),
                "child",
                mode));

        OutputAnalyzer output = ProcessTools.executeCommand(
                ProcessTools.createLimitedTestJavaProcessBuilder(command));
        output.shouldHaveExitValue(0)
              .shouldContain("CHILD PASSED " + mode);

        checkIR(dumpDir, compressedOops);
    }

    private static void childMain(String mode) throws Exception {
        long off = fieldOffset(Payload.class, "o");
        Object expected = new Object();

        Asserts.assertSame(plainReferenceRoundTrip(off, expected), expected,
                "plain reference round-trip");
        Asserts.assertSame(volatileReferenceRoundTrip(off, expected), expected,
                "volatile reference round-trip");
        Asserts.assertSame(releaseAcquireReferenceRoundTrip(off, expected), expected,
                "release/acquire reference round-trip");
        Asserts.assertSame(opaqueReferenceRoundTrip(off, expected), expected,
                "opaque reference round-trip");

        staticFieldRoundTrip();
        arrayElementRoundTrip();
        nullReferenceStoreRoundTrip();
        referenceNullableBaseFallsBack();
        referenceSurvivesRepeatedYoungGc();
        System.out.println("CHILD PASSED " + mode);
    }

    private static void staticFieldRoundTrip() throws Exception {
        Field field = TestUnsafeReferenceGetPut.class.getDeclaredField("staticReference");
        Object base = U.staticFieldBase(field);
        long off = U.staticFieldOffset(field);
        Object expected = new Object();

        U.putReference(base, off, expected);
        Asserts.assertSame(U.getReference(base, off), expected,
                "static reference put/get");
        Asserts.assertSame(staticReference, expected,
                "static reference store visible to field read");
    }

    private static void arrayElementRoundTrip() {
        Object[] array = new Object[4];
        long off = U.arrayBaseOffset(Object[].class) +
                   2L * U.arrayIndexScale(Object[].class);
        Object expected = new Object();

        U.putReference(array, off, expected);
        Asserts.assertSame(U.getReference(array, off), expected,
                "array reference put/get");
        Asserts.assertSame(array[2], expected,
                "array reference store visible to element read");
    }

    private static void nullReferenceStoreRoundTrip() throws Exception {
        Object base = U.allocateInstance(Payload.class);
        long off = fieldOffset(Payload.class, "o");

        U.putReference(base, off, null);
        Asserts.assertNull(U.getReference(base, off),
                "Unsafe null reference load");
        Asserts.assertNull(((Payload) base).o,
                "ordinary field read after Unsafe null reference store");
    }

    private static void referenceNullableBaseFallsBack() {
        long off = 0;
        Object value = null;

        Asserts.assertNull(
                getReferenceNullableBase(null, off, EXECUTE_NULL_REFERENCE_ACCESS),
                "guarded nullable getReference");
        putReferenceNullableBase(null, off, value, EXECUTE_NULL_REFERENCE_ACCESS);

        Asserts.assertNull(
                getReferenceVolatileNullableBase(null, off, EXECUTE_NULL_REFERENCE_ACCESS),
                "guarded nullable getReferenceVolatile");
        putReferenceVolatileNullableBase(null, off, value, EXECUTE_NULL_REFERENCE_ACCESS);

        Asserts.assertNull(
                getReferenceAcquireNullableBase(null, off, EXECUTE_NULL_REFERENCE_ACCESS),
                "guarded nullable getReferenceAcquire");
        putReferenceReleaseNullableBase(null, off, value, EXECUTE_NULL_REFERENCE_ACCESS);

        Asserts.assertNull(
                getReferenceOpaqueNullableBase(null, off, EXECUTE_NULL_REFERENCE_ACCESS),
                "guarded nullable getReferenceOpaque");
        putReferenceOpaqueNullableBase(null, off, value, EXECUTE_NULL_REFERENCE_ACCESS);
    }

    // The holder is old and the payload is young. The only root to the payload
    // after the store is the old holder's field, so a missing write barrier
    // lets repeated young collections drop it.
    private static void referenceSurvivesRepeatedYoungGc() throws Exception {
        Object[] holder = new Object[64];
        holderKeepAlive = holder;
        while (!WB.isObjectInOldGen(holder)) {
            WB.youngGC();
        }
        Asserts.assertTrue(WB.isObjectInOldGen(holder),
                "reference holder must be old before the barrier test");

        long slot = U.arrayBaseOffset(Object[].class) +
                    5L * U.arrayIndexScale(Object[].class);
        Object payload = new Object();
        Asserts.assertFalse(WB.isObjectInOldGen(payload),
                "reference payload must start in the young generation");
        U.putReference(holder, slot, payload);
        payload = null;

        for (int gc = 1; gc <= 3; gc++) {
            WB.youngGC();
            Object readBack = U.getReference(holder, slot);
            Asserts.assertNotNull(readBack,
                    "reference must survive young GC " + gc);
            Asserts.assertTrue(WB.isObjectInOldGen(holder),
                    "reference holder must remain old after young GC " + gc);
        }
        holderKeepAlive = null;
    }

    private static long fieldOffset(Class<?> c, String name) throws Exception {
        return U.objectFieldOffset(c.getDeclaredField(name));
    }

    private static void checkIR(Path dumpDir, boolean compressed) throws Exception {
        String oopType = compressed ? "ptr addrspace\\(3\\)" : "ptr addrspace\\(1\\)";
        String align = compressed ? "4" : "8";

        checkRoundTripIR(dumpDir, "plainReferenceRoundTrip", oopType, "unordered", align);
        checkRoundTripIR(dumpDir, "volatileReferenceRoundTrip", oopType, "seq_cst", align);
        checkRoundTripIR(dumpDir, "releaseAcquireReferenceRoundTrip", oopType, "release", "acquire", align);
        checkRoundTripIR(dumpDir, "opaqueReferenceRoundTrip", oopType, "monotonic", align);

        checkNullableFallback(dumpDir, "getReferenceNullableBase",
                "jdk_internal_misc_Unsafe_getReference\\(");
        checkNullableFallback(dumpDir, "putReferenceNullableBase",
                "jdk_internal_misc_Unsafe_putReference\\(");
        checkNullableFallback(dumpDir, "getReferenceVolatileNullableBase",
                "jdk_internal_misc_Unsafe_getReferenceVolatile\\(");
        checkNullableFallback(dumpDir, "putReferenceVolatileNullableBase",
                "jdk_internal_misc_Unsafe_putReferenceVolatile\\(");
        checkNullableFallback(dumpDir, "getReferenceAcquireNullableBase",
                "jdk_internal_misc_Unsafe_getReferenceAcquire\\(");
        checkNullableFallback(dumpDir, "putReferenceReleaseNullableBase",
                "jdk_internal_misc_Unsafe_putReferenceRelease\\(");
        checkNullableFallback(dumpDir, "getReferenceOpaqueNullableBase",
                "jdk_internal_misc_Unsafe_getReferenceOpaque\\(");
        checkNullableFallback(dumpDir, "putReferenceOpaqueNullableBase",
                "jdk_internal_misc_Unsafe_putReferenceOpaque\\(");

        checkNoUnexpectedNativeFallbacks(dumpDir);

        String optimizedIR = readDumps(dumpDir, true);
        Asserts.assertFalse(optimizedIR.contains("__atomic_load"),
                "reference access must not lower to libatomic load");
        Asserts.assertFalse(optimizedIR.contains("__atomic_store"),
                "reference access must not lower to libatomic store");
    }

    private static void checkRoundTripIR(Path dumpDir, String methodName,
                                          String oopType, String ordering,
                                          String align) throws Exception {
        checkRoundTripIR(dumpDir, methodName, oopType, ordering, ordering, align);
    }

    private static void checkRoundTripIR(Path dumpDir, String methodName,
                                          String oopType, String storeOrdering,
                                          String loadOrdering, String align)
            throws Exception {
        String frontend = dumpFor(dumpDir, methodName, false);
        String optimized = dumpFor(dumpDir, methodName, true);

        assertFound(frontend, "%unsafe_addr = getelementptr i8, ptr addrspace\\(1\\)",
                methodName + " Java-heap Unsafe address");
        assertReferenceStore(frontend, oopType, storeOrdering, align,
                methodName + " reference store");
        assertReferenceLoad(frontend, oopType, loadOrdering, align,
                methodName + " reference load");

        assertFound(optimized, "jeandle\\.pre_barrier\\.exit:",
                methodName + " pre-barrier");
        assertFound(optimized, "jeandle\\.post_barrier\\.exit:",
                methodName + " post-barrier");
        assertFound(optimized,
                "store atomic i8 0, ptr %card_adr[^\\n]*release, align 1",
                methodName + " card-table barrier");
    }

    private static void checkNullableFallback(Path dumpDir, String methodName,
                                                String unsafeCallRegex)
            throws Exception {
        String dump = dumpFor(dumpDir, methodName, false);
        assertFound(dump, unsafeCallRegex, methodName + " ordinary Unsafe invoke");
        Asserts.assertFalse(dump.contains("unsafe_raw_addr"),
                methodName + " must not become a raw pointer access");
        Asserts.assertFalse(dump.contains("%unsafe_addr"),
                methodName + " must not emit a reference memory access");
    }

    private static void assertReferenceStore(String text, String oopType,
                                              String ordering, String align,
                                              String what) {
        assertFound(text, "store atomic " + oopType + " .*unsafe_addr " +
                          ordering + ", align " + align, what);
    }

    private static void assertReferenceLoad(String text, String oopType,
                                             String ordering, String align,
                                             String what) {
        assertFound(text, "%unsafe_get_ref_raw[0-9]* = load atomic " + oopType +
                          ".*" + ordering + ", align " + align, what);
    }

    private static void checkNoUnexpectedNativeFallbacks(Path dumpDir) throws Exception {
        Pattern unsafeCall = Pattern.compile(
                "jdk_internal_misc_Unsafe_(get|put)Reference(Volatile|Acquire|Release|Opaque)?\\(");
        List<String> fallbackDumps = new ArrayList<>();
        for (Path dump : dumpFiles(dumpDir, false)) {
            if (unsafeCall.matcher(readDump(dump)).find()) {
                fallbackDumps.add(dump.getFileName().toString());
            }
        }

        Asserts.assertFalse(fallbackDumps.isEmpty(),
                "expected nullable-base reference fallback calls");
        for (String dump : fallbackDumps) {
            Asserts.assertTrue(
                    dump.contains("NullableBase") ||
                    dump.contains("staticFieldRoundTrip") ||
                    dump.contains("arrayElementRoundTrip") ||
                    dump.contains("referenceSurvivesRepeatedYoungGc"),
                    "unexpected reference native fallback in " + dump);
        }
    }

    private static String readDumps(Path dumpDir, boolean optimized) throws Exception {
        return dumpFiles(dumpDir, optimized).stream()
                .flatMap(path -> readDump(path).lines())
                .collect(Collectors.joining("\n"));
    }

    private static String dumpFor(Path dumpDir, String methodName,
                                  boolean optimized) throws Exception {
        List<Path> dumps = dumpFiles(dumpDir, optimized).stream()
                .filter(path -> path.getFileName().toString().contains(methodName))
                .toList();
        Asserts.assertFalse(dumps.isEmpty(),
                "missing IR dump for " + methodName + (optimized ? " optimized" : ""));
        return dumps.stream()
                .flatMap(path -> readDump(path).lines())
                .collect(Collectors.joining("\n"));
    }

    private static List<Path> dumpFiles(Path dumpDir, boolean optimized) throws Exception {
        try (Stream<Path> files = Files.list(dumpDir)) {
            return files.filter(Files::isRegularFile)
                        .filter(path -> {
                            String name = path.getFileName().toString();
                            return optimized
                                    ? name.endsWith("_optimized.ll")
                                    : name.endsWith(".ll") && !name.endsWith("_optimized.ll");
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
