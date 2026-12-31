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
 * accompanied this work).
 * If not, write to the Free Software Foundation, Inc.,
 * 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 */

/*
 * @test
 * @summary A deopt while a thread waits in the monitorenter slow path unpacks the state of the enter bytecode
 *          and of the synchronized method entry, under each locking mode
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver compiler.jeandle.Monitor.TestDeoptWhileBlockedInMonitorenter
 * @run driver compiler.jeandle.Monitor.TestDeoptWhileBlockedInMonitorenter lightweight
 * @run driver compiler.jeandle.Monitor.TestDeoptWhileBlockedInMonitorenter monitor
 */
package compiler.jeandle.Monitor;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import compiler.jeandle.fileCheck.FileCheck;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestDeoptWhileBlockedInMonitorenter {

    static final Object LOCK = new Object();
    static final Object OUTER = new Object();
    static final Object INNER = new Object();
    static final TestDeoptWhileBlockedInMonitorenter TARGET = new TestDeoptWhileBlockedInMonitorenter();
    static volatile boolean hold = true;
    static volatile int sink;

    private int field = 3;

    static int blocker() {
        int s = 0;
        for (int i = 0; i < 5; i++) {
            synchronized (LOCK) {
                s += i;
            }
        }
        return s;
    }

    static int nested() {
        synchronized (OUTER) {
            synchronized (INNER) {
                return 1;
            }
        }
    }

    // No bytecode uses the receiver, so the entry state does not name it.
    synchronized int syncMethod(int x) {
        return x + 1;
    }

    // The entry state names the receiver, which is also the monitor.
    synchronized int syncReceiver(int x) {
        return x + field;
    }

    static synchronized int syncStatic(int x) {
        return x + 2;
    }

    // Waits until the thread reports the state. The holder alternates between
    // sleeping and reading the flag, so one sample decides and the assertion
    // reports that sample.
    private static void waitFor(Thread thread, Thread.State expected) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        Thread.State state = thread.getState();
        while (state != expected && System.currentTimeMillis() < deadline) {
            Asserts.assertTrue(thread.isAlive(), thread.getName() + " is alive");
            Thread.sleep(10);
            state = thread.getState();
        }
        Asserts.assertEquals(state, expected, "state of " + thread.getName());
    }

    // Compiles the target, holds each monitor in its own thread, runs the call
    // in another thread until it waits for the last of them inside the
    // compiled target, collects and deoptimizes everything, and lets the
    // threads finish. The worker takes each monitor again afterwards: a fast
    // lock that the deopt left behind trips the lock stack check of a debug
    // build.
    private static void deoptWhileBlocked(Method target, int expected, Runnable call, Object[] taken,
                                          Object... held) throws Exception {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.enqueueMethodForCompilation(target, 4), target.getName() + " compiled");
        Asserts.assertTrue(wb.isMethodCompiled(target), target.getName() + " entry installed");

        hold = true;
        Thread[] holders = new Thread[held.length];
        for (int i = 0; i < held.length; i++) {
            final Object monitor = held[i];
            holders[i] = new Thread(() -> {
                synchronized (monitor) {
                    while (hold) {
                        try {
                            Thread.sleep(5);
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                }
            }, "holder-" + i);
            holders[i].start();
            waitFor(holders[i], Thread.State.TIMED_WAITING);
        }

        final Throwable[] failure = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                call.run();
                for (Object monitor : taken) {
                    synchronized (monitor) { }
                }
            } catch (Throwable t) {
                failure[0] = t;
            }
        }, "worker");
        worker.start();
        waitFor(worker, Thread.State.BLOCKED);
        Asserts.assertTrue(wb.isMethodCompiled(target), "the worker waits in the compiled " + target.getName());

        // The compiled frame is on the stack while the worker waits in the slow path.
        wb.fullGC();
        wb.deoptimizeAll();
        hold = false;
        for (Thread holder : holders) {
            holder.join(10_000);
            Asserts.assertFalse(holder.isAlive(), "holder finished");
        }
        worker.join(10_000);
        Asserts.assertFalse(worker.isAlive(), "worker finished after the deopt");
        Asserts.assertNull(failure[0], "the worker finished without an exception: " + failure[0]);
        Asserts.assertFalse(wb.isMethodCompiled(target), "the deopt removed the compiled " + target.getName());
        Asserts.assertEquals(sink, expected, target.getName() + " completes after the deopt");
    }

    private static void assertReleased(Object... monitors) throws Exception {
        for (Object monitor : monitors) {
            Thread reenter = new Thread(() -> {
                synchronized (monitor) { }
            }, "reenter");
            reenter.start();
            reenter.join(10_000);
            Asserts.assertFalse(reenter.isAlive(), "monitor released");
        }
    }

    // The monitorenter JavaOp of the locking mode the child runs in.
    private static String enterOp;

    private static String enter() {
        return "call hotspotcc void @jeandle\\.monitorenter_with_" + enterOp
                + "\\(ptr addrspace\\(1\\) (%\\S+), ptr (%\\S+)\\) ";
    }

    // A monitorenter bytecode resumes after itself.
    private static final String AFTER_ENTER = "\\[ \"deopt\"\\(i64 0, i32 (\\d+), i32 \\3, ";

    // A synchronized method entry restarts the method at its first bytecode.
    private static final String AT_ENTRY = "\\[ \"deopt\"\\(i64 1, i32 0, i32 0, ";

    // A held monitor: its owner and its lock record.
    private static final String HELD = "i64 196620, ptr addrspace\\(1\\) ";

    private static final String ORIG_PC = "i64 327695, ptr %\\S+\\) \\]";

    private static FileCheck function(Path dir, Method method) throws Exception {
        FileCheck check = new FileCheck(dir.toString(), method, false);
        check.selectFunction("@\".*" + method.getName() + "\\([^\\\"]*\\)I\\.\\d+\\.root\"");
        return check;
    }

    // Each monitorenter call describes the state its slow path resumes from.
    private static void checkIr(Path dir) throws Exception {
        Class<?> test = TestDeoptWhileBlockedInMonitorenter.class;
        Method blocker = test.getDeclaredMethod("blocker");
        Method nested = test.getDeclaredMethod("nested");
        Method syncMethod = test.getDeclaredMethod("syncMethod", int.class);
        Method syncReceiver = test.getDeclaredMethod("syncReceiver", int.class);
        Method syncStatic = test.getDeclaredMethod("syncStatic", int.class);

        // The entered monitor is the only one the bytecode holds.
        FileCheck block = function(dir, blocker);
        block.checkPattern(enter() + AFTER_ENTER + ".*" + HELD + "\\1, ptr \\2, " + ORIG_PC);
        block.checkNotPattern("monitorexit_with_\\w+.*\"deopt\"");

        // The second enter holds the monitor of the first one already.
        FileCheck nest = function(dir, nested);
        String first = enter() + AFTER_ENTER + ".*" + HELD + "\\1, ptr \\2, " + ORIG_PC;
        Matcher outer = nest.checkPatternAndMatch(first);
        nest.checkPattern(enter() + AFTER_ENTER + ".*" + HELD + outer.group(1) + ", ptr " + outer.group(2) + ", "
                + HELD + "\\1, ptr \\2, " + ORIG_PC);

        // A dead local is illegal (99) and holds the empty slot.
        FileCheck sync = function(dir, syncMethod);
        sync.checkPattern(enter() + AT_ENTRY + "i64 99, i32 0, " + ".*" + HELD + "\\1, ptr \\2, " + ORIG_PC);

        // The receiver is the first local of the entry state.
        FileCheck receiver = function(dir, syncReceiver);
        receiver.checkPattern(enter() + AT_ENTRY + "i64 \\d+, ptr addrspace\\(1\\) \\1, .*" + HELD + "\\1, ptr \\2, " + ORIG_PC);

        FileCheck statik = function(dir, syncStatic);
        statik.checkPattern(enter() + AT_ENTRY + ".*" + HELD + "\\1, ptr \\2, " + ORIG_PC);

        // The lowering moves each bundle to the slow call, which becomes a statepoint.
        String slow = "SharedRuntime_complete_monitor_locking_C[,)].*\\[ \"deopt\"\\(";
        new FileCheck(dir.toString(), blocker, true).checkPatternAnywhere(slow + "i64 0, i32 ");
        FileCheck nestOptimized = new FileCheck(dir.toString(), nested, true);
        nestOptimized.checkPatternAnywhere(slow + "i64 0, i32 ");
        nestOptimized.checkPatternAnywhere(slow + "i64 0, i32 .*" + HELD + "%\\S+, ptr %\\S+, " + HELD);
        new FileCheck(dir.toString(), syncMethod, true).checkPatternAnywhere(slow + "i64 1, i32 0, i32 0, ");
        new FileCheck(dir.toString(), syncReceiver, true).checkPatternAnywhere(slow + "i64 1, i32 0, i32 0, ");
        new FileCheck(dir.toString(), syncStatic, true).checkPatternAnywhere(slow + "i64 1, i32 0, i32 0, ");
    }

    // The trace names the nmethod of the target and the bytecode its frame was
    // unpacked at. The scenario deoptimizes the target exactly once.
    private static void assertUnpacked(String trace, String method, int bci) {
        String test = TestDeoptWhileBlockedInMonitorenter.class.getName().replace(".", "\\.");
        Pattern unpacked = Pattern.compile(
                "nmethod\\d+\\s+\\d+\\s+\\S*\\s+" + test + "::" + method + " \\(\\d+ bytes\\)\\R"
                + "\\s+Virtual frames \\(innermost/newest first\\):\\R"
                + "\\s+VFrame 0 \\(0x[0-9a-f]+\\) - " + test + "\\." + method + "\\([^)]*\\)\\S* - \\w+ @ bci=" + bci + "\\b");
        int count = 0;
        Matcher matcher = unpacked.matcher(trace);
        while (matcher.find()) {
            count++;
        }
        Asserts.assertEquals(count, 1, "deoptimized frames of " + method + " at bci " + bci + ":\n" + trace);
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || !args[0].equals("child")) {
            Path dir = Files.createTempDirectory(Path.of("."), "monitor-deopt-");
            String name = TestDeoptWhileBlockedInMonitorenter.class.getName();
            // Each locking mode compiles the enter to its own JavaOp.
            String[] mode = switch (args.length == 0 ? "legacy" : args[0]) {
                case "lightweight" -> new String[] {"-XX:LockingMode=2", "lightweight_lock"};
                case "monitor" -> new String[] {"-XX:LockingMode=0", "monitor_lock"};
                default -> new String[] {"-XX:LockingMode=1", "thin_lock"};
            };
            var child = ProcessTools.createTestJavaProcessBuilder(
                    "-Xbootclasspath/a:" + Path.of(".").toAbsolutePath(),
                    "-XX:+UnlockDiagnosticVMOptions", "-XX:+UnlockExperimentalVMOptions", "-XX:+WhiteBoxAPI",
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                    "-XX:CompileCommand=compileonly," + name + "::*",
                    mode[0], "-XX:+JeandleDumpIR", "-XX:+TraceDeoptimization",
                    name, "child", mode[1]);
            var output = ProcessTools.executeProcess(child.directory(dir.toFile()));
            output.shouldHaveExitValue(0);
            output.shouldContain("MONITOR_DEOPT_EXECUTED");
            // Each scenario unpacked the frame of its compiled target where the
            // worker waited: at the enter bytecode, or at the first bytecode of
            // the method entry.
            String trace = output.getOutput();
            assertUnpacked(trace, "blocker", 14);
            assertUnpacked(trace, "nested", 11);
            assertUnpacked(trace, "syncMethod", 0);
            assertUnpacked(trace, "syncReceiver", 0);
            assertUnpacked(trace, "syncStatic", 0);
            return;
        }

        enterOp = args[1];

        Class<?> test = TestDeoptWhileBlockedInMonitorenter.class;
        Method blocker = test.getDeclaredMethod("blocker");
        deoptWhileBlocked(blocker, 10, () -> sink = blocker(), new Object[] {LOCK}, LOCK);
        assertReleased(LOCK);

        Method syncMethod = test.getDeclaredMethod("syncMethod", int.class);
        deoptWhileBlocked(syncMethod, 42, () -> sink = TARGET.syncMethod(41), new Object[] {TARGET}, TARGET);
        assertReleased(TARGET);

        Method syncReceiver = test.getDeclaredMethod("syncReceiver", int.class);
        deoptWhileBlocked(syncReceiver, 7, () -> sink = TARGET.syncReceiver(4), new Object[] {TARGET}, TARGET);
        assertReleased(TARGET);

        Method syncStatic = test.getDeclaredMethod("syncStatic", int.class);
        deoptWhileBlocked(syncStatic, 43, () -> sink = syncStatic(41), new Object[] {test}, test);
        assertReleased(test);

        // Only the inner monitor is held: the worker takes the outer one and
        // waits at the second enter.
        Method nested = test.getDeclaredMethod("nested");
        deoptWhileBlocked(nested, 1, () -> sink = nested(), new Object[] {OUTER, INNER}, INNER);
        assertReleased(OUTER, INNER);

        checkIr(Path.of(System.getProperty("user.dir")));
        System.out.println("MONITOR_DEOPT_EXECUTED");
    }
}
