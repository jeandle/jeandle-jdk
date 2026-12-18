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
 * @summary Encoder profiles specialize short prefixes without losing constant-offset bulk and local paths
 * @library /test/lib /
 * @modules java.base/jdk.internal.misc
 * @build jdk.test.whitebox.WhiteBox
 * @build compiler.jeandle.intrinsic.CharacterIntrinsicTestSupport
 * @build compiler.jeandle.pea.PEATestUtils
 * @compile --patch-module java.base=${test.src} java/lang/JeandleCharacterIntrinsicCaller.java
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=360 -XX:-UseJeandleCompiler compiler.jeandle.intrinsic.TestCharacterEncodingProfile
 * @run main/othervm/timeout=360 -XX:-UseJeandleCompiler -Dtest.disableEncodingIntrinsics=true compiler.jeandle.intrinsic.TestCharacterEncodingProfile
 */
package compiler.jeandle.intrinsic;

import compiler.jeandle.pea.PEATestUtils;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestCharacterEncodingProfile {
    private static final String CLASS = TestCharacterEncodingProfile.class.getName();
    private static final String BRIDGE = "java.lang.JeandleCharacterIntrinsicCaller";
    private static final boolean LITTLE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static final int SINGLE_BYTE_DP = 2 + (LITTLE ? 1 : 0);
    private static class Handles {
        private static final MethodHandle BYTES = bridge("encodeISOBytes", byte[].class);
        private static final MethodHandle CHARS = bridge("encodeISO", char[].class);
        private static final MethodHandle ASCII = bridge("encodeASCII", char[].class);
    }

    public static int encodeBytes(byte[] src, byte[] dst) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, 0, dst, 0, 16);
    }

    public static int encodeChars(char[] src, byte[] dst) throws Throwable {
        return (int) Handles.CHARS.invokeExact(src, 0, dst, 0, 16);
    }

    public static int encodeASCII(char[] src, byte[] dst) throws Throwable {
        return (int) Handles.ASCII.invokeExact(src, 0, dst, 0, 16);
    }

    public static int encodeSingleBytes(byte[] src, byte[] dst) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, 1, dst, SINGLE_BYTE_DP, 1);
    }

    public static int encodeSingleChars(char[] src, byte[] dst) throws Throwable {
        return (int) Handles.CHARS.invokeExact(src, 1, dst, 1, 1);
    }

    public static int encodeSingleASCII(char[] src, byte[] dst) throws Throwable {
        return (int) Handles.ASCII.invokeExact(src, 1, dst, 1, 1);
    }

    public static int encodeDynamicBytes(byte[] src, int sp, byte[] dst, int dp) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, sp, dst, dp, 64);
    }

    public static int encodeDynamicBytes9(byte[] src, int sp, byte[] dst, int dp) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, sp, dst, dp, 9);
    }

    public static int encodeDynamicBytes16(byte[] src, int sp, byte[] dst, int dp) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, sp, dst, dp, 16);
    }

    public static int encodeDynamicChars(char[] src, int sp, byte[] dst, int dp) throws Throwable {
        return (int) Handles.CHARS.invokeExact(src, sp, dst, dp, 64);
    }

    public static int encodeDynamicASCII(char[] src, int sp, byte[] dst, int dp) throws Throwable {
        return (int) Handles.ASCII.invokeExact(src, sp, dst, dp, 64);
    }

    public static int encodeSourceOffsetBytes(byte[] src, int sp, byte[] dst) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, sp, dst, 1, 64);
    }

    public static int encodeDestinationOffsetBytes(byte[] src, byte[] dst, int dp) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, 1, dst, dp, 64);
    }

    public static int encodeCleanBytes(byte[] src, byte[] dst) throws Throwable {
        return (int) Handles.BYTES.invokeExact(src, 0, dst, 0, 1024);
    }

    public static int encodeLocalUTF64(int seed, boolean fail) throws Throwable {
        byte[] src = new byte[128];
        byte[] dst = new byte[64];
        int value = 'a' + (seed & 7);
        for (int i = 0; i < 64; i++) {
            src[2 * i] = (byte) (value >>> (LITTLE ? 0 : 8));
            src[2 * i + 1] = (byte) (value >>> (LITTLE ? 8 : 0));
            dst[i] = 7;
        }
        if (fail) {
            src[64] = (byte) (0x100 >>> (LITTLE ? 0 : 8));
            src[65] = (byte) (0x100 >>> (LITTLE ? 8 : 0));
        }
        int prefix = (int) Handles.BYTES.invokeExact(src, 0, dst, 0, 64);
        int result = prefix;
        for (byte cell : dst) result = 31 * result + cell;
        return result;
    }

    private static boolean prefixMode(String mode) {
        return mode.equals("short-prefix") || mode.equals("sparse")
                || mode.equals("prefix-eight") || mode.equals("short-prefix-no-profile");
    }

    public static void main(String[] args) throws Throwable {
        if (args.length != 0) {
            exercise(args[0], Path.of(args[1]));
            return;
        }
        for (String mode : List.of("dense", "shared", "no-profile", "cold",
                "sparse", "short-prefix-no-profile", "short-prefix", "prefix-eight", "singleton")) {
            Path dumps = Files.createTempDirectory("encoding-profile-" + mode);
            Path log = dumps.resolve("compilation.xml");
            var flags = new ArrayList<>(List.of(
                    "--patch-module=java.base=" + System.getProperty("test.class.path"),
                    "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:CompileThreshold=100000",
                    "-XX:+UseJeandleCompiler", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                    "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dumps,
                    "-Xlog:jeandle=debug", "-XX:CompileCommand=compileonly," + CLASS + "::encode*",
                    "-XX:CompileCommand=inline," + BRIDGE + "::*"));
            if (mode.endsWith("no-profile")) flags.add("-XX:-JeandleUseProfile");
            PEATestUtils.MethodId local = PEATestUtils.MethodId.rootOf(
                    TestCharacterEncodingProfile.class.getMethod("encodeLocalUTF64", int.class, boolean.class));
            if (prefixMode(mode)) {
                flags.add("-XX:JeandleLLVMOptions=-jeandle-trace-pea -jeandle-dump-pea-stats"
                        + " -jeandle-dump-pea-ir-function=" + local.llvmFunctionName());
            }
            CharacterIntrinsicTestSupport.configureChild(flags);
            flags.addAll(List.of(CLASS, mode, dumps.toString()));
            OutputAnalyzer output = ProcessTools.executeCommand(
                    ProcessTools.createLimitedTestJavaProcessBuilder(flags));
            Files.writeString(dumps.resolve("stdout.log"), output.getOutput());
            output.shouldHaveExitValue(0).shouldContain("ENCODING PROFILE PASSED " + mode);
            boolean encodingEnabled = CharacterIntrinsicTestSupport.encodingEnabled(output);
            String xml = Files.readString(log);
            List<String> names = mode.equals("singleton")
                    ? List.of("encodeSingleBytes", "encodeSingleChars", "encodeSingleASCII")
                    : prefixMode(mode)
                    ? List.of("encodeDynamicBytes", "encodeDynamicChars", "encodeDynamicASCII",
                              "encodeSourceOffsetBytes", "encodeDestinationOffsetBytes",
                              "encodeDynamicBytes9", "encodeDynamicBytes16",
                              "encodeCleanBytes", "encodeLocalUTF64")
                    : List.of("encodeBytes", "encodeChars", "encodeASCII");
            for (String name : names) {
                if (!xml.lines().anyMatch(line -> line.startsWith("<nmethod ")
                        && line.contains("compiler='jeandle'")
                        && line.contains("method='" + CLASS + " " + name + " "))) {
                    throw new AssertionError("Missing Jeandle compilation: " + name + "; " + dumps);
                }
            }
            if (mode.equals("singleton")) {
                for (String name : names) {
                    assertStub(dumps, name, false);
                    if (encodingEnabled) assertSingletonShape(dumps, name);
                }
                if (encodingEnabled) {
                    for (String target : List.of("java/lang/StringCoding.implEncodeISOArray",
                            "sun/nio/cs/ISO_8859_1$Encoder.implEncodeISOArray",
                            "java/lang/StringCoding.implEncodeAsciiArray")) {
                        output.shouldMatch("encoding_singleton_profile: " + Pattern.quote(target)
                                + " [^\\n]*; use singleton");
                    }
                }
            }
            if (prefixMode(mode)) {
                if (encodingEnabled) {
                    // Early and late PEA each emit a complete report. Check the
                    // allocation lifetime across all invocations of the pass.
                    var reports = PEATestUtils.PEAReport.parseInvocations(output.getStderr(), local);
                    if (reports.getFirst().round0Before().allocationBCIs().size() != 2
                            || !reports.getLast().finalAfter().allocationBCIs().isEmpty()) {
                        throw new AssertionError("Constant-offset local arrays lost scalar replacement after "
                                + mode + "; " + dumps);
                    }
                }
                assertStub(dumps, "encodeCleanBytes", encodingEnabled);
                assertStub(dumps, "encodeLocalUTF64", false);
                boolean dynamicStub = encodingEnabled;
                for (String name : List.of("encodeDynamicBytes", "encodeDynamicChars", "encodeDynamicASCII",
                        "encodeSourceOffsetBytes", "encodeDestinationOffsetBytes")) {
                    assertStub(dumps, name, dynamicStub);
                    if (encodingEnabled && mode.equals("short-prefix")) {
                        assertEncodingShape(dumps, name, 8, 56);
                    }
                    if (encodingEnabled && mode.equals("prefix-eight")) {
                        assertEncodingShape(dumps, name, 0, 64);
                    }
                }
                for (int count : new int[] {9, 16}) {
                    String name = "encodeDynamicBytes" + count;
                    assertStub(dumps, name, encodingEnabled);
                    if (encodingEnabled) assertEncodingShape(dumps, name, 0, count);
                }
            }
            var traps = Pattern.compile("<uncommon_trap [^>]*reason='(?:unstable_if|predicate)'[^>]*>.*?</uncommon_trap>",
                    Pattern.DOTALL).matcher(xml);
            var frames = Pattern.compile("<jvms [^>]*method='([^']*)'");
            var trapsPerRoot = new HashMap<String, Integer>();
            int encoderTraps = 0;
            while (traps.find()) {
                if (traps.group().contains("method='java.lang.StringCoding implEncode")
                        || traps.group().contains("method='sun.nio.cs.ISO_8859_1$Encoder implEncode")) {
                    var stack = frames.matcher(traps.group());
                    String root = null;
                    while (stack.find()) root = stack.group(1);
                    String rootName = null;
                    for (String name : names) {
                        if (root != null && root.startsWith(CLASS + " " + name + " ")) {
                            rootName = name;
                            break;
                        }
                    }
                    if (rootName == null) {
                        throw new AssertionError("Unexpected encoder trap root: " + root + "; " + dumps);
                    }
                    // Each compiled wrapper can recover through its branch or a
                    // loop predicate when the formerly unseen encoder path runs.
                    if (trapsPerRoot.merge(rootName, 1, Integer::sum) > 1) {
                        throw new AssertionError("Repeated encoder profile trap for " + rootName
                                + ": " + traps.group() + "; " + dumps);
                    }
                    encoderTraps++;
                }
            }
            if (encoderTraps > names.size() || encodingEnabled && mode.equals("dense") && encoderTraps != 3) {
                throw new AssertionError("Unexpected encoder profile traps: " + encoderTraps + "; " + dumps);
            }
            System.out.println(mode + " evidence: " + dumps);
        }
    }

    private static void exercise(String mode, Path dumps) throws Throwable {
        boolean encodingEnabled = CharacterIntrinsicTestSupport.reportEncodingSupport();
        if (mode.equals("singleton")) {
            exerciseSingleton(encodingEnabled);
            System.out.println("ENCODING PROFILE PASSED " + mode);
            return;
        }
        if (prefixMode(mode)) {
            exercisePrefixes(mode);
            System.out.println("ENCODING PROFILE PASSED " + mode);
            return;
        }
        byte[] dst = new byte[16];
        if (mode.equals("shared")) {
            char[] chars = new char[16];
            byte[] bytes = new byte[32];
            Arrays.fill(chars, 'A');
            for (int i = 0; i < 16; i++) bytes[2 * i + (LITTLE ? 0 : 1)] = 65;
            for (int i = 0; i < 80000; i++) {
                int ignored = (int) Handles.BYTES.invokeExact(bytes, 0, dst, 0, 16);
                ignored += (int) Handles.CHARS.invokeExact(chars, 0, dst, 0, 16);
                ignored += (int) Handles.ASCII.invokeExact(chars, 0, dst, 0, 16);
                if (ignored != 48) throw new AssertionError("shared clean caller");
            }
        }
        // Resolve the MethodHandle adapters even for the immature-profile case.
        for (int i = 0; i < (mode.equals("cold") ? 1 : 80000); i++) check(0);
        for (String name : List.of("encodeBytes", "encodeChars", "encodeASCII")) {
            Method method = TestCharacterEncodingProfile.class.getMethod(name,
                    name.equals("encodeBytes") ? byte[].class : char[].class, byte[].class);
            WhiteBox wb = WhiteBox.getWhiteBox();
            if (!wb.enqueueMethodForCompilation(method, 4) || !wb.isMethodCompiled(method)) {
                throw new AssertionError("Could not compile " + name);
            }
            check(0);
            var irFiles = new ArrayList<Path>();
            try (var files = Files.list(dumps)) {
                irFiles.addAll(files.filter(p -> p.getFileName().toString().startsWith(
                        CLASS.replace('.', '_') + "_" + name + "_"))
                        .filter(p -> p.toString().endsWith("_optimized.ll")).toList());
            }
            if (irFiles.isEmpty()) throw new AssertionError("No IR for " + name);
            for (Path file : irFiles) {
                String ir = Files.readString(file);
                int begin = ir.indexOf("define hotspotcc");
                String body = ir.substring(begin, ir.indexOf("\n}", begin));
                boolean stub = body.contains("@encode_iso_array_stub(")
                        || body.contains("@encode_ascii_array_stub(");
                if (stub != (encodingEnabled && !mode.equals("dense"))) {
                    throw new AssertionError("Wrong encoding specialization for " + mode + ": " + file);
                }
            }
        }
        // Exercise each compiled failure path, then force the formerly unobserved
        // successful branch and a mixed prefix. Verify every destination byte.
        for (int phase : new int[] {0, 16, 7}) {
            for (int i = 0; i < 2000; i++) check(phase);
            // A successful branch may invalidate the original strict-zero
            // speculation. Exercise the next phase in compiled code again.
            for (String name : List.of("encodeBytes", "encodeChars", "encodeASCII")) {
                Method method = TestCharacterEncodingProfile.class.getMethod(name,
                        name.equals("encodeBytes") ? byte[].class : char[].class, byte[].class);
                WhiteBox wb = WhiteBox.getWhiteBox();
                if (!wb.isMethodCompiled(method)) {
                    if (!wb.enqueueMethodForCompilation(method, 4) || !wb.isMethodCompiled(method)) {
                        throw new AssertionError("Could not recompile after prefix " + phase + ": " + name);
                    }
                }
            }
            check(phase);
            System.out.println("ENCODING PROFILE PHASE prefix=" + phase);
        }
        System.out.println("ENCODING PROFILE PASSED " + mode);
    }

    private static void exerciseSingleton(boolean encodingEnabled) throws Throwable {
        char[] chars = {'Q', 'A', 'R'};
        byte[] bytes = new byte[6];
        bytes[2 + (LITTLE ? 0 : 1)] = 65;
        byte[] dst = new byte[5];
        for (int i = 0; i < 80000; i++) {
            int a = (int) Handles.BYTES.invokeExact(bytes, 1, dst, 1, 1);
            int b = (int) Handles.CHARS.invokeExact(chars, 1, dst, 1, 1);
            int c = (int) Handles.ASCII.invokeExact(chars, 1, dst, 1, 1);
            if (a != 1 || b != 1 || c != 1) throw new AssertionError("Singleton profile seeding");
        }
        Method[] methods = {
            TestCharacterEncodingProfile.class.getMethod("encodeSingleBytes", byte[].class, byte[].class),
            TestCharacterEncodingProfile.class.getMethod("encodeSingleChars", char[].class, byte[].class),
            TestCharacterEncodingProfile.class.getMethod("encodeSingleASCII", char[].class, byte[].class)
        };
        // Record nullable destinations before requiring compiled rejection paths.
        chars[1] = 0x100;
        bytes[2] = (byte) (0x100 >>> (LITTLE ? 0 : 8));
        bytes[3] = (byte) (0x100 >>> (LITTLE ? 8 : 0));
        for (int kind = 0; kind < 3; kind++) {
            if (invokeSingleton(kind, bytes, chars, null) != 0) {
                throw new AssertionError("Singleton nullable profile seeding");
            }
        }
        chars[1] = 'A';
        bytes[2] = (byte) ('A' >>> (LITTLE ? 0 : 8));
        bytes[3] = (byte) ('A' >>> (LITTLE ? 8 : 0));
        for (Method method : methods) {
            compile(method.getName(), method.getParameterTypes());
        }
        for (int value : new int[] {0, 65, 127, 255, 256}) {
            chars[1] = (char) value;
            bytes[2] = (byte) (value >>> (LITTLE ? 0 : 8));
            bytes[3] = (byte) (value >>> (LITTLE ? 8 : 0));
            for (int kind = 0; kind < 3; kind++) {
                Arrays.fill(dst, (byte) 7);
                if (encodingEnabled) assertSingletonCompiled(methods[kind]);
                int prefix = invokeSingleton(kind, bytes, chars, dst);
                if (encodingEnabled) assertSingletonCompiled(methods[kind]);
                int expectedPrefix = value <= (kind == 2 ? 127 : 255) ? 1 : 0;
                if (prefix != expectedPrefix) throw new AssertionError("Singleton prefix " + prefix);
                for (int i = 0; i < dst.length; i++) {
                    int dp = kind == 0 ? SINGLE_BYTE_DP : 1;
                    byte expected = i == dp && expectedPrefix == 1 ? (byte) value : 7;
                    if (dst[i] != expected) throw new AssertionError("Singleton destination byte " + i);
                }
            }
        }
        for (int kind = 0; kind < 3; kind++) {
            int invalid = kind == 2 ? 128 : 256;
            chars[1] = (char) invalid;
            bytes[2] = (byte) (invalid >>> (LITTLE ? 0 : 8));
            bytes[3] = (byte) (invalid >>> (LITTLE ? 8 : 0));
            for (byte[] rejectedDst : new byte[][] {null, {7}}) {
                if (encodingEnabled) assertSingletonCompiled(methods[kind]);
                int prefix = invokeSingleton(kind, bytes, chars, rejectedDst);
                if (encodingEnabled) assertSingletonCompiled(methods[kind]);
                if (prefix != 0) throw new AssertionError("Singleton rejected prefix " + prefix);
                if (rejectedDst != null && rejectedDst[0] != 7) {
                    throw new AssertionError("Singleton rejection modified destination");
                }
            }
        }
        bytes[2] = (byte) (0xa5 >>> (LITTLE ? 0 : 8));
        bytes[3] = (byte) (0xa5 >>> (LITTLE ? 8 : 0));
        byte[] expectedAlias = bytes.clone();
        expectedAlias[SINGLE_BYTE_DP] = (byte) 0xa5;
        if (encodingEnabled) assertSingletonCompiled(methods[0]);
        int aliasPrefix = encodeSingleBytes(bytes, bytes);
        if (encodingEnabled) assertSingletonCompiled(methods[0]);
        if (aliasPrefix != 1 || !Arrays.equals(bytes, expectedAlias)) {
            throw new AssertionError("Singleton same-array source/destination");
        }

        chars[1] = 'A';
        bytes[2] = (byte) ('A' >>> (LITTLE ? 0 : 8));
        bytes[3] = (byte) ('A' >>> (LITTLE ? 8 : 0));
        WhiteBox wb = WhiteBox.getWhiteBox();
        for (int kind = 0; kind < 3; kind++) {
            for (byte[] exceptionalDst : new byte[][] {null, {7}}) {
                Method method = methods[kind];
                compile(method.getName(), method.getParameterTypes());
                assertSingletonCompiled(method);
                Class<? extends Throwable> expected = exceptionalDst == null
                        ? NullPointerException.class : ArrayIndexOutOfBoundsException.class;
                System.out.println("SINGLETON EXCEPTION " + method.getName() + " " + expected.getSimpleName()
                        + " before level=" + wb.getMethodCompilationLevel(method)
                        + " encodingEnabled=" + encodingEnabled);
                Throwable failure = null;
                try {
                    invokeSingleton(kind, bytes, chars, exceptionalDst);
                } catch (Throwable t) {
                    failure = t;
                }
                System.out.println("SINGLETON EXCEPTION " + method.getName() + " " + expected.getSimpleName()
                        + " after level=" + wb.getMethodCompilationLevel(method)
                        + " compiled=" + wb.isMethodCompiled(method));
                if (!expected.isInstance(failure)) {
                    throw new AssertionError("Singleton expected " + expected.getSimpleName(), failure);
                }
                if (exceptionalDst != null && exceptionalDst[0] != 7) {
                    throw new AssertionError("Singleton exception modified destination");
                }
            }
        }
    }

    private static int invokeSingleton(int kind, byte[] bytes, char[] chars, byte[] dst) throws Throwable {
        return switch (kind) {
            case 0 -> encodeSingleBytes(bytes, dst);
            case 1 -> encodeSingleChars(chars, dst);
            default -> encodeSingleASCII(chars, dst);
        };
    }

    private static void assertSingletonCompiled(Method method) {
        WhiteBox wb = WhiteBox.getWhiteBox();
        if (!wb.isMethodCompiled(method) || wb.getMethodCompilationLevel(method) != 4) {
            throw new AssertionError("Singleton lost level-4 compilation: " + method.getName());
        }
    }

    private static void exercisePrefixes(String mode) throws Throwable {
        int trainedPrefix = mode.equals("sparse") ? 16 : mode.equals("prefix-eight") ? 8 : 7;
        char[] chars = new char[66];
        byte[] bytes = new byte[132];
        byte[] dst = new byte[66];
        setPrefix(chars, bytes, trainedPrefix);
        for (int i = 0; i < 80000; i++) {
            int a = (int) Handles.BYTES.invokeExact(bytes, 1, dst, 1, 64);
            int b = (int) Handles.CHARS.invokeExact(chars, 1, dst, 1, 64);
            int c = (int) Handles.ASCII.invokeExact(chars, 1, dst, 1, 64);
            if (a != trainedPrefix || b != trainedPrefix || c != trainedPrefix) {
                throw new AssertionError("Profile seeding prefix " + trainedPrefix);
            }
        }
        for (String name : List.of("encodeDynamicBytes", "encodeDynamicBytes9", "encodeDynamicBytes16",
                "encodeDynamicChars", "encodeDynamicASCII")) {
            compile(name, name.startsWith("encodeDynamicBytes") ? byte[].class : char[].class,
                    int.class, byte[].class, int.class);
        }
        compile("encodeSourceOffsetBytes", byte[].class, int.class, byte[].class);
        compile("encodeDestinationOffsetBytes", byte[].class, byte[].class, int.class);
        compile("encodeCleanBytes", byte[].class, byte[].class);
        compile("encodeLocalUTF64", int.class, boolean.class);

        byte[] clean = new byte[2048];
        for (int i = 0; i < 1024; i++) clean[2 * i + (LITTLE ? 0 : 1)] = 65;
        byte[] cleanDst = new byte[1024];
        if (encodeCleanBytes(clean, cleanDst) != 1024) throw new AssertionError("Clean bulk prefix");
        for (byte cell : cleanDst) if (cell != 65) throw new AssertionError("Clean bulk byte");
        for (int seed = 0; seed < 8; seed++) {
            for (boolean fail : new boolean[] {false, true}) {
                int prefix = fail ? 32 : 64;
                int expected = prefix;
                for (int i = 0; i < 64; i++) {
                    expected = 31 * expected + (i < prefix ? 'a' + seed : 7);
                }
                if (encodeLocalUTF64(seed, fail) != expected) {
                    throw new AssertionError("Local UTF16 prefix/suffix after " + mode);
                }
            }
        }
        for (int prefix : new int[] {trainedPrefix, 0, 8, 9, 63, 64}) {
            setPrefix(chars, bytes, prefix);
            for (int kind = 0; kind < 5; kind++) {
                Arrays.fill(dst, (byte) 7);
                int actual = switch (kind) {
                    case 0 -> encodeDynamicBytes(bytes, 1, dst, 1);
                    case 1 -> encodeDynamicChars(chars, 1, dst, 1);
                    case 2 -> encodeDynamicASCII(chars, 1, dst, 1);
                    case 3 -> encodeSourceOffsetBytes(bytes, 1, dst);
                    default -> encodeDestinationOffsetBytes(bytes, dst, 1);
                };
                if (actual != prefix) throw new AssertionError("Dynamic prefix " + actual + " != " + prefix);
                for (int i = 0; i < dst.length; i++) {
                    if (dst[i] != (i >= 1 && i < 1 + prefix ? 65 : 7)) {
                        throw new AssertionError("Dynamic destination byte " + i + " after " + mode);
                    }
                }
            }
        }
        for (int count : new int[] {9, 16}) {
            for (int prefix : new int[] {7, count - 1, count}) {
                setPrefix(chars, bytes, prefix);
                Arrays.fill(dst, (byte) 7);
                int actual = count == 9 ? encodeDynamicBytes9(bytes, 1, dst, 1)
                                        : encodeDynamicBytes16(bytes, 1, dst, 1);
                if (actual != prefix) {
                    throw new AssertionError("Count " + count + " prefix " + actual + " != " + prefix);
                }
                for (int i = 0; i < dst.length; i++) {
                    if (dst[i] != (i >= 1 && i < 1 + prefix ? 65 : 7)) {
                        throw new AssertionError("Count " + count + " destination byte " + i + " after " + mode);
                    }
                }
            }
        }
    }

    private static void setPrefix(char[] chars, byte[] bytes, int prefix) {
        Arrays.fill(chars, 'A');
        if (prefix < 64) chars[1 + prefix] = 0x400;
        for (int i = 0; i < chars.length; i++) {
            bytes[2 * i] = (byte) (chars[i] >>> (LITTLE ? 0 : 8));
            bytes[2 * i + 1] = (byte) (chars[i] >>> (LITTLE ? 8 : 0));
        }
    }

    private static void compile(String name, Class<?>... parameters) throws Exception {
        Method method = TestCharacterEncodingProfile.class.getMethod(name, parameters);
        WhiteBox wb = WhiteBox.getWhiteBox();
        if (!wb.enqueueMethodForCompilation(method, 4) || !wb.isMethodCompiled(method)) {
            throw new AssertionError("Could not compile " + name);
        }
    }

    private static void assertEncodingShape(Path dumps, String name, int expectedStores,
                                            int nativeCount) throws Exception {
        try (var files = Files.list(dumps)) {
            Path file = files.filter(p -> p.getFileName().toString().contains("_" + name + "_")
                    && p.getFileName().toString().endsWith("_optimized.ll")).findFirst().orElseThrow();
            String ir = Files.readString(file);
            int begin = ir.indexOf("define hotspotcc");
            String body = ir.substring(begin, ir.indexOf("\n}", begin));
            long stores = body.lines().filter(line -> line.contains("store atomic i8 ")).count();
            var nativeCall = Pattern.compile("@encode_(?:iso|ascii)_array_stub\\([^\\n]*i32 "
                    + nativeCount + "\\)").matcher(body);
            if (stores != expectedStores || !nativeCall.find()) {
                throw new AssertionError("Wrong encoding shape for " + name + ": expected "
                        + expectedStores + " stores and native count " + nativeCount + "; " + file);
            }
        }
    }

    private static void assertSingletonShape(Path dumps, String name) throws Exception {
        try (var files = Files.list(dumps)) {
            List<Path> irFiles = files.filter(p -> p.getFileName().toString().startsWith(
                    CLASS.replace('.', '_') + "_" + name + "_")
                    && p.getFileName().toString().endsWith("_optimized.ll")).toList();
            if (irFiles.isEmpty()) throw new AssertionError("No singleton IR for " + name);
            for (Path file : irFiles) {
                String ir = Files.readString(file);
                int begin = ir.indexOf("define hotspotcc");
                String body = ir.substring(begin, ir.indexOf("\n}", begin));
                long reads = body.lines().filter(line -> line.contains("load atomic i16,")).count();
                long stores = body.lines().filter(line -> line.contains("store atomic i8 ")).count();
                if (reads != 1 || stores != 1 || body.contains("load atomic i8,")) {
                    throw new AssertionError("Singleton must reuse exactly one character read and one byte store: "
                            + name + "; reads=" + reads + ", stores=" + stores + "; " + file);
                }
            }
        }
    }

    private static void assertStub(Path dumps, String name, boolean expected) throws Exception {
        List<Path> irFiles;
        try (var files = Files.list(dumps)) {
            irFiles = files.filter(p -> p.getFileName().toString().startsWith(
                    CLASS.replace('.', '_') + "_" + name + "_"))
                    .filter(p -> p.toString().endsWith("_optimized.ll")).toList();
        }
        if (irFiles.isEmpty()) throw new AssertionError("No IR for " + name);
        for (Path file : irFiles) {
            String ir = Files.readString(file);
            int begin = ir.indexOf("define hotspotcc");
            String body = ir.substring(begin, ir.indexOf("\n}", begin));
            boolean actual = body.contains("@encode_iso_array_stub(")
                    || body.contains("@encode_ascii_array_stub(");
            if (actual != expected) {
                throw new AssertionError("Wrong encoding specialization for " + name
                        + ": expected native=" + expected + "; " + file);
            }
        }
    }

    private static void check(int prefix) throws Throwable {
        char[] chars = new char[16];
        byte[] bytes = new byte[32];
        for (int i = 0; i < 16; i++) {
            int value = i < prefix ? 65 : 0x400;
            chars[i] = (char) value;
            bytes[2 * i] = (byte) (value >>> (LITTLE ? 0 : 8));
            bytes[2 * i + 1] = (byte) (value >>> (LITTLE ? 8 : 0));
        }
        for (int kind = 0; kind < 3; kind++) {
            byte[] dst = new byte[16];
            Arrays.fill(dst, (byte) 7);
            int actual = switch (kind) {
                case 0 -> encodeBytes(bytes, dst);
                case 1 -> encodeChars(chars, dst);
                default -> encodeASCII(chars, dst);
            };
            if (actual != prefix) throw new AssertionError("prefix=" + actual + ", expected=" + prefix);
            for (int i = 0; i < 16; i++) {
                if (dst[i] != (i < prefix ? 65 : 7)) throw new AssertionError("suffix at " + i);
            }
        }
    }

    private static MethodHandle bridge(String name, Class<?> source) {
        try {
            return MethodHandles.publicLookup().findStatic(Class.forName(BRIDGE), name,
                    MethodType.methodType(int.class, source, int.class, byte[].class, int.class, int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
