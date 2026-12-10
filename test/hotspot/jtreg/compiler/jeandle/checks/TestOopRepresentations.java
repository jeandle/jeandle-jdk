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
 * @requires vm.gc.Serial & vm.bits == "64"
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox compiler.jeandle.checks.CheckLoopShape
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:-UseCompressedOops
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:+JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=1g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=8g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:+JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=64g
 *      compiler.jeandle.checks.TestOopRepresentations
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:CompileThreshold=1000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestOopRepresentations::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestOopRepresentations::identityCheckpoint
 *      -Xms32m -Xmx128m -XX:+UseSerialGC -Xlog:gc+heap+coops=debug
 *      -XX:-JeandleDoPEA -XX:+UseCompressedOops -XX:HeapBaseMinAddress=67g
 *      -XX:+JeandleDumpIR -DcheckNarrowScope=true
 *      compiler.jeandle.checks.TestOopRepresentations
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestOopRepresentations {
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

    static void checkIdentityDeopt(Method method, boolean stack, boolean deopt) {
        deoptIdentity = deopt;
        for (int shape = 0; shape < 4; shape++) {
            WB.enqueueMethodForCompilation(method, 4);
            Asserts.assertTrue(WB.isMethodCompiled(method), method.toString());
            Box holder = new Box();
            Box fresh = new Box();
            holder.first = shape == 2 ? null : fresh;
            holder.second = shape == 0 ? fresh : shape == 3 ? null : new Box();
            boolean expected = holder.first == holder.second;
            long address = WB.getObjectAddress(fresh);
            identityMethod = method;
            boolean actual = stack ? testStackIdentity(holder) : testLocalIdentity(holder);
            identityMethod = null;
            Asserts.assertEquals(actual, expected);
            Asserts.assertTrue(WB.getObjectAddress(fresh) != address, "young object moved");
            Asserts.assertEquals(WB.isMethodCompiled(method), !deopt, method.toString());
        }
    }

    static void assertNarrowSlot(Method method, boolean stack, int index) throws Exception {
        String call = CheckLoopShape.ordinaryRoot(method).lines()
                .filter(line -> line.contains("gc.statepoint") && line.contains("_identityCheckpoint("))
                .findFirst().orElseThrow();
        // DeoptValueEncoding stores the slot index, the local/stack tag and
        // the HotSpot basic type. A narrow GC marker has a different tag.
        long encoding = ((long) index << 32) | ((stack ? 1L : 0L) << 16) | 16L;
        Asserts.assertTrue(call.substring(call.indexOf("\"deopt\"("))
                .contains("i64 " + encoding + ", ptr addrspace(3) "), call);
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
        Method stackIdentity = TestOopRepresentations.class.getDeclaredMethod("testStackIdentity", Box.class);
        for (boolean deopt : new boolean[] {false, true}) {
            checkIdentityDeopt(localIdentity, false, deopt);
            checkIdentityDeopt(stackIdentity, true, deopt);
        }
        if (Boolean.getBoolean("checkNarrowScope")) {
            assertNarrowSlot(localIdentity, false, 1);
            assertNarrowSlot(localIdentity, false, 2);
            assertNarrowSlot(stackIdentity, true, 0);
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
