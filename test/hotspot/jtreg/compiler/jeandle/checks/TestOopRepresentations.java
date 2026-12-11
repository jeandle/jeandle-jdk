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
 * @summary Check Java reference identity, exception order, and references live through GC and deoptimization
 * @requires (vm.gc.Serial & vm.gc.G1) & vm.bits == "64"
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.checks.CheckLoopShape
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:-UseCompressedOops
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:+JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=1g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=8g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:+JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=64g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=67g
 *      -XX:+JeandleDumpIR -DcheckNarrowScope=true
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseG1GC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=1g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::emptyCheckpoint
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::walkCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseG1GC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=64g
 *      -XX:+JeandleDumpIR -DcheckNarrowScope=true -DstripMined=true
 *      compiler.jeandle.checks.TestOopRepresentations
 */
package compiler.jeandle.checks;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Method;
import java.util.Random;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestOopRepresentations {
    static final Pattern loopTest = Pattern.compile("icmp (eq|ne) ptr addrspace\\(3\\)");
    static final WhiteBox WB = WhiteBox.getWhiteBox();
    static Method lockedMethod;
    static Method identityMethod;
    static boolean deoptIdentity;
    static boolean collect;
    static int recovered;
    static volatile Box cursor;

    static class Box {
        Box first;
        Box second;
        int value;
    }

    static boolean testSame(Box holder) { return holder.first == holder.second; }
    static boolean testDifferent(Box holder) { return holder.first != holder.second; }
    static boolean testEmpty(Box holder) { return holder.first == null; }
    static int testRead(Box holder) {
        Box ref = holder.first;
        return ref == null ? 9 : ref.value;
    }
    static void testClear(Box holder, Box[] array) {
        holder.first = null;
        array[0] = null;
    }
    static int testArray(Box[] array, int i) { return array[i].value; }

    static Box testPrevious() {
        Box previous = null;
        for (;;) {
            Box current = cursor;
            if (current == null) return previous;
            previous = current;
            cursor = null;
        }
    }

    // Keep a decoded object in the monitor, a field and an array while the
    // helper moves young objects and deoptimizes this activation.
    static Box testLocked(Box holder) {
        Box ref = holder.first;
        if (ref == null) return null;
        synchronized (ref) {
            Box local = new Box();
            Box[] array = {ref};
            local.second = ref;
            checkpoint();
            if (!Thread.holdsLock(local.second) || array[0] != local.second) {
                throw new AssertionError("monitor or reconstructed reference");
            }
            return array[0];
        }
    }

    static void checkpoint() {
        if (collect) {
            Asserts.assertTrue(WB.isMethodCompiled(lockedMethod));
            WB.youngGC();
            WB.deoptimizeMethod(lockedMethod);
            recovered++;
        }
    }

    // At the call BCI, a and b occupy locals in the first method. In the
    // second, the left operand of == is already on the expression stack.
    static boolean testLocalIdentity(Box holder) {
        Box a = holder.first, b = holder.second;
        identityCheckpoint(a, b);
        return a == b;
    }

    static boolean testStackIdentity(Box holder) {
        return holder.first == identityCheckpoint(holder, holder).second;
    }

    // The references are compared after a call that takes no wide argument.
    static boolean testLocalIdentityAfterCall(Box holder) {
        Box a = holder.first, b = holder.second;
        emptyCheckpoint();
        return a == b;
    }

    static Box identityCheckpoint(Box a, Box b) {
        if (identityMethod != null) {
            Asserts.assertTrue(WB.isMethodCompiled(identityMethod));
            WB.youngGC();
            if (deoptIdentity) {
                WB.deoptimizeMethod(identityMethod);
            }
        }
        return b;
    }

    static void emptyCheckpoint() {
        if (identityMethod != null) {
            Asserts.assertTrue(WB.isMethodCompiled(identityMethod));
            WB.youngGC();
            if (deoptIdentity) {
                WB.deoptimizeMethod(identityMethod);
            }
        }
    }

    // The head of the walk is read from a field: the loop variable is merged
    // from decoded values and compared in the narrow form. Both nodes of the
    // iteration are read before the call, so the walk crosses it with narrow
    // frame states only.
    static final Box[] entry = new Box[1];

    static int testWalkNarrowSlot() {
        int sum = 0;
        Box node = entry[0];
        while (node != null) {
            sum += node.value;
            Box next = node.first;
            walkCheckpoint();
            node = next;
        }
        return sum;
    }

    // The next node is read after the call: the decoded loop variable lives
    // across it in a wide frame-state slot.
    static int testWalkWideSlot() {
        int sum = 0;
        for (Box node = entry[0]; node != null; node = node.first) {
            sum += node.value;
            walkCheckpoint();
        }
        return sum;
    }

    static Method walkMethod;
    static int walkCalls;
    static int walkAt;
    static boolean walkDeopt;
    static int walkEvents;

    static void walkCheckpoint() {
        if (walkMethod != null && ++walkCalls == walkAt) {
            Asserts.assertTrue(WB.isMethodCompiled(walkMethod));
            WB.youngGC();
            if (walkDeopt) {
                WB.deoptimizeMethod(walkMethod);
            }
            walkEvents++;
        }
    }

    // A walk without a call is strip-mined: the loop head tests the next
    // node, and the poll lies between the head and the backedge. The loop
    // variable is merged in the narrow form there as well. It crosses the
    // poll as a narrow root and frame-state slot.
    static int testWalkPolled() {
        int sum = 0;
        for (Box node = entry[0]; node != null; node = node.first) {
            sum += node.value;
        }
        return sum;
    }

    static volatile boolean walkGo, walkStop, walkDone;
    static volatile long walkStart, walkEnd, walkCpu;
    static volatile int walkResult;

    // Runs one compiled walk per request and reports how long it ran.
    static Thread polledWalker() {
        return new Thread(() -> {
            ThreadMXBean bean = ManagementFactory.getThreadMXBean();
            while (!walkStop) {
                while (!walkGo && !walkStop) {
                }
                if (walkStop) {
                    break;
                }
                walkGo = false;
                long cpu = bean.getThreadCpuTime(Thread.currentThread().getId());
                walkStart = System.nanoTime();
                walkResult = testWalkPolled();
                walkEnd = System.nanoTime();
                walkCpu = bean.getThreadCpuTime(Thread.currentThread().getId()) - cpu;
                walkDone = true;
            }
        });
    }

    interface Interrupter {
        void run();
    }

    // Requests an operation from this thread as soon as the walk starts in
    // the other one. The walk stops for the operation at its poll, so it
    // loses more time than the operation took; one that starts after the
    // operation loses none. Whether that happened decides if the walk was
    // interrupted.
    static boolean interruptWalk(Interrupter interrupter) {
        walkDone = false;
        long start = walkStart;
        walkGo = true;
        while (walkStart == start) {
        }
        long request = System.nanoTime();
        interrupter.run();
        long served = System.nanoTime();
        while (!walkDone) {
        }
        long lost = (walkEnd - walkStart) - walkCpu;
        return walkStart < request && served < walkEnd && lost > (served - request) / 2;
    }

    // The nodes are scattered: every step of the walk is a cache miss, which
    // makes the walk last long enough to be interrupted.
    static Box scatteredList(int length) {
        Box[] nodes = new Box[length];
        for (int i = 0; i < length; i++) {
            nodes[i] = new Box();
            nodes[i].value = i;
        }
        Random random = new Random(length);
        for (int i = length - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            Box node = nodes[i];
            nodes[i] = nodes[j];
            nodes[j] = node;
        }
        for (int i = 1; i < length; i++) {
            nodes[i - 1].first = nodes[i];
        }
        return nodes[0];
    }

    // Collections and a deoptimization reach the walk while it runs compiled.
    // The reference in its loop variable is updated by the former and
    // restored from the latter. A debug build zaps the freed young space
    // during the collection, so a reference that was left behind reads the
    // zapped pattern and not the intact old copy of the list.
    static void checkPolledWalk(Method method) throws Exception {
        int length = Runtime.getRuntime().maxMemory() > 200L << 20 ? 400_000 : 80_000;
        Thread walker = polledWalker();
        walker.setDaemon(true);
        walker.start();
        int collected = 0, deoptimized = 0;
        for (int attempt = 0; attempt < 16 && (collected < 3 || deoptimized < 2); attempt++) {
            boolean deopt = collected >= 3;
            WB.enqueueMethodForCompilation(method, 4);
            Asserts.assertTrue(WB.isMethodCompiled(method), method.toString());
            // The new list starts at the beginning of the young generation.
            WB.youngGC();
            Box head = scatteredList(length);
            entry[0] = head;
            // The node values are 0..length - 1.
            int expected = (int) ((long) length * (length - 1) / 2);
            long address = WB.getObjectAddress(head);
            boolean inside;
            if (!deopt) {
                inside = interruptWalk(() -> WB.youngGC());
                Asserts.assertTrue(WB.isMethodCompiled(method), "no deoptimization expected");
                Asserts.assertTrue(WB.getObjectAddress(head) != address, "walked list moved");
            } else {
                // The deoptimization of a running activation is carried out
                // at the next safepoint.
                inside = interruptWalk(() -> {
                    WB.youngGC();
                    WB.deoptimizeMethod(method);
                    WB.youngGC();
                });
                Asserts.assertFalse(WB.isMethodCompiled(method), "deoptimized in the walk");
            }
            Asserts.assertEquals(walkResult, expected, "walked list after the interruption");
            if (inside) {
                if (deopt) {
                    deoptimized++;
                } else {
                    collected++;
                }
            }
        }
        walkStop = true;
        walker.join();
        System.out.println("polled walk of " + length + " nodes: " + collected
                + " collections and " + deoptimized + " deoptimizations inside the compiled walk");
        Asserts.assertTrue(collected >= 3, "collections inside the compiled walk: " + collected);
        Asserts.assertTrue(deoptimized >= 2, "deoptimizations inside the compiled walk: " + deoptimized);
    }

    static Box list(int length) {
        Box head = null;
        for (int i = 0; i < length; i++) {
            Box node = new Box();
            node.value = i;
            node.first = head;
            head = node;
        }
        return head;
    }

    static int walkSum(Box head) {
        int sum = 0;
        for (Box node = head; node != null; node = node.first) {
            sum += node.value;
        }
        return sum;
    }

    static void checkWalk(Method method, boolean deopt) throws Exception {
        for (int round = 0; round < 3; round++) {
            WB.enqueueMethodForCompilation(method, 4);
            Asserts.assertTrue(WB.isMethodCompiled(method), method.toString());
            Box head = list(300);
            entry[0] = head;
            int expected = walkSum(head);
            long address = WB.getObjectAddress(head);
            walkMethod = method;
            walkAt = 150;
            walkDeopt = deopt;
            walkCalls = 0;
            int events = walkEvents;
            int actual = (int) method.invoke(null);
            walkMethod = null;
            Asserts.assertEquals(actual, expected);
            Asserts.assertEquals(walkEvents - events, 1, "collection inside the walk");
            Asserts.assertTrue(WB.getObjectAddress(head) != address, "walked list moved");
            Asserts.assertEquals(WB.isMethodCompiled(method), !deopt, method.toString());
        }
    }

    interface Shape {
        boolean run(Box holder);
    }

    static void checkIdentityDeopt(Method method, Shape shape, boolean deopt) {
        deoptIdentity = deopt;
        for (int variant = 0; variant < 4; variant++) {
            WB.enqueueMethodForCompilation(method, 4);
            Asserts.assertTrue(WB.isMethodCompiled(method), method.toString());
            Box holder = new Box();
            Box fresh = new Box();
            holder.first = variant == 2 ? null : fresh;
            holder.second = variant == 0 ? fresh : variant == 3 ? null : new Box();
            boolean expected = holder.first == holder.second;
            long address = WB.getObjectAddress(fresh);
            identityMethod = method;
            boolean actual = shape.run(holder);
            identityMethod = null;
            Asserts.assertEquals(actual, expected);
            Asserts.assertTrue(WB.getObjectAddress(fresh) != address, "young object moved");
            Asserts.assertEquals(WB.isMethodCompiled(method), !deopt, method.toString());
        }
    }

    // DeoptValueEncoding stores the slot index, the local/stack tag and the
    // HotSpot basic type. A narrow GC marker has a different tag.
    static long encoding(boolean stack, int index, int basicType) {
        return ((long) index << 32) | ((stack ? 1L : 0L) << 16) | basicType;
    }

    static String deoptState(Method method, String text) throws Exception {
        String call = CheckLoopShape.ordinaryRoot(method).lines()
                .filter(line -> line.contains("gc.statepoint") && line.contains(text))
                .findFirst().orElseThrow();
        return call.substring(call.indexOf("\"deopt\"("));
    }

    static void assertSlot(Method method, String callee, boolean stack, int index, boolean narrow)
            throws Exception {
        // A wide reference is a T_OBJECT slot; a narrow one is T_NARROWOOP.
        long encoding = encoding(stack, index, narrow ? 16 : 12);
        String type = narrow ? "ptr addrspace(3) " : "ptr addrspace(1) ";
        Asserts.assertTrue(deoptState(method, "_" + callee + "(").contains("i64 " + encoding + ", " + type),
                method.getName() + " slot " + index);
    }

    static void compare(Box holder, Box a, Box b) {
        holder.first = a;
        holder.second = b;
        Asserts.assertEquals(testSame(holder), a == b);
        Asserts.assertEquals(testDifferent(holder), a != b);
        Asserts.assertEquals(testEmpty(holder), a == null);
        Asserts.assertEquals(testRead(holder), a == null ? 9 : a.value);
    }

    public static void main(String[] args) throws Exception {
        Box h = new Box();
        Box a = new Box();
        Box b = new Box();
        a.value = 17;
        b.value = 21;
        Box[] array = {a};
        Box[] values = {null, a, b};
        lockedMethod = TestOopRepresentations.class.getDeclaredMethod("testLocked", Box.class);
        for (int i = 0; i < 2000; i++) {
            compare(h, values[i % 3], values[(i / 3) % 3]);
            Asserts.assertEquals(testLocalIdentity(h), h.first == h.second);
            Asserts.assertEquals(testStackIdentity(h), h.first == h.second);
            Box initial = values[i % 3];
            cursor = initial;
            Asserts.assertTrue(testPrevious() == initial);
            Asserts.assertTrue(testLocked(h) == h.first);
            array[0] = a;
            Asserts.assertEquals(testArray(array, 0), 17);
            testClear(h, array);
        }
        for (Method m : TestOopRepresentations.class.getDeclaredMethods()) {
            if (m.getName().startsWith("test")) {
                WB.enqueueMethodForCompilation(m, 4);
                Asserts.assertTrue(WB.isMethodCompiled(m), m.toString());
            }
        }
        for (Box x : values) {
            for (Box y : values) compare(h, x, y);
        }
        cursor = a;
        Asserts.assertTrue(testPrevious() == a);
        Asserts.assertTrue(testPrevious() == null);
        testClear(h, array);
        Asserts.assertTrue(h.first == null && array[0] == null);
        try {
            testArray(array, 1);
            throw new AssertionError("missing range check");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "testArray");
        }
        try {
            testArray(array, 0);
            throw new AssertionError("missing element null check");
        } catch (NullPointerException expected) {
            Asserts.assertEquals(expected.getStackTrace()[0].getMethodName(), "testArray");
        }
        Method localIdentity = TestOopRepresentations.class.getDeclaredMethod("testLocalIdentity", Box.class);
        Method localAfterCall = TestOopRepresentations.class.getDeclaredMethod("testLocalIdentityAfterCall", Box.class);
        Method stackIdentity = TestOopRepresentations.class.getDeclaredMethod("testStackIdentity", Box.class);
        Method walkNarrow = TestOopRepresentations.class.getDeclaredMethod("testWalkNarrowSlot");
        Method walkWide = TestOopRepresentations.class.getDeclaredMethod("testWalkWideSlot");
        Method walkPolled = TestOopRepresentations.class.getDeclaredMethod("testWalkPolled");
        for (int i = 0; i < 300; i++) {
            entry[0] = list(4);
            int expected = walkSum(entry[0]);
            Asserts.assertEquals(testWalkNarrowSlot(), expected);
            Asserts.assertEquals(testWalkWideSlot(), expected);
            Asserts.assertEquals(testLocalIdentityAfterCall(h), h.first == h.second);
        }
        entry[0] = null;
        Asserts.assertEquals(testWalkNarrowSlot(), 0);
        Asserts.assertEquals(testWalkWideSlot(), 0);
        Shape localShape = TestOopRepresentations::testLocalIdentity;
        Shape localAfterCallShape = TestOopRepresentations::testLocalIdentityAfterCall;
        Shape stackShape = TestOopRepresentations::testStackIdentity;
        for (boolean deopt : new boolean[] {false, true}) {
            checkIdentityDeopt(localIdentity, localShape, deopt);
            checkIdentityDeopt(localAfterCall, localAfterCallShape, deopt);
            checkIdentityDeopt(stackIdentity, stackShape, deopt);
        }
        for (boolean deopt : new boolean[] {false, true}) {
            checkWalk(walkNarrow, deopt);
            checkWalk(walkWide, deopt);
        }
        checkPolledWalk(walkPolled);
        if (Boolean.getBoolean("checkNarrowScope")) {
            // The left operand of == waits on the expression stack of the
            // callee; references that are only compared after a call keep
            // their narrow locals.
            assertSlot(stackIdentity, "identityCheckpoint", true, 0, true);
            assertSlot(localAfterCall, "emptyCheckpoint", false, 1, true);
            assertSlot(localAfterCall, "emptyCheckpoint", false, 2, true);
            // Arguments of the call are decoded for the wide ABI, and their
            // slots keep that form.
            assertSlot(localIdentity, "identityCheckpoint", false, 1, false);
            assertSlot(localIdentity, "identityCheckpoint", false, 2, false);
            // The walk variable is merged and compared in the narrow form.
            // Its decode follows the tests of the inputs, so it needs no
            // null-safe form. The next node crosses the call as a narrow
            // root and slot; a loop variable read after the call stays wide.
            String walk = CheckLoopShape.ordinaryRoot(walkNarrow);
            Asserts.assertTrue(walk.contains("phi ptr addrspace(3)"), "narrow loop variable");
            Asserts.assertTrue(loopTest.matcher(walk).find(), "narrow loop test");
            Asserts.assertTrue(!walk.contains("select"), "no null-safe decode in the walk");
            assertSlot(walkNarrow, "walkCheckpoint", false, 2, true);
            assertSlot(walkWide, "walkCheckpoint", false, 1, false);
            // The polled walk merges and tests its loop variable in the
            // narrow form, whether the poll lies in the loop or behind a
            // strip-mined one. At the poll the loop variable is a narrow
            // root and a narrow local.
            String polled = CheckLoopShape.ordinaryRoot(walkPolled);
            Asserts.assertTrue(polled.contains("phi ptr addrspace(3)"), "narrow polled loop variable");
            Asserts.assertTrue(loopTest.matcher(polled).find(), "narrow polled loop test");
            Asserts.assertTrue(!polled.contains("select"), "no null-safe decode in the polled walk");
            Asserts.assertEquals(polled.contains("batch.tick"), Boolean.getBoolean("stripMined"),
                    "loop form of the polled walk");
            // The poll of the walk is the statepoint that keeps a root.
            String poll = "[ \"gc-live\"(";
            Asserts.assertTrue(deoptState(walkPolled, poll).contains("i64 " + encoding(false, 1, 16) + ", ptr addrspace(3) "),
                    "narrow polled loop slot");
        }
        Asserts.assertTrue(testLocked(h) == null);
        Box fresh = new Box();
        h.first = fresh;
        long before = WB.getObjectAddress(fresh);
        collect = true;
        Asserts.assertTrue(testLocked(h) == fresh);
        Asserts.assertTrue(!Thread.holdsLock(fresh));
        Asserts.assertEquals(recovered, 1);
        Asserts.assertTrue(WB.getObjectAddress(fresh) != before, "live reference moved");
        Asserts.assertFalse(WB.isMethodCompiled(lockedMethod), "activation deoptimized");
    }
}
