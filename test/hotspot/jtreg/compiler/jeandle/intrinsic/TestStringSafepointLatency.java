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
 * @summary A Jeandle-compiled adversarial substring search keeps time-to-safepoint bounded
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm/timeout=300 compiler.jeandle.intrinsic.TestStringSafepointLatency
 */
package compiler.jeandle.intrinsic;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.code.NMethod;

/**
 * The search template polls during scanning and candidate confirmation.
 * The native Two-Way fallback yields to the caller between bounded steps.
 * Repetitive text initially matches
 * the fixed filter characters and differs in the middle of the needle.
 * The reverse family uses a uniform needle and inserts mismatches at
 * periodic source positions. Repeated failed confirmations
 * must reach the linear search fallback. These latency checks guard against
 * gross search and GC pause regressions; the native tests separately count
 * code-unit reads to test the algorithm's work bound.
 */
public class TestStringSafepointLatency {
    // Generous upper bounds; measured values are printed for inspection and
    // must stay far below these limits.
    private static final long MAX_SEARCH_MS = 500;
    private static final long MAX_GC_MS = 500;
    private static final int SOURCE_CHARS = 1 << 20;
    private static final int NEEDLE_CHARS = 256;
    private static final int GC_PROBES = 10;

    private static volatile boolean running = true;
    private static volatile int sink;
    private static volatile long completed;
    private static int overlaps;

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            runChild();
            if (overlaps == 0) throw new AssertionError("No search spanned a full GC");
            System.out.println("String safepoint latency PASSED");
            return;
        }
        var command = new ArrayList<>(List.of("-Xmixed", "-Xbatch", "-Xcomp",
                "-XX:-TieredCompilation", "-XX:-BackgroundCompilation", "-XX:+UseJeandleCompiler",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                "-Xlog:jeandle=debug,safepoint=info", "-Xmx64m", "-XX:+UseSerialGC", "-XX:-DisableExplicitGC",
                "-XX:CompileCommand=inline,java.lang.String::indexOf",
                "-XX:CompileCommand=compileonly," + TestStringSafepointLatency.class.getName() + "::search"));
        command.add(TestStringSafepointLatency.class.getName());
        command.add("child");
        var output = ProcessTools.executeTestJava(command.toArray(String[]::new));
        output.shouldHaveExitValue(0).shouldContain("String safepoint latency PASSED");
        output.shouldContain("StringLatin1.indexOf").shouldContain("is parsed as intrinsic");
        var events = Pattern.compile("Safepoint \"GenCollectFull\".*Reaching safepoint: (\\d+) ns,"
                + ".*At safepoint: (\\d+) ns").matcher(output.getStdout());
        long worstReach = 0;
        long worstPause = 0;
        int count = 0;
        while (events.find()) {
            count++;
            worstReach = Math.max(worstReach, Long.parseLong(events.group(1)));
            worstPause = Math.max(worstPause, Long.parseLong(events.group(2)));
        }
        if (count < GC_PROBES) throw new AssertionError("Missing full GC safepoints");
        System.out.printf("%d full GCs, max reaching safepoint %d ns, max at safepoint %d ns%n",
                count, worstReach, worstPause);
    }

    private static int searchId() throws Exception {
        var method = TestStringSafepointLatency.class.getMethod("search", String.class, String.class);
        NMethod code = NMethod.get(method, false);
        if (code == null || !"jeandle".equalsIgnoreCase(code.compiler)) {
            throw new AssertionError("No installed Jeandle search nmethod");
        }
        return code.compile_id;
    }

    private static boolean inSearch(Thread worker) {
        for (var frame : worker.getStackTrace()) {
            if (frame.getClassName().equals(TestStringSafepointLatency.class.getName())
                    && frame.getMethodName().equals("search")) return true;
        }
        return false;
    }

    private static long collections() {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(bean -> bean.getCollectionCount()).sum();
    }

    private static void runChild() throws Exception {
        // Resolve both UTF16 search helpers before -Xcomp compiles the caller.
        if ("\u1261a".indexOf("\u1261", 0) != 0 || "\u1261a".indexOf("a", 0) != 1) {
            throw new AssertionError("UTF16 search setup failed");
        }
        String source = "a".repeat(SOURCE_CHARS);
        String needle = "a".repeat(NEEDLE_CHARS / 2) + "b" + "a".repeat(NEEDLE_CHARS - NEEDLE_CHARS / 2 - 1);
        exercise(source, needle);
        String block = "a".repeat(4095) + "b";
        exercise(block.repeat(1024), "a".repeat(8192));
        // All 513 candidates share a late mismatch. Even the first failed
        // comparison consumes a full needle of work for equal encodings.
        for (String unit : List.of("a", "\u1261")) {
            exercise(unit.repeat(SOURCE_CHARS - 1) + "b" + unit.repeat(512), unit.repeat(SOURCE_CHARS));
        }
        exercise("a".repeat(32767) + "\u1261" + "a".repeat(512), "a".repeat(32768));
    }

    private static void exercise(String source, String needle) throws Exception {
        running = true;
        for (int i = 0; i < 5; i++) {
            sink += search(source, needle);
        }
        if (search(source, needle) != -1) {
            throw new AssertionError("adversarial fixture must not match");
        }
        int id = searchId();
        long worstSearch = 0;
        for (int i = 0; i < 5; i++) {
            long begin = System.nanoTime();
            sink += search(source, needle);
            worstSearch = Math.max(worstSearch, System.nanoTime() - begin);
        }
        FutureTask<Void> searches = new FutureTask<>(() -> {
            do {
                if (search(source, needle) != -1) {
                    throw new AssertionError("unexpected match while collecting");
                }
                completed++;
            } while (running);
            return null;
        });
        Thread worker = new Thread(searches);
        long collectionsBefore = collections();
        int overlapsBefore = overlaps;
        worker.start();
        long worstGc = 0;
        try {
            for (int i = 0; i < GC_PROBES; i++) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                long before;
                do {
                    if (searches.isDone() || System.nanoTime() > deadline) {
                        throw new AssertionError("No active search frame");
                    }
                    before = completed;
                } while (!inSearch(worker));
                long begin = System.nanoTime();
                System.gc();
                worstGc = Math.max(worstGc, System.nanoTime() - begin);
                // A short search can finish between sampling and requesting GC.
                // Count only calls observed on both sides without returning.
                if (inSearch(worker) && completed == before) overlaps++;
                Thread.sleep(50);
            }
        } finally {
            running = false;
            worker.join();
        }
        searches.get();
        if (searchId() != id) throw new AssertionError("Search changed compilation during GC probes");
        long delta = collections() - collectionsBefore;
        if (delta < GC_PROBES) throw new AssertionError("Only " + delta + " collections");
        System.out.printf("Jeandle search id=%d collections=%d overlapping calls=%d%n",
                id, delta, overlaps - overlapsBefore);
        long searchMs = (worstSearch + 500_000) / 1_000_000;
        long gcMs = (worstGc + 500_000) / 1_000_000;
        System.out.println("worst adversarial search: " + searchMs + " ms");
        System.out.println("worst full GC while searching: " + gcMs + " ms");
        System.out.println("sink: " + sink);
        if (searchMs > MAX_SEARCH_MS) {
            throw new AssertionError("single adversarial search took " + searchMs + " ms");
        }
        if (gcMs > MAX_GC_MS) {
            throw new AssertionError("full GC while searching took " + gcMs + " ms");
        }
    }

    public static int search(String source, String target) {
        return source.indexOf(target, 0);
    }
}
