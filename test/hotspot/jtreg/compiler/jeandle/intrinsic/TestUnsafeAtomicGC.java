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
 * @summary Unsafe reference CAS/xchg barriers and atomic witnesses across moving GC and G1 marking.
 * @requires vm.bits == "64" & vm.gc.G1 & vm.gc.Serial
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI -XX:+UseG1GC -XX:+UseCompressedOops
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -Xms64m -Xmx64m
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicGC$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicGC true
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI -XX:+UseG1GC -XX:-UseCompressedOops
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -Xms64m -Xmx64m
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicGC$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicGC true
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI -XX:+UseSerialGC -XX:+UseCompressedOops
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -Xms64m -Xmx64m
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicGC$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicGC false
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI -XX:+UseSerialGC -XX:-UseCompressedOops
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -Xms64m -Xmx64m
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicGC$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicGC false
 */

package compiler.jeandle.intrinsic;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicGC {
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final long REF = U.objectFieldOffset(Cell.class, "ref");
    private static final long REFERENT = U.objectFieldOffset(Reference.class, "referent");
    private static Cell holder;
    private static Cell[] snapshotCells;
    private static WeakReference<?>[] snapshotReferences;
    static class Cell { Object ref; }
    static class Payload {
        int value;
        long pad0, pad1, pad2, pad3;
        Payload(int value) { this.value = value; }
    }

    public static class Ops {
        public static void installCAS(Cell cell, int value) {
            Object old = cell.ref;
            Object next = new Payload(value);
            if (!U.compareAndSetReference(cell, REF, old, next)) throw new AssertionError("CAS");
        }
        public static void installXchg(Cell cell, int value) {
            U.getAndSetReference(cell, REF, new Payload(value));
        }
        public static Object caxAcrossGC(Cell cell, Object expected, Object value) {
            Object old = U.compareAndExchangeReference(cell, REF, expected, value);
            collect();
            return old;
        }
        public static Object xchgAcrossGC(Cell cell, Object value) {
            Object old = U.getAndSetReference(cell, REF, value);
            collect();
            return old;
        }
        public static Object referent(Object base, long offset, Object expected, Object value) {
            return U.compareAndExchangeReference(base, offset, expected, value);
        }
        public static void clearCAS(Cell cell) {
            Object expected = cell.ref;
            if (!U.compareAndSetReference(cell, REF, expected, null)) throw new AssertionError("clear CAS");
        }
        public static void clearXchg(Cell cell) {
            U.getAndSetReference(cell, REF, null);
        }
        public static boolean exchangeWasNull(Cell cell) {
            return U.getAndSetReference(cell, REF, null) == null;
        }
        public static boolean compareWitnessWasNull(Cell cell) {
            return U.compareAndExchangeReference(cell, REF, null, null) == null;
        }
        public static Object compareNullWithNull(Cell cell) {
            return U.compareAndExchangeReference(cell, REF, null, null);
        }
        public static Object branchAcrossGC(boolean branch, Cell cell, Object expected, Object value) {
            Object old = branch ? U.compareAndExchangeReference(cell, REF, expected, null)
                                : U.compareAndExchangeReferenceAcquire(cell, REF, expected, value);
            collect();
            return old;
        }
        public static boolean weak(Cell cell, Object expected, Object value) {
            return U.weakCompareAndSetReferencePlain(cell, REF, expected, value);
        }
    }

    public static void collect() { WB.youngGC(); }

    private static void prepareSnapshot() {
        snapshotCells = new Cell[300];
        snapshotReferences = new WeakReference<?>[snapshotCells.length];
        for (int i = 0; i < snapshotCells.length; i++) {
            Cell cell = new Cell();
            Object payload = new Payload(1000 + i);
            cell.ref = payload;
            snapshotCells[i] = cell;
            snapshotReferences[i] = new WeakReference<>(payload);
        }
    }

    private static void verifySnapshot(boolean retained) {
        for (int i = 0; i < snapshotReferences.length; i++) {
            Object payload = snapshotReferences[i].get();
            if (retained && i % 3 != 2) {
                Asserts.assertNotNull(payload, "SATB retained overwritten payload " + i);
                Asserts.assertEQ(((Payload) payload).value, 1000 + i);
            } else {
                Asserts.assertNull(payload, "snapshot-only payload cleared " + i);
            }
        }
        System.out.println("ATOMIC-SATB-SNAPSHOT-RETAINED:" + retained);
    }

    private static void checkNullWitnesses(Cell cell) {
        cell.ref = cell;
        Asserts.assertFalse(Ops.compareWitnessWasNull(cell));
        Asserts.assertSame(cell.ref, cell);
        Asserts.assertFalse(Ops.exchangeWasNull(cell));
        Asserts.assertTrue(Ops.compareWitnessWasNull(cell));
        Asserts.assertTrue(Ops.exchangeWasNull(cell));
    }

    public static void main(String[] args) throws Exception {
        holder = new Cell();
        for (int i = 0; i < 4; i++) {
            checkNullWitnesses(holder);
            Ops.installCAS(holder, i);
            Object observed = holder.ref;
            Asserts.assertSame(Ops.compareNullWithNull(holder), observed);
            Asserts.assertSame(holder.ref, observed);
            Ops.clearCAS(holder);
            Asserts.assertNull(Ops.compareNullWithNull(holder));
            Ops.installXchg(holder, i);
            Ops.clearXchg(holder);
            Object branchOld = new Payload(i);
            holder.ref = branchOld;
            Asserts.assertSame(Ops.branchAcrossGC((i & 1) == 0, holder, branchOld, null), branchOld);
            Ops.installXchg(holder, i);
            Object old = holder.ref;
            Object next = new Payload(i);
            Asserts.assertSame(Ops.caxAcrossGC(holder, old, next), old);
            Asserts.assertSame(Ops.xchgAcrossGC(holder, old), next);
            boolean swapped = Ops.weak(holder, old, next);
            Object current = swapped ? next : old;
            Asserts.assertSame(holder.ref, current, "weak CAS result agrees with slot");
            Asserts.assertSame(Ops.referent(holder, REF, current, old), current);
        }
        for (Method method : Ops.class.getDeclaredMethods()) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), method.toString());
            Asserts.assertTrue(WB.isMethodCompiled(method), "compiled " + method);
        }
        checkNullWitnesses(holder);
        Asserts.assertNull(Ops.compareNullWithNull(holder), "null/null CAS success witness");
        Object mismatch = new Payload(42);
        holder.ref = mismatch;
        Asserts.assertSame(Ops.compareNullWithNull(holder), mismatch, "null/null CAS failure witness");
        Asserts.assertSame(holder.ref, mismatch, "failed CAS preserves slot");
        WB.fullGC();
        Asserts.assertTrue(WB.isObjectInOldGen(holder), "old base for remembered-set updates");
        for (int i = 0; i < 20; i++) {
            Ops.installCAS(holder, i * 2);
            WB.youngGC();
            Asserts.assertEQ(((Payload) holder.ref).value, i * 2, "CAS young reference survived");
            Ops.installXchg(holder, i * 2 + 1);
            WB.youngGC();
            Asserts.assertEQ(((Payload) holder.ref).value, i * 2 + 1, "xchg young reference survived");
            Object old = holder.ref;
            Object next = new Payload(100 + i);
            Asserts.assertSame(Ops.caxAcrossGC(holder, old, next), old, "CAS witness after safepoint");
            Asserts.assertSame(Ops.xchgAcrossGC(holder, old), next, "xchg witness after safepoint");
        }
        for (boolean branch : new boolean[] {true, false}) {
            Object expected = new Payload(branch ? 800 : 801);
            holder.ref = expected;
            Asserts.assertFalse(WB.isObjectInOldGen(expected), "young branch witness");
            long addressBefore = WB.getObjectAddress(expected);
            Object value = new Payload(802);
            Object old = Ops.branchAcrossGC(branch, holder, expected, value);
            Asserts.assertSame(old, expected, "relocated branch witness identity");
            Asserts.assertTrue(addressBefore != WB.getObjectAddress(expected), "branch witness actually moved");
            Asserts.assertEQ(((Payload) old).value, branch ? 800 : 801, "branch witness after moving GC");
            Asserts.assertSame(holder.ref, branch ? null : value, "branch CAS update");
            Asserts.assertTrue(WB.isMethodCompiled(Ops.class.getMethod("branchAcrossGC",
                    boolean.class, Cell.class, Object.class, Object.class)), "branch compiled execution");
        }
        Object before = new Payload(700);
        Object after = new Payload(701);
        WeakReference<Object> reference = new WeakReference<>(before);
        Asserts.assertSame(Ops.referent(reference, REFERENT, before, after), before);
        Asserts.assertSame(reference.get(), after);
        Reference.reachabilityFence(before);
        Reference.reachabilityFence(after);

        if (Boolean.parseBoolean(args[0])) {
            prepareSnapshot();
            WB.fullGC();
            WB.concurrentGCAcquireControl();
            try {
                int cycles = WB.g1CompletedConcurrentMarkCycles();
                WB.concurrentGCRunTo(WB.AFTER_MARKING_STARTED);
                Asserts.assertTrue(WB.g1InConcurrentMark(), "SATB update phase active");
                for (int i = 0; i < 100; i++) {
                    Ops.installCAS(holder, i);
                    Ops.installXchg(holder, i + 1);
                    Object expected = holder.ref;
                    Object value = new Payload(i + 2);
                    boolean success = Ops.weak(holder, expected, value);
                    Asserts.assertSame(holder.ref, success ? value : expected);
                    Asserts.assertFalse(Ops.weak(holder, new Object(), expected));
                }
                for (int i = 0; i < snapshotCells.length; i++) {
                    if (i % 3 == 0) Ops.clearCAS(snapshotCells[i]);
                    else if (i % 3 == 1) {
                        if (i % 2 == 0) Ops.clearXchg(snapshotCells[i]);
                        else Asserts.assertFalse(Ops.exchangeWasNull(snapshotCells[i]));
                    } else {
                        // Negative control deliberately bypasses the reference
                        // pre-barrier, so the snapshot-only payload is unmarked.
                        if (WB.getBooleanVMFlag("UseCompressedOops")) U.putInt(snapshotCells[i], REF, 0);
                        else U.putLong(snapshotCells[i], REF, 0L);
                    }
                }
                WB.concurrentGCRunToIdle();
                verifySnapshot(true);
                Asserts.assertGT(WB.g1CompletedConcurrentMarkCycles(), cycles, "mark cycle completed");
                System.out.println("ATOMIC-SATB-ACTIVE-UPDATES:100");
            } finally {
                WB.concurrentGCReleaseControl();
            }
            WB.fullGC();
            verifySnapshot(false);
        }
        WB.fullGC();
        Asserts.assertTrue(holder.ref instanceof Payload);
        for (Method method : Ops.class.getDeclaredMethods()) {
            Asserts.assertTrue(WB.isMethodCompiled(method), "compiled after GC assertions: " + method);
        }
        System.out.println("ATOMIC-GC-PASSED");
    }
}
