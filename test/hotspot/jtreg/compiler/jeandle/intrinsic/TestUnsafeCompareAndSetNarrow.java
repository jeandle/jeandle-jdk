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
 * @summary Verify raw int expected values preserve narrow Unsafe CAS results and updates.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc java.base/jdk.internal.org.objectweb.asm
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeCompareAndSetNarrow
 */

package compiler.jeandle.intrinsic;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jdk.internal.misc.Unsafe;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import jdk.internal.org.objectweb.asm.Opcodes;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeCompareAndSetNarrow implements Opcodes {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BASE = U.arrayBaseOffset(byte[].class);
    private static final String RAW_CLASS = "compiler.jeandle.intrinsic.RawUnsafeNarrowCalls";
    private static final MethodType CALL_TYPE = MethodType.methodType(
            int.class, Unsafe.class, Object.class, long.class, int.class, int.class);
    private static final List<String> NAMES = methodNames();

    // expected, stored value, raw update, stored update, successful CAS return.
    private static final int[][] BYTE_CASES = {
            {0, 0, 257, 1, 1}, {1, 1, -1, -1, 1}, {-1, -1, 128, -128, 1},
            {-128, -128, 127, 127, 1}, {127, 127, -128, -128, 1},
            {256, 0, 257, 1, 0}, {255, -1, 128, -128, 0},
            {-256, 0, -129, 127, 0}, {-129, 127, -128, -128, 0},
            {0x1234_5680, -128, -1, -1, 0},
            {Integer.MIN_VALUE, 0, 7, 7, 0}, {Integer.MAX_VALUE, -1, 0, 0, 0}
    };
    private static final int[][] SHORT_CASES = {
            {0, 0, 65537, 1, 1}, {1, 1, -1, -1, 1}, {-1, -1, 32768, -32768, 1},
            {-32768, -32768, 32767, 32767, 1}, {32767, 32767, -32768, -32768, 1},
            {65536, 0, 65537, 1, 0}, {65535, -1, 32768, -32768, 0},
            {-65536, 0, -32769, 32767, 0}, {-32769, 32767, -32768, -32768, 0},
            {0x1234_8000, -32768, -1, -1, 0},
            {Integer.MIN_VALUE, 0, 7, 7, 0}, {Integer.MAX_VALUE, -1, 0, 0, 0}
    };

    public static void main(String[] args) throws Exception {
        Class<?> calls = generate();
        for (String mode : List.of("int", "disabled", "enabled")) {
            Path dump = Files.createTempDirectory("unsafe-narrow-" + mode + "-");
            List<String> command = new ArrayList<>(List.of(
                    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                    "--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED",
                    "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI"));
            if (mode.equals("int")) {
                command.add("-Xint");
            } else {
                command.addAll(List.of("-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch",
                        "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                        "-XX:+CIPrintCompilerName", "-Xlog:jit+compilation=debug",
                        "-XX:CompileCommand=compileonly," + RAW_CLASS + "::*",
                        "-XX:CompileCommand=dontinline,jdk.internal.misc.Unsafe::*"));
                if (mode.equals("disabled")) {
                    command.add("-XX:DisableIntrinsic=" + NAMES.stream()
                            .map(name -> "_" + name).collect(Collectors.joining(",")));
                }
            }
            command.addAll(List.of(Runner.class.getName(), mode));
            OutputAnalyzer output = ProcessTools.executeCommand(
                    ProcessTools.createLimitedTestJavaProcessBuilder(command));
            output.shouldHaveExitValue(0).shouldContain("NARROW-ATOMIC-EXECUTED:16:" + mode);
            if (!mode.equals("int")) {
                for (String name : NAMES) {
                    output.shouldMatch("Jeandle:.*RawUnsafeNarrowCalls::" + name + " ");
                    Method method = calls.getMethod(name, CALL_TYPE.parameterArray());
                    FileCheck check = new FileCheck(dump.toString(), method, false);
                    check.selectFunction("^define .*" + Pattern.quote(
                            RAW_CLASS.replace('.', '_') + "_" + name + "("));
                    if (mode.equals("disabled")) {
                        check.checkPattern("(call|invoke).*jdk_internal_misc_Unsafe_" + name + "\\(");
                        check.checkNotPattern("cmpxchg");
                    } else {
                        check.checkPattern("cmpxchg .*" + (name.contains("Byte") ? "i8" : "i16"));
                        if (name.contains("Short")) {
                            check.checkPattern(Platform.isX64()
                                    ? "cmpxchg .*i16.*align 1" : "cmpxchg .*i32.*align 4");
                        }
                        check.checkNotPattern("(call|invoke).*jdk_internal_misc_Unsafe_" + name + "\\(");
                    }
                }
            }
        }
    }

    private static List<String> methodNames() {
        List<String> names = new ArrayList<>();
        for (String kind : List.of("Byte", "Short")) {
            names.add("compareAndSet" + kind);
            for (String suffix : List.of("", "Plain", "Acquire", "Release")) {
                names.add("weakCompareAndSet" + kind + suffix);
            }
            for (String suffix : List.of("", "Acquire", "Release")) {
                names.add("compareAndExchange" + kind + suffix);
            }
        }
        return names;
    }

    private static Class<?> generate() throws IllegalAccessException {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_PUBLIC | ACC_FINAL, RAW_CLASS.replace('.', '/'), null,
                "java/lang/Object", null);
        for (String name : NAMES) {
            String narrow = name.contains("Byte") ? "B" : "S";
            String result = name.startsWith("compareAndExchange") ? narrow : "Z";
            MethodVisitor method = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, name,
                    CALL_TYPE.toMethodDescriptorString(), null, null);
            method.visitCode();
            method.visitVarInsn(ALOAD, 0);
            method.visitVarInsn(ALOAD, 1);
            method.visitVarInsn(LLOAD, 2);
            // The verifier accepts int operands for byte/short parameters.
            // Keep their high bits by omitting i2b/i2s at this call site.
            method.visitVarInsn(ILOAD, 4);
            method.visitVarInsn(ILOAD, 5);
            method.visitMethodInsn(INVOKEVIRTUAL, "jdk/internal/misc/Unsafe", name,
                    "(Ljava/lang/Object;J" + narrow + narrow + ")" + result, false);
            method.visitInsn(IRETURN);
            method.visitMaxs(0, 0);
            method.visitEnd();
        }
        writer.visitEnd();
        return MethodHandles.lookup().defineClass(writer.toByteArray());
    }

    public static class Runner {
        public static void main(String[] args) throws Throwable {
            Class<?> calls = generate();
            boolean compiled = !args[0].equals("int");
            WhiteBox wb = compiled ? WhiteBox.getWhiteBox() : null;
            byte[] array = new byte[16];
            long nativeWord = U.allocateMemory(16);
            try {
                for (String name : NAMES) {
                    Method method = calls.getMethod(name, CALL_TYPE.parameterArray());
                    MethodHandle call = MethodHandles.lookup().findStatic(calls, name, CALL_TYPE);
                    // Resolve the target before requesting compilation.
                    U.putInt(array, BASE, 0);
                    int ignored = (int) call.invokeExact(U, (Object) array, BASE, 0, 0);
                    if (compiled) {
                        Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), name);
                        Asserts.assertTrue(wb.isMethodCompiled(method), "compiled " + name);
                    }
                    for (Object base : new Object[] {array, null}) {
                        long word = base == null ? nativeWord : BASE;
                        for (int delta : name.contains("Byte") ? new int[] {0} : new int[] {0, 1}) {
                            verify(call, name, base, word, delta);
                        }
                    }
                    if (compiled) {
                        Asserts.assertTrue(wb.isMethodCompiled(method), "stays compiled " + name);
                    }
                    System.out.println("NARROW-ATOMIC-CHECKED:" + name);
                }
            } finally {
                U.freeMemory(nativeWord);
            }
            System.out.println("NARROW-ATOMIC-EXECUTED:16:" + args[0]);
        }

        private static void verify(MethodHandle call, String name, Object base, long word,
                                   int delta) throws Throwable {
            boolean bytes = name.contains("Byte");
            boolean exchange = name.startsWith("compareAndExchange");
            boolean weak = name.startsWith("weak");
            long offset = word + delta;
            for (int[] values : bytes ? BYTE_CASES : SHORT_CASES) {
                String label = name + " native=" + (base == null) + " delta=" + delta
                        + " expected=" + values[0];
                U.setMemory(base, word, 16, (byte) 0x5a);
                put(base, offset, bytes, values[1]);
                boolean written = false;
                for (int attempt = 0; attempt < 1000; attempt++) {
                    int result = (int) call.invokeExact(U, base, offset, values[0], values[2]);
                    int stored = get(base, offset, bytes);
                    if (weak && stored == values[1]) {
                        Asserts.assertEQ(result, 0, label + " spurious failure");
                        continue;
                    }
                    Asserts.assertEQ(stored, values[3], label + " successful low-bit write");
                    Asserts.assertEQ(result, exchange ? values[1] : values[4], label + " result");
                    written = true;
                    break;
                }
                Asserts.assertTrue(written, label + " eventually writes");
                checkNeighbors(base, word, delta, bytes, label);

                put(base, offset, bytes, 2);
                int mismatch = (int) call.invokeExact(U, base, offset, values[0], values[2]);
                Asserts.assertEQ(mismatch, exchange ? 2 : 0, label + " mismatch result");
                Asserts.assertEQ(get(base, offset, bytes), 2, label + " mismatch leaves value");
                checkNeighbors(base, word, delta, bytes, label);
            }
        }

        private static void put(Object base, long offset, boolean bytes, int value) {
            if (bytes) {
                U.putByte(base, offset, (byte) value);
            } else {
                U.putShort(base, offset, (short) value);
            }
        }

        private static int get(Object base, long offset, boolean bytes) {
            return bytes ? U.getByte(base, offset) : U.getShort(base, offset);
        }

        private static void checkNeighbors(Object base, long word, int delta,
                                           boolean bytes, String label) {
            for (int i = 0; i < 16; i++) {
                if (i < delta || i >= delta + (bytes ? 1 : 2)) {
                    Asserts.assertEQ(U.getByte(base, word + i), (byte) 0x5a, label + " neighbor " + i);
                }
            }
        }
    }
}
