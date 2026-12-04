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
 * @summary Verify all 49 Unsafe atomic intrinsics, their memory orders and disabled fallback.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeAtomicIntrinsics
 */

package compiler.jeandle.intrinsic;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicIntrinsics {
    private static final Unsafe U = Unsafe.getUnsafe();

    private static List<Method> methods() {
        return Arrays.stream(AtomicWrappers.class.getDeclaredMethods())
                .sorted(Comparator.comparing(Method::getName)).toList();
    }

    public static void main(String[] args) throws Exception {
        Asserts.assertEQ(methods().size(), 49, "Atomic intrinsic inventory");
        for (boolean compressed : new boolean[] {true, false}) {
            for (boolean disabled : new boolean[] {false, true}) {
                Path dump = Files.createTempDirectory("unsafe-atomics-");
                List<String> command = new ArrayList<>(List.of(
                        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions",
                        "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler",
                        "-XX:-TieredCompilation", "-Xbatch", "-Xmx256m",
                        "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                        "-XX:" + (compressed ? "+" : "-") + "UseCompressedOops",
                        "-XX:CompileCommand=compileonly," + AtomicWrappers.class.getName() + "::*",
                        "-XX:CompileCommand=dontinline,jdk.internal.misc.Unsafe::*"));
                if (disabled) {
                    command.add("-XX:DisableIntrinsic=" + methods().stream()
                            .map(m -> "_" + m.getName()).collect(Collectors.joining(",")));
                }
                command.add(Runner.class.getName());
                OutputAnalyzer output = ProcessTools.executeCommand(
                        ProcessTools.createLimitedTestJavaProcessBuilder(command));
                output.shouldHaveExitValue(0).shouldContain("ATOMIC-EXECUTED:49");
                checkIR(dump, compressed, disabled);
            }
        }
    }

    private static void checkIR(Path dump, boolean compressed, boolean disabled) throws Exception {
        for (Method method : methods()) {
            String name = method.getName();
            FileCheck check = new FileCheck(dump.toString(), method, false);
            check.selectFunction("^define .*" + Pattern.quote(
                    AtomicWrappers.class.getName().replace('.', '_') + "_" + name + "("));
            if (disabled) {
                check.checkPattern("(call|invoke).*jdk_internal_misc_Unsafe_" + name + "\\(");
                check.checkNotPattern("cmpxchg|atomicrmw");
                continue;
            }
            String type = name.contains("Reference")
                    ? "ptr addrspace\\(" + (compressed ? 3 : 1) + "\\)"
                    : name.contains("Byte") ? "i8" : name.contains("Short") ? "i16"
                    : name.contains("Long") ? "i64" : "i32";
            if (name.startsWith("getAnd")) {
                check.checkPattern("atomicrmw " + (name.startsWith("getAndAdd") ? "add" : "xchg")
                        + " .*" + type + ".*seq_cst");
            } else {
                String orders = name.endsWith("Acquire") ? "acquire acquire"
                        : name.endsWith("Release") ? "release monotonic"
                        : name.endsWith("Plain") ? "monotonic monotonic" : "seq_cst seq_cst";
                check.checkPattern("cmpxchg " + (name.startsWith("weak") ? "weak " : "")
                        + "ptr.*" + type + ".*" + orders);
            }
            check.checkNotPattern("(call|invoke).*jdk_internal_misc_Unsafe_" + name + "\\(");
        }
    }

    private static Object number(Class<?> type, long value) {
        if (type == byte.class) return (byte) value;
        if (type == short.class) return (short) value;
        if (type == int.class) return (int) value;
        if (type == long.class) return value;
        throw new AssertionError(type);
    }

    private static void put(Object base, long offset, Class<?> type, Object value) {
        if (type == Object.class) U.putReference(base, offset, value);
        else if (type == byte.class) U.putByte(base, offset, (byte) value);
        else if (type == short.class) U.putShort(base, offset, (short) value);
        else if (type == int.class) U.putInt(base, offset, (int) value);
        else U.putLong(base, offset, (long) value);
    }

    private static Object get(Object base, long offset, Class<?> type) {
        if (type == Object.class) return U.getReference(base, offset);
        if (type == byte.class) return U.getByte(base, offset);
        if (type == short.class) return U.getShort(base, offset);
        if (type == int.class) return U.getInt(base, offset);
        return U.getLong(base, offset);
    }

    public static class Runner {
        public static void main(String[] args) throws Exception {
            WhiteBox wb = WhiteBox.getWhiteBox();
            int executed = 0;
            for (Method method : methods()) {
                for (int warmup = 0; warmup < 4; warmup++) {
                    verify(method);
                }
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
                Asserts.assertTrue(wb.isMethodCompiled(method), "Jeandle compilation: " + method);
                verify(method);
                Asserts.assertTrue(wb.isMethodCompiled(method), "Compiled execution retained: " + method);
                executed++;
            }
            System.out.println("ATOMIC-EXECUTED:" + executed);
        }

        private static void verify(Method method) throws Exception {
                Class<?> type = method.getParameterTypes()[2];
                boolean reference = type == Object.class;
                Object base = reference ? new Object[2] : new byte[32];
                long offset = reference ? U.arrayBaseOffset(Object[].class)
                        : U.arrayBaseOffset(byte[].class) + 8;
                Object expected = reference ? new Object() : number(type, -7);
                Object value = reference ? new Object() : number(type, 5);
                String name = method.getName();
                if (name.startsWith("getAndAdd")) {
                    int bits = type == byte.class ? 8 : type == short.class ? 16
                            : type == int.class ? 32 : 64;
                    Object max = number(type, bits == 64 ? Long.MAX_VALUE : (1L << (bits - 1)) - 1);
                    Object min = number(type, bits == 64 ? Long.MIN_VALUE : -(1L << (bits - 1)));
                    put(base, offset, type, max);
                    Asserts.assertEquals(method.invoke(null, base, offset, number(type, 1)), max, name);
                    Asserts.assertEquals(get(base, offset, type), min, name + " wraparound");
                } else if (name.startsWith("getAndSet")) {
                    put(base, offset, type, expected);
                    Asserts.assertEquals(method.invoke(null, base, offset, value), expected, name);
                    Asserts.assertEquals(get(base, offset, type), value, name + " update");
                } else if (name.startsWith("compareAndExchange")) {
                    put(base, offset, type, expected);
                    Asserts.assertEquals(method.invoke(null, base, offset, expected, value), expected, name);
                    Asserts.assertEquals(method.invoke(null, base, offset, expected, expected), value, name + " witness");
                    Asserts.assertEquals(get(base, offset, type), value, name + " failure leaves slot");
                } else {
                    put(base, offset, type, expected);
                    boolean success = false;
                    for (int retry = 0; retry < 1000 && !success; retry++) {
                        success = (boolean) method.invoke(null, base, offset, expected, value);
                    }
                    Asserts.assertTrue(success, name + " success");
                    Asserts.assertFalse((boolean) method.invoke(null, base, offset, expected, expected), name + " failure");
                    Asserts.assertEquals(get(base, offset, type), value, name + " update");
                }
                if (reference) {
                    put(base, offset, type, null);
                    Object result = method.getParameterCount() == 4
                            ? method.invoke(null, base, offset, null, value)
                            : method.invoke(null, base, offset, value);
                    if (method.getReturnType() == boolean.class) {
                        // A matching weak CAS may fail; memory still agrees with its success bit.
                        Asserts.assertSame(get(base, offset, type), (boolean) result ? value : null, name);
                    } else {
                        Asserts.assertNull(result, name + " null witness");
                        Asserts.assertSame(get(base, offset, type), value, name);
                    }
                }
        }
    }

    public static class AtomicWrappers {
        public static boolean compareAndSetReference(Object base, long offset, Object expected, Object value) {
            return U.compareAndSetReference(base, offset, expected, value);
        }

        public static boolean compareAndSetByte(Object base, long offset, byte expected, byte value) {
            return U.compareAndSetByte(base, offset, expected, value);
        }

        public static boolean compareAndSetShort(Object base, long offset, short expected, short value) {
            return U.compareAndSetShort(base, offset, expected, value);
        }

        public static boolean compareAndSetInt(Object base, long offset, int expected, int value) {
            return U.compareAndSetInt(base, offset, expected, value);
        }

        public static boolean compareAndSetLong(Object base, long offset, long expected, long value) {
            return U.compareAndSetLong(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetReferencePlain(Object base, long offset, Object expected, Object value) {
            return U.weakCompareAndSetReferencePlain(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetReferenceAcquire(Object base, long offset, Object expected, Object value) {
            return U.weakCompareAndSetReferenceAcquire(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetReferenceRelease(Object base, long offset, Object expected, Object value) {
            return U.weakCompareAndSetReferenceRelease(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetReference(Object base, long offset, Object expected, Object value) {
            return U.weakCompareAndSetReference(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetBytePlain(Object base, long offset, byte expected, byte value) {
            return U.weakCompareAndSetBytePlain(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetByteAcquire(Object base, long offset, byte expected, byte value) {
            return U.weakCompareAndSetByteAcquire(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetByteRelease(Object base, long offset, byte expected, byte value) {
            return U.weakCompareAndSetByteRelease(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetByte(Object base, long offset, byte expected, byte value) {
            return U.weakCompareAndSetByte(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetShortPlain(Object base, long offset, short expected, short value) {
            return U.weakCompareAndSetShortPlain(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetShortAcquire(Object base, long offset, short expected, short value) {
            return U.weakCompareAndSetShortAcquire(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetShortRelease(Object base, long offset, short expected, short value) {
            return U.weakCompareAndSetShortRelease(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetShort(Object base, long offset, short expected, short value) {
            return U.weakCompareAndSetShort(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetIntPlain(Object base, long offset, int expected, int value) {
            return U.weakCompareAndSetIntPlain(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetIntAcquire(Object base, long offset, int expected, int value) {
            return U.weakCompareAndSetIntAcquire(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetIntRelease(Object base, long offset, int expected, int value) {
            return U.weakCompareAndSetIntRelease(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetInt(Object base, long offset, int expected, int value) {
            return U.weakCompareAndSetInt(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetLongPlain(Object base, long offset, long expected, long value) {
            return U.weakCompareAndSetLongPlain(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetLongAcquire(Object base, long offset, long expected, long value) {
            return U.weakCompareAndSetLongAcquire(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetLongRelease(Object base, long offset, long expected, long value) {
            return U.weakCompareAndSetLongRelease(base, offset, expected, value);
        }

        public static boolean weakCompareAndSetLong(Object base, long offset, long expected, long value) {
            return U.weakCompareAndSetLong(base, offset, expected, value);
        }

        public static Object compareAndExchangeReference(Object base, long offset, Object expected, Object value) {
            return U.compareAndExchangeReference(base, offset, expected, value);
        }

        public static Object compareAndExchangeReferenceAcquire(Object base, long offset, Object expected, Object value) {
            return U.compareAndExchangeReferenceAcquire(base, offset, expected, value);
        }

        public static Object compareAndExchangeReferenceRelease(Object base, long offset, Object expected, Object value) {
            return U.compareAndExchangeReferenceRelease(base, offset, expected, value);
        }

        public static byte compareAndExchangeByte(Object base, long offset, byte expected, byte value) {
            return U.compareAndExchangeByte(base, offset, expected, value);
        }

        public static byte compareAndExchangeByteAcquire(Object base, long offset, byte expected, byte value) {
            return U.compareAndExchangeByteAcquire(base, offset, expected, value);
        }

        public static byte compareAndExchangeByteRelease(Object base, long offset, byte expected, byte value) {
            return U.compareAndExchangeByteRelease(base, offset, expected, value);
        }

        public static short compareAndExchangeShort(Object base, long offset, short expected, short value) {
            return U.compareAndExchangeShort(base, offset, expected, value);
        }

        public static short compareAndExchangeShortAcquire(Object base, long offset, short expected, short value) {
            return U.compareAndExchangeShortAcquire(base, offset, expected, value);
        }

        public static short compareAndExchangeShortRelease(Object base, long offset, short expected, short value) {
            return U.compareAndExchangeShortRelease(base, offset, expected, value);
        }

        public static int compareAndExchangeInt(Object base, long offset, int expected, int value) {
            return U.compareAndExchangeInt(base, offset, expected, value);
        }

        public static int compareAndExchangeIntAcquire(Object base, long offset, int expected, int value) {
            return U.compareAndExchangeIntAcquire(base, offset, expected, value);
        }

        public static int compareAndExchangeIntRelease(Object base, long offset, int expected, int value) {
            return U.compareAndExchangeIntRelease(base, offset, expected, value);
        }

        public static long compareAndExchangeLong(Object base, long offset, long expected, long value) {
            return U.compareAndExchangeLong(base, offset, expected, value);
        }

        public static long compareAndExchangeLongAcquire(Object base, long offset, long expected, long value) {
            return U.compareAndExchangeLongAcquire(base, offset, expected, value);
        }

        public static long compareAndExchangeLongRelease(Object base, long offset, long expected, long value) {
            return U.compareAndExchangeLongRelease(base, offset, expected, value);
        }

        public static byte getAndAddByte(Object base, long offset, byte value) {
            return U.getAndAddByte(base, offset, value);
        }

        public static short getAndAddShort(Object base, long offset, short value) {
            return U.getAndAddShort(base, offset, value);
        }

        public static int getAndAddInt(Object base, long offset, int value) {
            return U.getAndAddInt(base, offset, value);
        }

        public static long getAndAddLong(Object base, long offset, long value) {
            return U.getAndAddLong(base, offset, value);
        }

        public static Object getAndSetReference(Object base, long offset, Object value) {
            return U.getAndSetReference(base, offset, value);
        }

        public static byte getAndSetByte(Object base, long offset, byte value) {
            return U.getAndSetByte(base, offset, value);
        }

        public static short getAndSetShort(Object base, long offset, short value) {
            return U.getAndSetShort(base, offset, value);
        }

        public static int getAndSetInt(Object base, long offset, int value) {
            return U.getAndSetInt(base, offset, value);
        }

        public static long getAndSetLong(Object base, long offset, long value) {
            return U.getAndSetLong(base, offset, value);
        }

    }
}
