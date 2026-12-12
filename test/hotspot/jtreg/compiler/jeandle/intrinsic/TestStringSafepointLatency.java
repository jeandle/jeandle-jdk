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
 * @run main/othervm/timeout=300 compiler.jeandle.intrinsic.TestStringSafepointLatency
 */
package compiler.jeandle.intrinsic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;

import jdk.test.lib.process.ProcessTools;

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

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            runChild();
            System.out.println("String safepoint latency PASSED");
            return;
        }
        Path log = Files.createTempFile("string-safepoint-latency", ".xml");
        var command = new ArrayList<>(List.of("-Xmixed", "-Xbatch", "-Xcomp",
                "-XX:-TieredCompilation", "-XX:-BackgroundCompilation", "-XX:+UseJeandleCompiler",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                "-Xlog:jeandle=debug", "-Xmx64m", "-XX:+UseSerialGC",
                "-XX:CompileCommand=inline,java.lang.String::indexOf",
                "-XX:CompileCommand=compileonly," + TestStringSafepointLatency.class.getName() + "::search"));
        command.add(TestStringSafepointLatency.class.getName());
        command.add("child");
        var output = ProcessTools.executeTestJava(command.toArray(String[]::new));
        output.shouldHaveExitValue(0).shouldContain("String safepoint latency PASSED");
        output.shouldContain("StringLatin1.indexOf").shouldContain("is parsed as intrinsic");
        String xml = Files.readString(log);
        if (xml.lines().noneMatch(line -> line.contains("<nmethod")
                && line.contains("compiler='jeandle'")
                && line.contains(TestStringSafepointLatency.class.getName() + " search "))) {
            throw new AssertionError("Missing Jeandle compilation of the search root");
        }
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
            } while (running);
            return null;
        });
        Thread worker = new Thread(searches);
        worker.start();
        long worstGc = 0;
        try {
            for (int i = 0; i < GC_PROBES; i++) {
                long begin = System.nanoTime();
                System.gc();
                worstGc = Math.max(worstGc, System.nanoTime() - begin);
                Thread.sleep(50);
            }
        } finally {
            running = false;
            worker.join();
        }
        searches.get();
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
