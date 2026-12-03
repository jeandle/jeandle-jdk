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
 * @summary Verify legal odd short atomics preserve ordering, alignment and neighboring bytes.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestUnsafeAtomicAlignment
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
public class TestUnsafeAtomicAlignment {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long BASE = U.arrayBaseOffset(byte[].class);

    public static void main(String[] args) throws Exception {
        Path dump = Files.createTempDirectory("unsafe-atomic-alignment-");
        OutputAnalyzer output = ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(
                "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED", "-Xbootclasspath/a:.",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-XX:+UseJeandleCompiler",
                "-XX:-TieredCompilation", "-Xbatch", "-Xmx128m", "-XX:+JeandleDumpIR",
                "-XX:JeandleDumpDirectory=" + dump,
                "-XX:CompileCommand=compileonly," + Wrappers.class.getName() + "::*",
                "-XX:CompileCommand=compileonly," + Dynamic.class.getName() + "::*",
                "-XX:CompileCommand=dontinline,jdk.internal.misc.Unsafe::*", Runner.class.getName()));
        output.shouldHaveExitValue(0).shouldContain("ODD-SHORT-EXECUTED:14");
        for (Method method : Wrappers.class.getDeclaredMethods()) {
            String name = method.getName();
            // Acquire/release add and set are Java wrappers, without VM intrinsic IDs.
            if (name.startsWith("getAnd") && !name.endsWith("Short")) continue;
            String ir = dumpFor(dump, "Wrappers", method.getName(), false);
            String orders = name.endsWith("Acquire") ? "acquire acquire"
                    : name.endsWith("Release") ? "release monotonic"
                    : name.endsWith("Plain") ? "monotonic monotonic" : "seq_cst seq_cst";
            String loadOrder = name.endsWith("Release") || name.endsWith("Plain") ? "monotonic"
                    : name.endsWith("Acquire") ? "acquire" : "seq_cst";
            if (Platform.isX64()) {
                String operation = name.startsWith("getAnd")
                        ? "atomicrmw " + (name.startsWith("getAndAdd") ? "add" : "xchg")
                                + ".*i16.*seq_cst.*align 1"
                        : "cmpxchg .*i16.*" + orders + ".*align 1";
                Asserts.assertTrue(Pattern.compile(operation).matcher(ir).find(),
                        method + " must use a word-sized atomic with truthful alignment");
                Asserts.assertFalse(ir.contains("unsafe_short_retry"),
                        method + " must not introduce a software retry loop");
            } else {
                Asserts.assertTrue(Pattern.compile("cmpxchg .*i32.*" + orders + ".*align 4").matcher(ir).find(),
                        method + " must use aligned word CAS with correct ordering");
                Asserts.assertTrue(Pattern.compile("load atomic i32, .*" + loadOrder + ".*align 4")
                        .matcher(ir).find(), method + " initial witness load needs failure ordering");
            }
            Asserts.assertFalse(ir.contains("@jdk_internal_misc_Unsafe_" + method.getName() + "("),
                    method + " must avoid Java fallback");
            Asserts.assertFalse(Pattern.compile("(cmpxchg|atomicrmw).*i16.*align 2").matcher(ir).find(),
                    method + " must not claim natural alignment for odd shorts");
            if (!Platform.isX64() && !name.startsWith("weak")) {
                Asserts.assertTrue(Pattern.compile("(?s)unsafe_short_retry[0-9]*:.*?"
                        + "@jeandle\\.safepoint_poll\\(\\) \\[ \"deopt\"\\(i64 1,").matcher(ir).find(),
                        method + " CAS failure retry needs a poll with reexecute state");
            }
        }
    }

    private static String dumpFor(Path directory, String holder, String method, boolean optimized) throws Exception {
        try (var files = Files.list(directory)) {
            var candidates = files.filter(p -> p.getFileName().toString().contains(holder + "_" + method + "_"))
                    .filter(p -> p.toString().endsWith(".ll"))
                    .filter(p -> p.toString().endsWith("_optimized.ll") == optimized).sorted().toList();
            Asserts.assertFalse(candidates.isEmpty(), "Missing IR: " + method);
            String name = TestUnsafeAtomicAlignment.class.getName().replace('.', '_')
                    + "$" + holder + "_" + method;
            var function = Pattern.compile("(?ms)^define [^\\n]*" + Pattern.quote(name + "(")
                    + ".*?^\\}").matcher(Files.readString(candidates.getLast()));
            Asserts.assertTrue(function.find(), "Missing root function: " + name);
            return function.group();
        }
    }

    public static class Runner {
        public static void main(String[] args) throws Exception {
            WhiteBox wb = WhiteBox.getWhiteBox();
            long nativeWord = U.allocateMemory(16);
            try {
                for (Method method : Wrappers.class.getDeclaredMethods()) {
                    for (int i = 0; i < 4; i++) verify(method, new byte[16], BASE);
                    Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
                    Asserts.assertTrue(wb.isMethodCompiled(method), "compiled " + method);
                    verify(method, new byte[16], BASE);
                    verify(method, null, nativeWord);
                    Asserts.assertTrue(wb.isMethodCompiled(method), "odd short stays compiled " + method);
                }
                verifyNeighborContention();
                verifyMovingGC();
                Method dynamic = Dynamic.class.getMethod("add", Object.class, long.class, short.class);
                Asserts.assertTrue(wb.enqueueMethodForCompilation(dynamic, 4), "compile dynamic alignment");
                Asserts.assertTrue(wb.isMethodCompiled(dynamic), "compiled dynamic alignment");
                verifyCrossWord(new byte[16], BASE + 3);
                verifyCrossWord(null, nativeWord + 3);
            } finally {
                U.freeMemory(nativeWord);
            }
            System.out.println("ODD-SHORT-EXECUTED:14");
        }

        private static void verify(Method method, Object base, long word) throws Exception {
            for (short old : new short[] {Short.MIN_VALUE, Short.MAX_VALUE, -1, 0}) {
                for (boolean match : new boolean[] {true, false}) {
                    U.putInt(base, word, 0x5a5a5a5a);
                    U.putShort(base, word + 1, old);
                    short expected = match ? old : (short) (old + 1);
                    short value = 257;
                    Object result = method.invoke(null, base, word, expected, value);
                    String name = method.getName();
                    short next;
                    if (name.startsWith("getAnd")) {
                        Asserts.assertEQ((short) result, old, name + " signed witness");
                        next = name.startsWith("getAndAdd") ? (short) (old + value) : value;
                    } else if (method.getReturnType() == boolean.class) {
                        boolean success = (boolean) result;
                        Asserts.assertFalse(success && !match, name + " mismatch");
                        if (!name.startsWith("weak")) Asserts.assertEQ(success, match, name);
                        next = success ? value : old;
                    } else {
                        Asserts.assertEQ((short) result, old, name + " signed witness");
                        next = match ? value : old;
                    }
                    Asserts.assertEQ(U.getShort(base, word + 1), next, name + " update");
                    Asserts.assertEQ(U.getByte(base, word), (byte) 0x5a, name + " preceding byte");
                    Asserts.assertEQ(U.getByte(base, word + 3), (byte) 0x5a, name + " following byte");
                }
            }
        }

        private static void verifyNeighborContention() throws Exception {
            byte[] array = new byte[16];
            U.putByte(array, BASE + 3, (byte) 0x5a);
            int count = 100_000;
            Thread neighbor = new Thread(() -> {
                for (int i = 0; i < count; i++) U.getAndAddByte(array, BASE, (byte) 1);
            });
            neighbor.start();
            for (int i = 0; i < count; i++) Wrappers.getAndAddShort(array, BASE, (short) 0, (short) 1);
            neighbor.join();
            Asserts.assertEQ(U.getByte(array, BASE), (byte) count, "neighbor updates survive word CAS retries");
            Asserts.assertEQ(U.getShort(array, BASE + 1), (short) count, "short updates survive neighbor contention");
            Asserts.assertEQ(U.getByte(array, BASE + 3), (byte) 0x5a, "following byte under contention");
        }

        private static void verifyMovingGC() throws Exception {
            byte[] array = new byte[16];
            U.putByte(array, BASE, (byte) 0x5a);
            U.putByte(array, BASE + 3, (byte) 0x5a);
            int count = 50_000;
            int threadCount = 4;
            CountDownLatch ready = new CountDownLatch(threadCount);
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread[] workers = new Thread[threadCount];
            for (int t = 0; t < threadCount; t++) {
                workers[t] = new Thread(() -> {
                    ready.countDown();
                    try {
                        start.await();
                        for (int i = 0; i < count; i++) {
                            Wrappers.getAndAddShort(array, BASE, (short) 0, (short) 1);
                        }
                    } catch (Throwable error) {
                        failure.compareAndSet(null, error);
                    }
                });
                workers[t].start();
            }
            ready.await();
            WhiteBox wb = WhiteBox.getWhiteBox();
            long before = wb.getObjectAddress(array);
            start.countDown();
            for (int i = 0; i < 20; i++) wb.fullGC();
            for (Thread worker : workers) worker.join();
            if (failure.get() != null) throw new AssertionError("GC contention worker", failure.get());
            Asserts.assertEQ(U.getShort(array, BASE + 1), (short) (threadCount * count),
                    "heap-derived CAS address survives GC and retries");
            Asserts.assertEQ(U.getByte(array, BASE), (byte) 0x5a, "preceding byte after GC");
            Asserts.assertEQ(U.getByte(array, BASE + 3), (byte) 0x5a, "following byte after GC");
            System.out.println("ODD-SHORT-GC:20 moved=" + (before != wb.getObjectAddress(array)));
        }

        private static void verifyCrossWord(Object base, long offset) {
            U.putLong(base, offset - 3, 0x5a5a5a5a5a5a5a5aL);
            try {
                Dynamic.add(base, offset, (short) 1);
                throw new AssertionError("cross-word update must throw");
            } catch (IllegalArgumentException expected) {
                Asserts.assertEQ(U.getLong(base, offset - 3), 0x5a5a5a5a5a5a5a5aL,
                        "cross-word exception preserves memory");
            }
        }
    }

    public static class Dynamic {
        public static short add(Object base, long offset, short value) {
            return U.getAndAddShort(base, offset, value);
        }
    }

    public static class Wrappers {
        public static boolean compareAndSetShort(Object base, long word, short expected, short value) {
            return U.compareAndSetShort(base, (word & ~3L) + 1, expected, value);
        }

        public static boolean weakCompareAndSetShort(Object base, long word, short expected, short value) {
            return U.weakCompareAndSetShort(base, (word & ~3L) + 1, expected, value);
        }

        public static boolean weakCompareAndSetShortPlain(Object base, long word, short expected, short value) {
            return U.weakCompareAndSetShortPlain(base, (word & ~3L) + 1, expected, value);
        }

        public static boolean weakCompareAndSetShortAcquire(Object base, long word, short expected, short value) {
            return U.weakCompareAndSetShortAcquire(base, (word & ~3L) + 1, expected, value);
        }

        public static boolean weakCompareAndSetShortRelease(Object base, long word, short expected, short value) {
            return U.weakCompareAndSetShortRelease(base, (word & ~3L) + 1, expected, value);
        }

        public static short compareAndExchangeShort(Object base, long word, short expected, short value) {
            return U.compareAndExchangeShort(base, (word & ~3L) + 1, expected, value);
        }

        public static short compareAndExchangeShortAcquire(Object base, long word, short expected, short value) {
            return U.compareAndExchangeShortAcquire(base, (word & ~3L) + 1, expected, value);
        }

        public static short compareAndExchangeShortRelease(Object base, long word, short expected, short value) {
            return U.compareAndExchangeShortRelease(base, (word & ~3L) + 1, expected, value);
        }

        public static short getAndAddShort(Object base, long word, short expected, short value) {
            return U.getAndAddShort(base, (word & ~3L) + 1, value);
        }

        public static short getAndAddShortAcquire(Object base, long word, short expected, short value) {
            return U.getAndAddShortAcquire(base, (word & ~3L) + 1, value);
        }

        public static short getAndAddShortRelease(Object base, long word, short expected, short value) {
            return U.getAndAddShortRelease(base, (word & ~3L) + 1, value);
        }

        public static short getAndSetShort(Object base, long word, short expected, short value) {
            return U.getAndSetShort(base, (word & ~3L) + 1, value);
        }

        public static short getAndSetShortAcquire(Object base, long word, short expected, short value) {
            return U.getAndSetShortAcquire(base, (word & ~3L) + 1, value);
        }

        public static short getAndSetShortRelease(Object base, long word, short expected, short value) {
            return U.getAndSetShortRelease(base, (word & ~3L) + 1, value);
        }

    }
}
