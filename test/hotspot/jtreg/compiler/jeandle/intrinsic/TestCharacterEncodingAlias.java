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
 * @summary Disjoint UTF16 encoding ranges in one byte array stay intrinsified
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.intrinsic.CharacterIntrinsicTestSupport
 * @compile --patch-module java.base=${test.src} java/lang/JeandleEncodingAliasCaller.java
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=360 -XX:-UseJeandleCompiler compiler.jeandle.intrinsic.TestCharacterEncodingAlias
 */
package compiler.jeandle.intrinsic;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestCharacterEncodingAlias {
    private static final String CALLER = "java.lang.JeandleEncodingAliasCaller";
    private static final String INTRINSIC_TRAP = "intrinsic_or_type_checked_inlining";
    private static final boolean LITTLE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    public static void main(String[] args) throws Throwable {
        if (args.length != 0) {
            exercise(args[0]);
            return;
        }
        for (String mode : List.of("jeandle", "c2-intrinsic", "c2", "interpreter")) {
            Path dumps = Files.createTempDirectory("encoding-alias-" + mode);
            Path log = dumps.resolve("compilation.xml");
            var options = new ArrayList<>(List.of(
                    "--patch-module=java.base=" + System.getProperty("test.class.path"),
                    "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                    "-XX:ControlIntrinsic=-_getCharStringU"));
            if (mode.equals("interpreter")) {
                options.add("-Xint");
            } else {
                options.addAll(List.of("-Xbatch", "-XX:-TieredCompilation",
                        "-XX:CompileThreshold=1000000", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                        "-XX:CompileCommand=compileonly," + CALLER + "::encode*"));
                options.add(mode.equals("jeandle") ? "-XX:+UseJeandleCompiler" : "-XX:-UseJeandleCompiler");
                if (mode.equals("jeandle")) {
                    options.addAll(List.of("-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dumps));
                } else if (mode.equals("c2")) {
                    // C2's intrinsic assumes trusted ranges and non-aliasing.
                    // Compile the bytecodes for the arbitrary-input reference.
                    options.add("-XX:DisableIntrinsic=_encodeByteISOArray");
                }
            }
            CharacterIntrinsicTestSupport.configureChild(options);
            options.addAll(List.of(TestCharacterEncodingAlias.class.getName(), mode));
            var output = ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(options));
            Files.writeString(dumps.resolve("stdout.log"), output.getOutput());
            System.out.println(mode + " evidence: " + dumps);
            output.shouldHaveExitValue(0).shouldContain("ENCODING ALIAS PASSED " + mode);
            if (!mode.equals("interpreter")) {
                String compiler = mode.equals("jeandle") ? "jeandle" : "c2";
                String xml = Files.readString(log);
                for (String name : List.of("encode", "encodeAlias")) {
                    require(xml.lines().anyMatch(line -> line.startsWith("<nmethod ")
                            && line.contains("compiler='" + compiler + "'")
                            && line.contains("method='" + CALLER + " " + name + " ")
                            && !line.contains("compile_kind='osr'")), "Missing " + compiler + " " + name + " nmethod");
                }
            }
            if (mode.equals("jeandle") && output.getOutput().contains("ENCODING_INTRINSIC true")) {
                boolean stub = false;
                try (var files = Files.list(dumps)) {
                    for (Path file : files.filter(p -> p.getFileName().toString().startsWith(
                            CALLER.replace('.', '_') + "_encodeAlias_"))
                            .filter(p -> p.toString().endsWith("_optimized.ll")).toList()) {
                        String ir = Files.readString(file);
                        int begin = ir.indexOf("define hotspotcc i32 @\"" + CALLER.replace('.', '_') + "_encodeAlias(");
                        require(begin >= 0, "Missing alias wrapper definition: " + file);
                        String body = ir.substring(begin, ir.indexOf("\n}", begin));
                        stub |= body.contains("@encode_iso_array_stub(");
                    }
                }
                require(stub, "Missing compiled encoding intrinsic");
            }
        }
    }

    private static void exercise(String mode) throws Throwable {
        Class<?> caller = Class.forName(CALLER);
        Method method = caller.getMethod("encode", byte[].class, int.class, byte[].class, int.class, int.class);
        MethodHandle encode = MethodHandles.publicLookup().unreflect(method);
        Method aliasMethod = caller.getMethod("encodeAlias", byte[].class, int.class, int.class, int.class);
        MethodHandle alias = MethodHandles.permuteArguments(MethodHandles.publicLookup().unreflect(aliasMethod),
                MethodType.methodType(int.class, byte[].class, int.class, byte[].class, int.class, int.class),
                0, 1, 3, 4);
        WhiteBox wb = WhiteBox.getWhiteBox();
        boolean compiled = !mode.equals("interpreter");
        boolean checkTraps = mode.equals("jeandle") && CharacterIntrinsicTestSupport.reportEncodingSupport();
        System.out.println("ENCODING_INTRINSIC " + checkTraps);

        for (int[] range : new int[][] {{512, 0, 512}, {16, 16, 16}, {0, 32, 16}}) {
            byte[] data = source(Math.max(2048, 2 * (range[0] + range[2])), range[0], range[2]);
            byte[] expected = data.clone();
            putPrefix(expected, range[1], range[2]);
            check("disjoint-" + Arrays.toString(range), alias, aliasMethod, wb, compiled, checkTraps,
                    data, range[0], data, range[1], range[2], range[2], null, expected, false);
        }
        // Numeric intervals overlap, but separate objects cannot overwrite a read.
        byte[] separate = new byte[32];
        byte[] separateExpected = separate.clone();
        putPrefix(separateExpected, 1, 16);
        check("separate", encode, method, wb, compiled, checkTraps,
                source(32, 0, 16), 0, separate, 1, 16, 16, null, separateExpected, false);
        if (mode.equals("c2-intrinsic")) {
            System.out.println("ENCODING ALIAS PASSED " + mode);
            return;
        }

        byte[] generic = source(64, 16, 16);
        byte[] genericExpected = generic.clone();
        putPrefix(genericExpected, 0, 16);
        check("generic-disjoint", encode, method, wb, compiled, checkTraps,
                generic, 16, generic, 0, 16, 16, null, genericExpected, true);

        byte[] overlap = source(32, 0, 16);
        byte[] overlapExpected = overlap.clone();
        // The first store changes the next character's low byte on little
        // endian machines, and its high byte (making it unmappable) on big endian.
        putPrefix(overlapExpected, 2, LITTLE ? 16 : 1);
        if (LITTLE) overlapExpected[3] = 'A';
        check("overlap-future-read", alias, aliasMethod, wb, compiled, checkTraps,
                overlap, 0, overlap, 2, 16, LITTLE ? 16 : 1, null, overlapExpected, true);

        byte[] shortDst = source(32, 0, 16);
        byte[] shortDstExpected = shortDst.clone();
        putPrefix(shortDstExpected, 30, 2);
        check("destination-prefix", encode, method, wb, compiled, checkTraps,
                shortDst, 0, shortDst, 30, 4, 0, ArrayIndexOutOfBoundsException.class, shortDstExpected, true);

        byte[] shortSrc = source(32, 14, 2);
        byte[] shortSrcExpected = shortSrc.clone();
        putPrefix(shortSrcExpected, 0, 2);
        check("source-prefix", encode, method, wb, compiled, checkTraps,
                shortSrc, 14, shortSrc, 0, 3, 0, ArrayIndexOutOfBoundsException.class, shortSrcExpected, true);

        byte[] overflow = source(32, 1, 15);
        byte[] overflowExpected = overflow.clone();
        putPrefix(overflowExpected, 0, 15);
        check("count-overflow", encode, method, wb, compiled, checkTraps,
                overflow, 1, overflow, 0, Integer.MAX_VALUE, 0,
                ArrayIndexOutOfBoundsException.class, overflowExpected, true);

        for (int dp : new int[] {-1, Integer.MAX_VALUE}) {
            byte[] data = source(32, 0, 16);
            check("invalid-destination-" + dp, encode, method, wb, compiled, checkTraps,
                    data, 0, data, dp, 16, 0, ArrayIndexOutOfBoundsException.class, data.clone(), true);
        }

        byte[] rejected = source(32, 0, 16);
        rejected[LITTLE ? 1 : 0] = 4;
        check("first-rejection", encode, method, wb, compiled, checkTraps,
                rejected, 0, rejected, Integer.MAX_VALUE, Integer.MAX_VALUE, 0, null, rejected.clone(), false);
        check("first-rejection-null-destination", encode, method, wb, compiled, checkTraps,
                rejected, 0, null, -1, Integer.MAX_VALUE, 0, null, null, false);
        for (int count : new int[] {0, -1, Integer.MIN_VALUE}) {
            check("empty-" + count, encode, method, wb, compiled, checkTraps,
                    null, -1, null, Integer.MAX_VALUE, count, 0, null, null, false);
        }
        System.out.println("ENCODING ALIAS PASSED " + mode);
    }

    private static void check(String name, MethodHandle encode, Method method, WhiteBox wb,
                              boolean compiled, boolean checkTraps, byte[] src, int sp, byte[] dst,
                              int dp, int count, int result, Class<? extends Throwable> exception,
                              byte[] expected, boolean trap) throws Throwable {
        if (compiled) {
            wb.deoptimizeMethod(method);
            wb.clearMethodState(method);
            byte[] warmSrc = source(64, 16, 16);
            byte[] warmDst = new byte[16];
            for (int i = 0; i < 2000; i++) {
                int value = (int) encode.invokeExact(warmSrc, 16, warmDst, 0, 16);
                require(value == 16, "Warmup result");
            }
            require(wb.enqueueMethodForCompilation(method, 4) && wb.isMethodCompiled(method),
                    "Could not compile " + name);
        }
        int before = wb.getMethodTrapCount(method, INTRINSIC_TRAP);
        Throwable thrown = null;
        int actual = -1;
        try {
            actual = (int) encode.invokeExact(src, sp, dst, dp, count);
        } catch (Throwable t) {
            thrown = t;
        }
        require(exception == null ? thrown == null && actual == result : exception.isInstance(thrown),
                name + ": result=" + actual + ", exception=" + thrown);
        require(Arrays.equals(dst, expected), name + ": destination bytes");
        int traps = wb.getMethodTrapCount(method, INTRINSIC_TRAP) - before;
        if (checkTraps) {
            require(trap ? traps > 0 : traps == 0, name + ": intrinsic traps=" + traps);
            if (!trap) require(wb.isMethodCompiled(method), name + ": lost compiled method");
        }
        System.out.println("CHECK " + name + " intrinsic-traps=" + traps + " compiled=" + wb.isMethodCompiled(method));
    }

    private static byte[] source(int length, int sp, int count) {
        byte[] data = new byte[length];
        Arrays.fill(data, (byte) 7);
        for (int i = 0; i < count; i++) {
            data[2 * (sp + i) + (LITTLE ? 0 : 1)] = (byte) ('A' + i % 26);
            data[2 * (sp + i) + (LITTLE ? 1 : 0)] = 0;
        }
        return data;
    }

    private static void putPrefix(byte[] data, int dp, int count) {
        for (int i = 0; i < count; i++) data[dp + i] = (byte) ('A' + i % 26);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
