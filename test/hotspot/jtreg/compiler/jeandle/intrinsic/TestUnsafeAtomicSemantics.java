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
 * @summary Unsafe atomics on native and mixed bases, guard reexecution, local objects and concurrent publication.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicSemantics$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicSemantics
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicSemantics {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final long BYTES = U.arrayBaseOffset(byte[].class);
    private static final long COUNT = U.objectFieldOffset(Cell.class, "count");
    private static final long READY = U.objectFieldOffset(Cell.class, "ready");
    private static final long REF = U.objectFieldOffset(Cell.class, "ref");
    private static final long STATIC;
    private static final Object STATIC_BASE;
    static {
        try {
            var field = StaticCell.class.getDeclaredField("value");
            STATIC = U.staticFieldOffset(field);
            STATIC_BASE = U.staticFieldBase(field);
        } catch (ReflectiveOperationException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    static class StaticCell { static long value; }
    static class Cell { long count; int ready; int payload; Object ref; }
    static class Payload { int value; Payload(int value) { this.value = value; } }

    public static class Ops {
        public static long add(Object base, long offset, long value) {
            return U.getAndAddLong(base, offset, value);
        }
        public static long caxLong(Object base, long offset, long expected, long value) {
            return U.compareAndExchangeLong(base, offset, expected, value);
        }
        public static short caxShort(Object base, long offset, short expected, short value) {
            return U.compareAndExchangeShort(base, offset, expected, value);
        }
        public static boolean cas(Object base, long offset, long expected, long value) {
            return U.compareAndSetLong(base, offset, expected, value);
        }
        public static int acquire(Cell cell) {
            return U.compareAndExchangeIntAcquire(cell, READY, 1, 1);
        }
        public static void release(Cell cell) {
            U.compareAndExchangeIntRelease(cell, READY, 0, 1);
        }
        public static int local(int seed) {
            Cell cell = new Cell();
            Payload old = new Payload(seed);
            Payload value = new Payload(seed + 1);
            cell.ref = old;
            Object witness = U.compareAndExchangeReference(cell, REF, old, value);
            if (witness != old || cell.ref != value) throw new AssertionError("local CAS identity");
            Object replaced = U.getAndSetReference(cell, REF, old);
            if (replaced != value || cell.ref != old) throw new AssertionError("local xchg identity");
            return ((Payload) witness).value + ((Payload) replaced).value;
        }
    }

    private static Method compile(String name, Class<?>... parameters) throws Exception {
        Method method = Ops.class.getMethod(name, parameters);
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), name);
        Asserts.assertTrue(WB.isMethodCompiled(method), "compiled " + name);
        return method;
    }

    private static int alignmentTraps(Method method) {
        // The alignment guard can widen the Unsafe receiver check at the same invoke BCI.
        return WB.getMethodTrapCount(method, "intrinsic")
                + WB.getMethodTrapCount(method, "intrinsic_or_type_checked_inlining")
                + WB.getMethodTrapCount(method, "predicate")
                + WB.getMethodTrapCount(method, "profile_predicate");
    }

    public static void main(String[] args) throws Exception {
        byte[] heap = new byte[64];
        long nativeAddress = U.allocateMemory(64);
        try {
            U.setMemory(nativeAddress, 64, (byte) 0);
            for (int i = 0; i < 8; i++) {
                Ops.add(heap, BYTES + 8, 1);
                Ops.add(null, nativeAddress, 1);
                Ops.add(STATIC_BASE, STATIC, 1);
                Ops.caxLong(heap, BYTES + 8, 1, 2);
                Ops.caxShort(heap, BYTES + 24, (short) 0, (short) 7);
                Ops.cas(heap, BYTES + 8, 1, 2);
                Cell cell = new Cell();
                Ops.acquire(cell);
                Ops.release(cell);
                Asserts.assertEQ(Ops.local(i), 2 * i + 1);
            }
            Method add = compile("add", Object.class, long.class, long.class);
            Method cax = compile("caxLong", Object.class, long.class, long.class, long.class);
            Method shorts = compile("caxShort", Object.class, long.class, short.class, short.class);
            Method cas = compile("cas", Object.class, long.class, long.class, long.class);
            Method acquire = compile("acquire", Cell.class);
            Method release = compile("release", Cell.class);
            Method local = compile("local", int.class);
            U.putLong(heap, BYTES + 8, 20);
            U.putLong(nativeAddress, 30);
            StaticCell.value = 40;
            Asserts.assertEQ(Ops.add(heap, BYTES + 8, 3), 20L);
            Asserts.assertEQ(Ops.add(null, nativeAddress, 4), 30L);
            Asserts.assertEQ(Ops.add(STATIC_BASE, STATIC, 5), 40L);
            Asserts.assertEQ(U.getLong(heap, BYTES + 8), 23L);
            Asserts.assertEQ(U.getLong(nativeAddress), 34L);
            Asserts.assertEQ(StaticCell.value, 45L);
            for (int i = 0; i < 100; i++) Asserts.assertEQ(Ops.local(i), 2 * i + 1);
            Asserts.assertTrue(WB.isMethodCompiled(local), "local materialized execution");

            U.putShort(heap, BYTES + 25, (short) -123);
            int traps = WB.getMethodTrapCount(shorts);
            Asserts.assertEQ(Ops.caxShort(heap, BYTES + 25, (short) -123, (short) 300), (short) -123);
            Asserts.assertEQ(U.getShort(heap, BYTES + 25), (short) 300);
            Asserts.assertEQ(WB.getMethodTrapCount(shorts), traps,
                    "legal odd short uses compiled fast path without alignment trap");
            Asserts.assertTrue(WB.isMethodCompiled(shorts), "legal odd short stays compiled");
            traps = alignmentTraps(shorts);
            for (int i = 0; i < 4; i++) {
                try {
                    Ops.caxShort(heap, BYTES + 27, (short) 0, (short) 1);
                    throw new AssertionError("cross-word short must throw");
                } catch (IllegalArgumentException expected) { }
            }
            Asserts.assertGT(alignmentTraps(shorts), traps,
                    "cross-word short alignment guard executed");

            if (Platform.isX64()) {
                long expected = 0x1234567887654321L;
                long value = 0xfedcba9876543210L;
                U.putLong(heap, BYTES + 1, expected);
                traps = alignmentTraps(cax);
                Asserts.assertEQ(Ops.caxLong(heap, BYTES + 1, expected, value), expected);
                Asserts.assertEQ(U.getLong(heap, BYTES + 1), value);
                Asserts.assertGT(alignmentTraps(cax), traps, "long guard retained both double-slot arguments");
                for (int i = 0; i < 4; i++) {
                    Asserts.assertEQ(Ops.caxLong(heap, BYTES + 1, value, expected), value);
                    Asserts.assertEQ(Ops.caxLong(heap, BYTES + 1, expected, value), expected);
                }
            }
            concurrentCounter();
            publication();
            for (Method method : new Method[] {add, cas, acquire, release}) {
                Asserts.assertTrue(WB.isMethodCompiled(method), "compiled after assertions: " + method);
            }
            System.out.println("ATOMIC-SEMANTICS-PASSED");
        } finally {
            U.freeMemory(nativeAddress);
        }
    }

    private static void concurrentCounter() throws Exception {
        Cell cell = new Cell();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread[] threads = new Thread[4];
        for (int t = 0; t < threads.length; t++) {
            threads[t] = new Thread(() -> {
                try {
                    for (int i = 0; i < 5000; i++) Ops.add(cell, COUNT, 1);
                    for (int i = 0; i < 5000; i++) {
                        long old;
                        do { old = U.getLongVolatile(cell, COUNT); }
                        while (!Ops.cas(cell, COUNT, old, old + 1));
                    }
                } catch (Throwable problem) { failure.set(problem); }
            });
            threads[t].start();
        }
        for (Thread thread : threads) thread.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
        Asserts.assertEQ(cell.count, 40000L, "concurrent RMW updates");
    }

    private static void publication() throws Exception {
        Cell cell = new Cell();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread consumer = new Thread(() -> {
            try {
                for (int i = 1; i <= 1000; i++) {
                    while (Ops.acquire(cell) != 1) Thread.onSpinWait();
                    Asserts.assertEQ(cell.payload, i, "acquire sees published payload");
                    U.putIntRelease(cell, READY, 0);
                }
            } catch (Throwable problem) { failure.set(problem); }
        });
        consumer.setDaemon(true);
        consumer.start();
        for (int i = 1; i <= 1000; i++) {
            while (U.getIntAcquire(cell, READY) != 0) {
                if (failure.get() != null) throw new AssertionError(failure.get());
                Thread.onSpinWait();
            }
            cell.payload = i;
            Ops.release(cell);
        }
        consumer.join(30000);
        Asserts.assertFalse(consumer.isAlive(), "publication completed");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
}
