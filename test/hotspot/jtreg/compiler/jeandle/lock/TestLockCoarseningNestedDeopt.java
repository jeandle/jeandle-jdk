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
 */

/*
 * @test
 * @summary Deoptimization inside a coarsened nested reentrant region must
 *          restore the interpreter-visible monitor recursion depth
 * @library /test/lib
 * @build compiler.jeandle.lock.LockCoarseningTestUtils jdk.test.lib.Asserts
 * @run driver compiler.jeandle.lock.TestLockCoarseningNestedDeopt
 */

package compiler.jeandle.lock;

import java.nio.file.Path;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;

public class TestLockCoarseningNestedDeopt {
    private static volatile int sink;

    private final int value;

    private TestLockCoarseningNestedDeopt(int value) {
        this.value = value;
    }

    private synchronized int nestedInner(Object object) {
        return value + ((String) object).length();
    }

    // The inner synchronized call is inlined into the outer region.  A later
    // call with an Integer reaches the inlined cast while both the real outer
    // acquisition and the coarsened inner acquisition are live.  At that
    // deopt point the inner monitor must remain an eliminated recursive record
    // so the VM replays one enter and restores the correct recursion depth.
    private int nestedDeopt(Object object) {
        int result = value << 1;
        synchronized (this) {
            result += value;
            result += nestedInner(object);
        }
        return result;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0 && args[0].equals("child")) {
            runChild();
            return;
        }

        for (int lockingMode : new int[] {0, 1, 2}) {
            Path dumpDirectory = LockCoarseningTestUtils.createDumpDirectory();
            OutputAnalyzer output = LockCoarseningTestUtils.runChildWithDump(
                    TestLockCoarseningNestedDeopt.class, "nestedDeopt",
                    lockingMode, dumpDirectory, "nestedInner");
            output.shouldHaveExitValue(0);

            // The outer BasicLock stays real.  The inner BasicLock has no
            // runtime lock operation left, but its alloca must survive because
            // the deopt bundle keeps an index=2 eliminated record naming it.
            Path dump = LockCoarseningTestUtils.findOptimizedDump(
                    dumpDirectory, TestLockCoarseningNestedDeopt.class,
                    "nestedDeopt");
            String ir = LockCoarseningTestUtils.read(dump);
            Asserts.assertEquals(
                    LockCoarseningTestUtils.countBasicLockSlots(ir), 2L,
                    "expected retained and deopt-only BasicLock slots in "
                            + dump);
            Asserts.assertTrue(ir.contains("i64 8590131212"),
                    "expected an index=2 eliminated monitor record in " + dump);
        }
    }

    private static void runChild() {
        TestLockCoarseningNestedDeopt test =
                new TestLockCoarseningNestedDeopt(41);
        String warm = "0123456789";
        int result = 0;
        for (int i = 0; i < LockCoarseningTestUtils.ITERATIONS; i++) {
            result = test.nestedDeopt(warm);
        }
        sink = result;
        Asserts.assertEquals(result, 174,
                "incorrect result after warmed nested deopt call");

        boolean deoptimized = false;
        try {
            test.nestedDeopt(Integer.valueOf(7));
        } catch (ClassCastException expected) {
            deoptimized = true;
        }
        Asserts.assertTrue(deoptimized,
                "expected the inlined cast to deoptimize and throw");
        Asserts.assertFalse(Thread.holdsLock(test),
                "retained monitor leaked after nested deoptimization");

        // Logically re-enter the outer monitor after the deopt.  A corrupted
        // recursion count in the interpreter frame would make this exit report
        // an unbalanced monitor or leave the monitor held.
        synchronized (test) {
            Asserts.assertTrue(Thread.holdsLock(test),
                    "monitor was not reacquired after nested deoptimization");
        }
        Asserts.assertFalse(Thread.holdsLock(test),
                "monitor remained held after the recovery critical section");

        Asserts.assertEquals(test.nestedDeopt(warm), 174,
                "lock state was corrupted after nested deoptimization");
    }
}
