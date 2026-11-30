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
 * @summary Audit all Unsafe plain, volatile, ordered, opaque, and unaligned
 *          memory-access intrinsics, including their disabled fallback path.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeMemoryAccessIR
 */

package compiler.jeandle.intrinsic;

import compiler.jeandle.fileCheck.FileCheck;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class TestUnsafeMemoryAccessIR {

    private static final String NATIVE_UNSAFE_CALL =
            "(call|invoke).*jdk_internal_misc_Unsafe_(get|put)" +
            "(Reference|Boolean|Byte|Short|Char|Int|Long|Float|Double)" +
            "(Volatile|Acquire|Release|Opaque|Unaligned)?\\(";

    private static final List<TypeSpec> TYPES = List.of(
            new TypeSpec("Reference", Object.class, "ptr addrspace\\(3\\)", 4),
            new TypeSpec("Boolean", boolean.class, "i8", 1),
            new TypeSpec("Byte", byte.class, "i8", 1),
            new TypeSpec("Short", short.class, "i16", 2),
            new TypeSpec("Char", char.class, "i16", 2),
            new TypeSpec("Int", int.class, "i32", 4),
            new TypeSpec("Long", long.class, "i64", 8),
            new TypeSpec("Float", float.class, "float", 4),
            new TypeSpec("Double", double.class, "double", 8));

    private static final List<AccessCase> CASES = buildCases();

    public static void main(String[] args) throws Exception {
        Asserts.assertEquals(CASES.size(), 80, "Unsafe memory-access audit count");
        assertCaseInventory();

        Path intrinsicDir = Files.createTempDirectory("unsafe-memory-intrinsic");
        runChild(intrinsicDir, false);
        checkIntrinsicIR(intrinsicDir);

        Path fallbackDir = Files.createTempDirectory("unsafe-memory-fallback");
        runChild(fallbackDir, true);
        checkFallbackIR(fallbackDir);

        System.out.println("TestUnsafeMemoryAccessIR PASSED");
    }

    private static void runChild(Path dumpDir, boolean disableIntrinsics)
            throws Exception {
        List<String> command = new ArrayList<>(List.of(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                "-Xbatch",
                "-XX:-TieredCompilation",
                "-XX:+UseJeandleCompiler",
                "-Xcomp",
                "-Xlog:jeandle=debug",
                "-XX:+UnlockDiagnosticVMOptions",
                "-XX:+JeandleDumpIR",
                "-XX:JeandleDumpDirectory=" + dumpDir,
                "-XX:+UseCompressedOops",
                "-XX:CompileCommand=compileonly," +
                        MemoryAccessWrapper.class.getName() + "::*",
                "-XX:CompileCommand=dontinline," +
                        MemoryAccessWrapper.class.getName() + "::*"));

        if (disableIntrinsics) {
            command.add("-XX:DisableIntrinsic=" + CASES.stream()
                    .map(AccessCase::vmIntrinsic)
                    .collect(Collectors.joining(",")));
        }
        command.add(MemoryAccessWrapper.class.getName());

        OutputAnalyzer output = ProcessTools.executeCommand(
                ProcessTools.createLimitedTestJavaProcessBuilder(command));
        output.shouldHaveExitValue(0)
              .shouldContain("MemoryAccessWrapper PASSED");
    }

    private static void checkIntrinsicIR(Path dumpDir) throws Exception {
        for (AccessCase access : CASES) {
            if (access.unaligned()) {
                checkUnalignedIR(dumpDir, access);
                continue;
            }

            if (usesPlainDecomposition(access)) {
                checkPlainDecomposedIR(dumpDir, access);
                continue;
            }

            FileCheck check = new FileCheck(dumpDir.toString(),
                    access.method(), false);
            check.checkPattern(expectedAccessPattern(access));
            if (!access.load() && !access.type().name().equals("Reference") &&
                    access.ordering().equals("seq_cst")) {
                check.checkPatternAnywhere("fence seq_cst");
            }
            if (isMultiBytePrimitive(access) &&
                    !access.ordering().equals("unordered")) {
                check.checkPatternAnywhere("unsafe_alignment_guard_fail");
            }
            check.checkNotPattern(NATIVE_UNSAFE_CALL);
        }
    }

    private static void checkFallbackIR(Path dumpDir) throws Exception {
        for (AccessCase access : CASES) {
            FileCheck check = new FileCheck(dumpDir.toString(),
                    access.method(), false);
            check.checkPattern("(call|invoke).*jdk_internal_misc_Unsafe_" +
                    access.unsafeMethod() + "\\(");
            check.checkNotPattern("%unsafe_addr = getelementptr");
            check.checkNotPattern("load atomic .*%unsafe_addr");
            check.checkNotPattern("store atomic .*%unsafe_addr");
            check.checkNotPattern("unsafe_unaligned_");
        }
    }

    private static String expectedAccessPattern(AccessCase access) {
        String type = access.type().llvmType();
        String ordering = access.ordering();

        if (access.unaligned()) {
            String operation = access.load() ? "load" : "store";
            return operation + " atomic .*%(unsafe_addr|unsafe_unaligned_component_addr).*" +
                    ordering + ", align [1248]";
        }

        if (access.load()) {
            if (access.type().name().equals("Reference")) {
                return "%unsafe_get_ref_raw[0-9]* = load atomic " + type +
                        ".*" + ordering + ", align " + access.type().align();
            }
            if (access.type().name().equals("Boolean")) {
                return "%unsafe_get_boolean_raw[0-9]* = load atomic " + type +
                        ".*" + ordering + ", align " + access.type().align();
            }
            return "load atomic " + type + ", ptr addrspace\\(1\\) %unsafe_addr.*" +
                    ordering + ", align " + access.type().align();
        }

        String storeOrdering = ordering.equals("seq_cst") &&
                !access.type().name().equals("Reference") ? "release" : ordering;
        return "store atomic " + type + " .*ptr addrspace\\(1\\) %unsafe_addr.*" +
                storeOrdering +
                ", align " + access.type().align();
    }

    private static boolean isMultiBytePrimitive(AccessCase access) {
        return !access.type().name().equals("Reference") &&
                access.type().align() > 1;
    }

    private static boolean usesPlainDecomposition(AccessCase access) {
        return isMultiBytePrimitive(access) && !access.unaligned() &&
                access.ordering().equals("unordered");
    }

    private static void checkPlainDecomposedIR(Path dumpDir,
                                                AccessCase access)
            throws Exception {
        FileCheck check = new FileCheck(dumpDir.toString(),
                access.method(), false);
        check.checkPatternAnywhere(
                "%unsafe_base_null[0-9]* = icmp eq .* null");
        check.checkPatternAnywhere(
                "%unsafe_raw_addr[0-9]* = inttoptr i64 .* to ptr");
        check.checkPatternAnywhere(
                "%unsafe_addr[0-9]* = getelementptr i8, .*");

        String predicate = switch (access.type().name()) {
            case "Short", "Char" -> "short_offset_even";
            case "Int", "Float" -> "int_offset_aligned4";
            case "Long", "Double" -> "long_offset_aligned8";
            default -> throw new AssertionError(
                    "unexpected decomposed type " + access.type().name());
        };
        check.checkPatternAnywhere(
                "%unsafe_unaligned_" + predicate + "[0-9]* = and i64 .*");
        check.checkNotPattern(NATIVE_UNSAFE_CALL);
    }

    private static void assertCaseInventory() {
        Asserts.assertEquals(
                CASES.stream().map(AccessCase::vmIntrinsic).distinct().count(),
                80L, "distinct Unsafe vmIntrinsic IDs");
        Asserts.assertEquals(
                CASES.stream().map(AccessCase::unsafeMethod).distinct().count(),
                80L, "distinct Unsafe Java method names");
        Asserts.assertEquals(
                CASES.stream().map(access -> access.method().getName()).distinct().count(),
                80L, "distinct audit wrapper method names");

        Asserts.assertEquals(groupSize("plain"), 18L, "plain Unsafe access group size");
        Asserts.assertEquals(groupSize("volatile"), 18L, "volatile Unsafe access group size");
        Asserts.assertEquals(groupSize("acquire"), 9L, "acquire Unsafe access group size");
        Asserts.assertEquals(groupSize("release"), 9L, "release Unsafe access group size");
        Asserts.assertEquals(groupSize("opaque"), 18L, "opaque Unsafe access group size");
        Asserts.assertEquals(groupSize("unaligned"), 8L, "unaligned Unsafe access group size");
    }

    private static long groupSize(String prefix) {
        return CASES.stream()
                .filter(access -> access.method().getName().startsWith(prefix))
                .count();
    }

    private static void checkUnalignedIR(Path dumpDir, AccessCase access)
            throws Exception {
        FileCheck check = new FileCheck(dumpDir.toString(),
                access.method(), false);
        String dump = dumpText(dumpDir, access.method());
        String name = access.type().name();
        String direction = access.load() ? "load" : "store";

        check.checkPatternAnywhere(
                "%unsafe_addr = getelementptr i8, ptr addrspace\\(1\\)");

        if (name.equals("Short")) {
            check.checkPatternAnywhere(
                    "unsafe_unaligned_short_offset_even = and i64 .* 1");
            if (access.load()) {
                check.checkPatternAnywhere("sext i16 .* to i32");
            } else {
                check.checkPatternAnywhere("trunc i32 .* to i16");
            }
        } else if (name.equals("Char")) {
            check.checkPatternAnywhere(
                    "unsafe_unaligned_short_offset_even = and i64 .* 1");
            if (access.load()) {
                check.checkPatternAnywhere("zext i16 .* to i32");
            } else {
                check.checkPatternAnywhere("trunc i32 .* to i16");
            }
        } else if (name.equals("Int")) {
            if (access.load()) {
                check.checkPatternAnywhere(
                        "unsafe_unaligned_whole_load[0-9]* = load volatile i32[ ,].*%unsafe_addr.*align 1");
                check.checkNotPattern("unsafe_unaligned_component_(addr|load)");
                check.checkNotPattern("unsafe_unaligned_int_offset_");
                check.checkNotPattern(NATIVE_UNSAFE_CALL);
                return;
            }
            check.checkPatternAnywhere(
                    "unsafe_unaligned_int_offset_aligned4 = and i64 .* 3");
            check.checkPatternAnywhere(
                    "unsafe_unaligned_int_offset_even = and i64 .* 1");
        } else if (name.equals("Long")) {
            if (access.load()) {
                check.checkPatternAnywhere(
                        "unsafe_unaligned_whole_load[0-9]* = load volatile i64[ ,].*%unsafe_addr.*align 1");
                check.checkNotPattern("unsafe_unaligned_component_(addr|load)");
                check.checkNotPattern("unsafe_unaligned_long_offset_");
                check.checkNotPattern(NATIVE_UNSAFE_CALL);
                return;
            }
            check.checkPatternAnywhere(
                    "unsafe_unaligned_long_offset_aligned8 = and i64 .* 7");
            check.checkPatternAnywhere(
                    "unsafe_unaligned_long_offset_aligned4 = and i64 .* 3");
            check.checkPatternAnywhere(
                    "unsafe_unaligned_long_offset_even = and i64 .* 1");
        } else {
            throw new AssertionError("unknown unaligned type " + name);
        }

        switch (name) {
            case "Short":
            case "Char":
                assertCount(dump, componentPattern(direction, "i16", 2), 1,
                        name + " " + direction + " 2-byte component");
                assertCount(dump, componentPattern(direction, "i8", 1), 2,
                        name + " " + direction + " 1-byte components");
                break;
            case "Int":
                assertCount(dump, componentPattern(direction, "i32", 4), 1,
                        name + " " + direction + " 4-byte component");
                assertCount(dump, componentPattern(direction, "i16", 2), 2,
                        name + " " + direction + " 2-byte components");
                assertCount(dump, componentPattern(direction, "i8", 1), 4,
                        name + " " + direction + " 1-byte components");
                break;
            case "Long":
                assertCount(dump, componentPattern(direction, "i64", 8), 1,
                        name + " " + direction + " 8-byte component");
                assertCount(dump, componentPattern(direction, "i32", 4), 2,
                        name + " " + direction + " 4-byte components");
                assertCount(dump, componentPattern(direction, "i16", 2), 4,
                        name + " " + direction + " 2-byte components");
                assertCount(dump, componentPattern(direction, "i8", 1), 8,
                        name + " " + direction + " 1-byte components");
                break;
            default:
                throw new AssertionError("unknown unaligned type " + name);
        }

        assertNoWrongComponentAlignment(dump, name + " " + direction);
        assertNoInboundsGep(dump, name + " " + direction);
        check.checkNotPattern(NATIVE_UNSAFE_CALL);
    }

    private static String componentPattern(String direction, String type,
                                           int align) {
        return direction + " atomic " + type + "[ ,].*ptr addrspace\\(1\\) " +
                "%(unsafe_addr|unsafe_unaligned_component_addr[0-9]*).*align " + align;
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

    private static void assertNoWrongComponentAlignment(String dump, String what) {
        assertNotPattern(dump,
                "(load|store) atomic i8[ ,].*%(unsafe_addr|unsafe_unaligned_component_addr[0-9]*).*align (2|4|8)",
                what + " has an over-aligned byte component");
        assertNotPattern(dump,
                "(load|store) atomic i16[ ,].*%(unsafe_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|4|8)",
                what + " has a misaligned 2-byte component");
        assertNotPattern(dump,
                "(load|store) atomic i32[ ,].*%(unsafe_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|2|8)",
                what + " has a misaligned 4-byte component");
        assertNotPattern(dump,
                "(load|store) atomic i64[ ,].*%(unsafe_addr|unsafe_unaligned_component_addr[0-9]*).*align (1|2|4)",
                what + " has a misaligned 8-byte component");
    }

    private static void assertNoInboundsGep(String dump, String what) {
        assertNotPattern(dump,
                "%(unsafe_addr[0-9]*|unsafe_unaligned_component_addr[0-9]*) = getelementptr inbounds",
                what + " must not use an inbounds GEP");
    }

    private static void assertNotPattern(String text, String regex, String what) {
        Asserts.assertFalse(Pattern.compile(regex).matcher(text).find(), what);
    }

    private static String dumpText(Path dumpDir, Method method) throws Exception {
        return Files.readAllLines(dumpFile(dumpDir, method)).stream()
                .map(line -> line.replaceAll("\\s+", " ").trim())
                .filter(line -> !line.isEmpty())
                .collect(Collectors.joining("\n"));
    }

    private static Path dumpFile(Path dumpDir, Method method) throws Exception {
        String prefix = method.getDeclaringClass().getName().replace('.', '_') +
                "_" + method.getName();
        try (var files = Files.list(dumpDir)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith(prefix) &&
                                name.endsWith(".ll") &&
                                !name.endsWith("_optimized.ll");
                    })
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .reduce((first, second) -> second)
                    .orElseThrow(() -> new AssertionError(
                            "No matched IR dump found for " + method.getName()));
        }
    }

    private static List<AccessCase> buildCases() {
        List<AccessCase> cases = new ArrayList<>();

        for (TypeSpec type : TYPES) {
            addAlignedCase(cases, "plain", "get", type, "unordered", "");
            addAlignedCase(cases, "plain", "put", type, "unordered", "");
            addAlignedCase(cases, "volatile", "get", type, "seq_cst", "Volatile");
            addAlignedCase(cases, "volatile", "put", type, "seq_cst", "Volatile");
            addAlignedCase(cases, "acquire", "get", type, "acquire", "Acquire");
            addAlignedCase(cases, "release", "put", type, "release", "Release");
            addAlignedCase(cases, "opaque", "get", type, "monotonic", "Opaque");
            addAlignedCase(cases, "opaque", "put", type, "monotonic", "Opaque");
        }

        for (TypeSpec type : TYPES) {
            if (type.unaligned()) {
                addUnalignedCase(cases, "get", type);
                addUnalignedCase(cases, "put", type);
            }
        }
        return cases;
    }

    private static void addAlignedCase(List<AccessCase> cases, String mode,
                                       String operation, TypeSpec type,
                                       String ordering, String suffix) {
        String methodName = mode + capitalize(operation) + type.name();
        String unsafeMethod = operation + type.name() + suffix;
        String vmIntrinsic = "_" + unsafeMethod;
        Class<?>[] parameters = operation.equals("get")
                ? new Class<?>[] {MemoryAccessWrapper.Payload.class, long.class}
                : new Class<?>[] {MemoryAccessWrapper.Payload.class, long.class,
                    type.javaType()};
        Method method = method(methodName, parameters);
        cases.add(new AccessCase(vmIntrinsic, unsafeMethod, method,
                operation.equals("get"), type, ordering, false));
    }

    private static void addUnalignedCase(List<AccessCase> cases,
                                         String operation, TypeSpec type) {
        String methodName = "unaligned" + capitalize(operation) + type.name();
        String unsafeMethod = operation + type.name() + "Unaligned";
        String vmIntrinsic = "_" + unsafeMethod;
        Class<?>[] parameters = operation.equals("get")
                ? new Class<?>[] {byte[].class, long.class}
                : new Class<?>[] {byte[].class, long.class, type.javaType()};
        Method method = method(methodName, parameters);
        cases.add(new AccessCase(vmIntrinsic, unsafeMethod, method,
                operation.equals("get"), type, "unordered", true));
    }

    private static Method method(String name, Class<?>... parameters) {
        try {
            return MemoryAccessWrapper.class.getDeclaredMethod(name, parameters);
        } catch (ReflectiveOperationException e) {
            throw new LinkageError("missing Unsafe audit wrapper " + name, e);
        }
    }

    private static String capitalize(String value) {
        return Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private record TypeSpec(String name, Class<?> javaType, String llvmType,
                            int align) {
        boolean unaligned() {
            return name.equals("Short") || name.equals("Char") ||
                    name.equals("Int") || name.equals("Long");
        }
    }

    private record AccessCase(String vmIntrinsic, String unsafeMethod,
                              Method method, boolean load, TypeSpec type,
                              String ordering, boolean unaligned) {
    }

    static class MemoryAccessWrapper {
        private static final Unsafe U = Unsafe.getUnsafe();
        private static final Object REFERENCE_VALUE = new Object();
        private static final boolean BOOLEAN_VALUE = true;
        private static final byte BYTE_VALUE = (byte) -55;
        private static final short SHORT_VALUE = (short) 0xF201;
        private static final char CHAR_VALUE = (char) 0xBEEF;
        private static final int INT_VALUE = 0x89ABCDEF;
        private static final long LONG_VALUE = 0x0102030405060708L;
        private static final float FLOAT_VALUE = Float.intBitsToFloat(0x7F123456);
        private static final double DOUBLE_VALUE =
                Double.longBitsToDouble(0x7FEDCBA987654321L);

        static final class Payload {
            Object referenceField;
            boolean booleanField;
            byte byteField;
            short shortField;
            char charField;
            int intField;
            long longField;
            float floatField;
            double doubleField;
        }

        public static void main(String[] args) throws Exception {
            Payload payload = new Payload();
            checkPlain(payload);
            checkVolatile(payload);
            checkAcquireRelease(payload);
            checkOpaque(payload);
            checkUnaligned();
            System.out.println("MemoryAccessWrapper PASSED");
        }

        private static void checkPlain(Payload p) throws Exception {
            plainPutReference(p, offset("referenceField"), REFERENCE_VALUE);
            Asserts.assertSame(plainGetReference(p, offset("referenceField")),
                    REFERENCE_VALUE, "plain reference");

            plainPutBoolean(p, offset("booleanField"), BOOLEAN_VALUE);
            Asserts.assertTrue(plainGetBoolean(p, offset("booleanField")),
                    "plain boolean");

            plainPutByte(p, offset("byteField"), BYTE_VALUE);
            Asserts.assertEquals(plainGetByte(p, offset("byteField")), BYTE_VALUE,
                    "plain byte");

            plainPutShort(p, offset("shortField"), SHORT_VALUE);
            Asserts.assertEquals(plainGetShort(p, offset("shortField")), SHORT_VALUE,
                    "plain short");

            plainPutChar(p, offset("charField"), CHAR_VALUE);
            Asserts.assertEquals(plainGetChar(p, offset("charField")), CHAR_VALUE,
                    "plain char");

            plainPutInt(p, offset("intField"), INT_VALUE);
            Asserts.assertEquals(plainGetInt(p, offset("intField")), INT_VALUE,
                    "plain int");

            plainPutLong(p, offset("longField"), LONG_VALUE);
            Asserts.assertEquals(plainGetLong(p, offset("longField")), LONG_VALUE,
                    "plain long");

            plainPutFloat(p, offset("floatField"), FLOAT_VALUE);
            Asserts.assertTrue(Float.floatToIntBits(
                    plainGetFloat(p, offset("floatField"))) ==
                    Float.floatToIntBits(FLOAT_VALUE), "plain float");

            plainPutDouble(p, offset("doubleField"), DOUBLE_VALUE);
            Asserts.assertTrue(Double.doubleToLongBits(
                    plainGetDouble(p, offset("doubleField"))) ==
                    Double.doubleToLongBits(DOUBLE_VALUE), "plain double");
        }

        private static void checkVolatile(Payload p) throws Exception {
            volatilePutReference(p, offset("referenceField"), REFERENCE_VALUE);
            Asserts.assertSame(volatileGetReference(p, offset("referenceField")),
                    REFERENCE_VALUE, "volatile reference");

            volatilePutBoolean(p, offset("booleanField"), BOOLEAN_VALUE);
            Asserts.assertTrue(volatileGetBoolean(p, offset("booleanField")),
                    "volatile boolean");

            volatilePutByte(p, offset("byteField"), BYTE_VALUE);
            Asserts.assertEquals(volatileGetByte(p, offset("byteField")), BYTE_VALUE,
                    "volatile byte");

            volatilePutShort(p, offset("shortField"), SHORT_VALUE);
            Asserts.assertEquals(volatileGetShort(p, offset("shortField")), SHORT_VALUE,
                    "volatile short");

            volatilePutChar(p, offset("charField"), CHAR_VALUE);
            Asserts.assertEquals(volatileGetChar(p, offset("charField")), CHAR_VALUE,
                    "volatile char");

            volatilePutInt(p, offset("intField"), INT_VALUE);
            Asserts.assertEquals(volatileGetInt(p, offset("intField")), INT_VALUE,
                    "volatile int");

            volatilePutLong(p, offset("longField"), LONG_VALUE);
            Asserts.assertEquals(volatileGetLong(p, offset("longField")), LONG_VALUE,
                    "volatile long");

            volatilePutFloat(p, offset("floatField"), FLOAT_VALUE);
            Asserts.assertTrue(Float.floatToIntBits(
                    volatileGetFloat(p, offset("floatField"))) ==
                    Float.floatToIntBits(FLOAT_VALUE), "volatile float");

            volatilePutDouble(p, offset("doubleField"), DOUBLE_VALUE);
            Asserts.assertTrue(Double.doubleToLongBits(
                    volatileGetDouble(p, offset("doubleField"))) ==
                    Double.doubleToLongBits(DOUBLE_VALUE), "volatile double");
        }

        private static void checkAcquireRelease(Payload p) throws Exception {
            releasePutReference(p, offset("referenceField"), REFERENCE_VALUE);
            Asserts.assertSame(acquireGetReference(p, offset("referenceField")),
                    REFERENCE_VALUE, "release/acquire reference");

            releasePutBoolean(p, offset("booleanField"), BOOLEAN_VALUE);
            Asserts.assertTrue(acquireGetBoolean(p, offset("booleanField")),
                    "release/acquire boolean");

            releasePutByte(p, offset("byteField"), BYTE_VALUE);
            Asserts.assertEquals(acquireGetByte(p, offset("byteField")), BYTE_VALUE,
                    "release/acquire byte");

            releasePutShort(p, offset("shortField"), SHORT_VALUE);
            Asserts.assertEquals(acquireGetShort(p, offset("shortField")), SHORT_VALUE,
                    "release/acquire short");

            releasePutChar(p, offset("charField"), CHAR_VALUE);
            Asserts.assertEquals(acquireGetChar(p, offset("charField")), CHAR_VALUE,
                    "release/acquire char");

            releasePutInt(p, offset("intField"), INT_VALUE);
            Asserts.assertEquals(acquireGetInt(p, offset("intField")), INT_VALUE,
                    "release/acquire int");

            releasePutLong(p, offset("longField"), LONG_VALUE);
            Asserts.assertEquals(acquireGetLong(p, offset("longField")), LONG_VALUE,
                    "release/acquire long");

            releasePutFloat(p, offset("floatField"), FLOAT_VALUE);
            Asserts.assertTrue(Float.floatToIntBits(
                    acquireGetFloat(p, offset("floatField"))) ==
                    Float.floatToIntBits(FLOAT_VALUE), "release/acquire float");

            releasePutDouble(p, offset("doubleField"), DOUBLE_VALUE);
            Asserts.assertTrue(Double.doubleToLongBits(
                    acquireGetDouble(p, offset("doubleField"))) ==
                    Double.doubleToLongBits(DOUBLE_VALUE), "release/acquire double");
        }

        private static void checkOpaque(Payload p) throws Exception {
            opaquePutReference(p, offset("referenceField"), REFERENCE_VALUE);
            Asserts.assertSame(opaqueGetReference(p, offset("referenceField")),
                    REFERENCE_VALUE, "opaque reference");

            opaquePutBoolean(p, offset("booleanField"), BOOLEAN_VALUE);
            Asserts.assertTrue(opaqueGetBoolean(p, offset("booleanField")),
                    "opaque boolean");

            opaquePutByte(p, offset("byteField"), BYTE_VALUE);
            Asserts.assertEquals(opaqueGetByte(p, offset("byteField")), BYTE_VALUE,
                    "opaque byte");

            opaquePutShort(p, offset("shortField"), SHORT_VALUE);
            Asserts.assertEquals(opaqueGetShort(p, offset("shortField")), SHORT_VALUE,
                    "opaque short");

            opaquePutChar(p, offset("charField"), CHAR_VALUE);
            Asserts.assertEquals(opaqueGetChar(p, offset("charField")), CHAR_VALUE,
                    "opaque char");

            opaquePutInt(p, offset("intField"), INT_VALUE);
            Asserts.assertEquals(opaqueGetInt(p, offset("intField")), INT_VALUE,
                    "opaque int");

            opaquePutLong(p, offset("longField"), LONG_VALUE);
            Asserts.assertEquals(opaqueGetLong(p, offset("longField")), LONG_VALUE,
                    "opaque long");

            opaquePutFloat(p, offset("floatField"), FLOAT_VALUE);
            Asserts.assertTrue(Float.floatToIntBits(
                    opaqueGetFloat(p, offset("floatField"))) ==
                    Float.floatToIntBits(FLOAT_VALUE), "opaque float");

            opaquePutDouble(p, offset("doubleField"), DOUBLE_VALUE);
            Asserts.assertTrue(Double.doubleToLongBits(
                    opaqueGetDouble(p, offset("doubleField"))) ==
                    Double.doubleToLongBits(DOUBLE_VALUE), "opaque double");
        }

        private static void checkUnaligned() {
            long base = Unsafe.ARRAY_BYTE_BASE_OFFSET;
            long off = base + 1;

            byte[] shortBytes = new byte[16];
            unalignedPutShort(shortBytes, off, SHORT_VALUE);
            Asserts.assertEquals(unalignedGetShort(shortBytes, off), SHORT_VALUE,
                    "unaligned short");

            byte[] charBytes = new byte[16];
            unalignedPutChar(charBytes, off, CHAR_VALUE);
            Asserts.assertEquals(unalignedGetChar(charBytes, off), CHAR_VALUE,
                    "unaligned char");

            byte[] intBytes = new byte[16];
            unalignedPutInt(intBytes, off, INT_VALUE);
            Asserts.assertEquals(unalignedGetInt(intBytes, off), INT_VALUE,
                    "unaligned int");

            byte[] longBytes = new byte[16];
            unalignedPutLong(longBytes, off, LONG_VALUE);
            Asserts.assertEquals(unalignedGetLong(longBytes, off), LONG_VALUE,
                    "unaligned long");
        }

        private static long offset(String field) throws Exception {
            return U.objectFieldOffset(Payload.class.getDeclaredField(field));
        }

        public static Object plainGetReference(Payload p, long off) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            nonNull.referenceField = REFERENCE_VALUE;
            return U.getReference(nonNull, off);
        }

        public static void plainPutReference(Payload p, long off, Object v) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            U.putReference(nonNull, off, v);
            Asserts.assertSame(nonNull.referenceField, v, "plain reference store");
        }

        public static boolean plainGetBoolean(Payload p, long off) {
            return U.getBoolean(p, off);
        }

        public static void plainPutBoolean(Payload p, long off, boolean v) {
            U.putBoolean(p, off, v);
        }

        public static byte plainGetByte(Payload p, long off) {
            return U.getByte(p, off);
        }

        public static void plainPutByte(Payload p, long off, byte v) {
            U.putByte(p, off, v);
        }

        public static short plainGetShort(Payload p, long off) {
            return U.getShort(p, off);
        }

        public static void plainPutShort(Payload p, long off, short v) {
            U.putShort(p, off, v);
        }

        public static char plainGetChar(Payload p, long off) {
            return U.getChar(p, off);
        }

        public static void plainPutChar(Payload p, long off, char v) {
            U.putChar(p, off, v);
        }

        public static int plainGetInt(Payload p, long off) {
            return U.getInt(p, off);
        }

        public static void plainPutInt(Payload p, long off, int v) {
            U.putInt(p, off, v);
        }

        public static long plainGetLong(Payload p, long off) {
            return U.getLong(p, off);
        }

        public static void plainPutLong(Payload p, long off, long v) {
            U.putLong(p, off, v);
        }

        public static float plainGetFloat(Payload p, long off) {
            return U.getFloat(p, off);
        }

        public static void plainPutFloat(Payload p, long off, float v) {
            U.putFloat(p, off, v);
        }

        public static double plainGetDouble(Payload p, long off) {
            return U.getDouble(p, off);
        }

        public static void plainPutDouble(Payload p, long off, double v) {
            U.putDouble(p, off, v);
        }

        public static Object volatileGetReference(Payload p, long off) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            nonNull.referenceField = REFERENCE_VALUE;
            return U.getReferenceVolatile(nonNull, off);
        }

        public static void volatilePutReference(Payload p, long off, Object v) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            U.putReferenceVolatile(nonNull, off, v);
            Asserts.assertSame(nonNull.referenceField, v, "volatile reference store");
        }

        public static boolean volatileGetBoolean(Payload p, long off) {
            return U.getBooleanVolatile(p, off);
        }

        public static void volatilePutBoolean(Payload p, long off, boolean v) {
            U.putBooleanVolatile(p, off, v);
        }

        public static byte volatileGetByte(Payload p, long off) {
            return U.getByteVolatile(p, off);
        }

        public static void volatilePutByte(Payload p, long off, byte v) {
            U.putByteVolatile(p, off, v);
        }

        public static short volatileGetShort(Payload p, long off) {
            return U.getShortVolatile(p, off);
        }

        public static void volatilePutShort(Payload p, long off, short v) {
            U.putShortVolatile(p, off, v);
        }

        public static char volatileGetChar(Payload p, long off) {
            return U.getCharVolatile(p, off);
        }

        public static void volatilePutChar(Payload p, long off, char v) {
            U.putCharVolatile(p, off, v);
        }

        public static int volatileGetInt(Payload p, long off) {
            return U.getIntVolatile(p, off);
        }

        public static void volatilePutInt(Payload p, long off, int v) {
            U.putIntVolatile(p, off, v);
        }

        public static long volatileGetLong(Payload p, long off) {
            return U.getLongVolatile(p, off);
        }

        public static void volatilePutLong(Payload p, long off, long v) {
            U.putLongVolatile(p, off, v);
        }

        public static float volatileGetFloat(Payload p, long off) {
            return U.getFloatVolatile(p, off);
        }

        public static void volatilePutFloat(Payload p, long off, float v) {
            U.putFloatVolatile(p, off, v);
        }

        public static double volatileGetDouble(Payload p, long off) {
            return U.getDoubleVolatile(p, off);
        }

        public static void volatilePutDouble(Payload p, long off, double v) {
            U.putDoubleVolatile(p, off, v);
        }

        public static Object acquireGetReference(Payload p, long off) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            nonNull.referenceField = REFERENCE_VALUE;
            return U.getReferenceAcquire(nonNull, off);
        }

        public static boolean acquireGetBoolean(Payload p, long off) {
            return U.getBooleanAcquire(p, off);
        }

        public static byte acquireGetByte(Payload p, long off) {
            return U.getByteAcquire(p, off);
        }

        public static short acquireGetShort(Payload p, long off) {
            return U.getShortAcquire(p, off);
        }

        public static char acquireGetChar(Payload p, long off) {
            return U.getCharAcquire(p, off);
        }

        public static int acquireGetInt(Payload p, long off) {
            return U.getIntAcquire(p, off);
        }

        public static long acquireGetLong(Payload p, long off) {
            return U.getLongAcquire(p, off);
        }

        public static float acquireGetFloat(Payload p, long off) {
            return U.getFloatAcquire(p, off);
        }

        public static double acquireGetDouble(Payload p, long off) {
            return U.getDoubleAcquire(p, off);
        }

        public static void releasePutReference(Payload p, long off, Object v) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            U.putReferenceRelease(nonNull, off, v);
            Asserts.assertSame(nonNull.referenceField, v, "release reference store");
        }

        public static void releasePutBoolean(Payload p, long off, boolean v) {
            U.putBooleanRelease(p, off, v);
        }

        public static void releasePutByte(Payload p, long off, byte v) {
            U.putByteRelease(p, off, v);
        }

        public static void releasePutShort(Payload p, long off, short v) {
            U.putShortRelease(p, off, v);
        }

        public static void releasePutChar(Payload p, long off, char v) {
            U.putCharRelease(p, off, v);
        }

        public static void releasePutInt(Payload p, long off, int v) {
            U.putIntRelease(p, off, v);
        }

        public static void releasePutLong(Payload p, long off, long v) {
            U.putLongRelease(p, off, v);
        }

        public static void releasePutFloat(Payload p, long off, float v) {
            U.putFloatRelease(p, off, v);
        }

        public static void releasePutDouble(Payload p, long off, double v) {
            U.putDoubleRelease(p, off, v);
        }

        public static Object opaqueGetReference(Payload p, long off) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            nonNull.referenceField = REFERENCE_VALUE;
            return U.getReferenceOpaque(nonNull, off);
        }

        public static void opaquePutReference(Payload p, long off, Object v) throws Exception {
            Payload nonNull = (Payload) U.allocateInstance(Payload.class);
            U.putReferenceOpaque(nonNull, off, v);
            Asserts.assertSame(nonNull.referenceField, v, "opaque reference store");
        }

        public static boolean opaqueGetBoolean(Payload p, long off) {
            return U.getBooleanOpaque(p, off);
        }

        public static void opaquePutBoolean(Payload p, long off, boolean v) {
            U.putBooleanOpaque(p, off, v);
        }

        public static byte opaqueGetByte(Payload p, long off) {
            return U.getByteOpaque(p, off);
        }

        public static void opaquePutByte(Payload p, long off, byte v) {
            U.putByteOpaque(p, off, v);
        }

        public static short opaqueGetShort(Payload p, long off) {
            return U.getShortOpaque(p, off);
        }

        public static void opaquePutShort(Payload p, long off, short v) {
            U.putShortOpaque(p, off, v);
        }

        public static char opaqueGetChar(Payload p, long off) {
            return U.getCharOpaque(p, off);
        }

        public static void opaquePutChar(Payload p, long off, char v) {
            U.putCharOpaque(p, off, v);
        }

        public static int opaqueGetInt(Payload p, long off) {
            return U.getIntOpaque(p, off);
        }

        public static void opaquePutInt(Payload p, long off, int v) {
            U.putIntOpaque(p, off, v);
        }

        public static long opaqueGetLong(Payload p, long off) {
            return U.getLongOpaque(p, off);
        }

        public static void opaquePutLong(Payload p, long off, long v) {
            U.putLongOpaque(p, off, v);
        }

        public static float opaqueGetFloat(Payload p, long off) {
            return U.getFloatOpaque(p, off);
        }

        public static void opaquePutFloat(Payload p, long off, float v) {
            U.putFloatOpaque(p, off, v);
        }

        public static double opaqueGetDouble(Payload p, long off) {
            return U.getDoubleOpaque(p, off);
        }

        public static void opaquePutDouble(Payload p, long off, double v) {
            U.putDoubleOpaque(p, off, v);
        }

        public static short unalignedGetShort(byte[] bytes, long off) {
            return U.getShortUnaligned(bytes, off);
        }

        public static void unalignedPutShort(byte[] bytes, long off, short v) {
            U.putShortUnaligned(bytes, off, v);
        }

        public static char unalignedGetChar(byte[] bytes, long off) {
            return U.getCharUnaligned(bytes, off);
        }

        public static void unalignedPutChar(byte[] bytes, long off, char v) {
            U.putCharUnaligned(bytes, off, v);
        }

        public static int unalignedGetInt(byte[] bytes, long off) {
            return U.getIntUnaligned(bytes, off);
        }

        public static void unalignedPutInt(byte[] bytes, long off, int v) {
            U.putIntUnaligned(bytes, off, v);
        }

        public static long unalignedGetLong(byte[] bytes, long off) {
            return U.getLongUnaligned(bytes, off);
        }

        public static void unalignedPutLong(byte[] bytes, long off, long v) {
            U.putLongUnaligned(bytes, off, v);
        }
    }
}
