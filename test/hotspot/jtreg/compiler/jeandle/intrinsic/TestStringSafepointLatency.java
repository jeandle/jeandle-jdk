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
import java.util.regex.Pattern;

import jdk.test.lib.Utils;
import jdk.test.lib.process.ProcessTools;

/**
 * The substring-search kernel is a leaf routine without safepoint polls, so
 * the duration of one search call bounds its contribution to time-to-safepoint
 * (the caller's loop polls between calls). Repetitive text initially matches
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
    private static final long MAX_REACH_MS = 500;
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
        var command = new ArrayList<>(List.of("-Xbatch", "-Xcomp",
                "-XX:-TieredCompilation", "-XX:-BackgroundCompilation", "-XX:+UseJeandleCompiler",
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                "-Xlog:jeandle=debug,safepoint=info", "-Xmx64m", "-XX:+UseSerialGC",
                "-XX:-DisableExplicitGC",
                "-XX:CompileCommand=inline,java.lang.String::indexOf",
                "-XX:CompileCommand=compileonly," + TestStringSafepointLatency.class.getName() + "::search"));
        command.add(TestStringSafepointLatency.class.getName());
        command.add("child");
        var output = ProcessTools.executeTestJava(command.toArray(String[]::new));
        output.shouldHaveExitValue(0).shouldContain("String safepoint latency PASSED");
        output.shouldMatch("StringLatin1[.]indexOf.*is parsed as intrinsic");
        var samples = Pattern.compile("Safepoint \"GenCollectFull\".*Reaching safepoint: ([0-9]+) ns")
                .matcher(output.getOutput());
        int count = 0;
        long maxReach = 0;
        while (samples.find()) {
            count++;
            maxReach = Math.max(maxReach, Long.parseLong(samples.group(1)));
        }
        System.out.println("Full GC probes = " + count + ", worst time to safepoint = " + maxReach + " ns");
        if (count < 2 * GC_PROBES || maxReach > Utils.adjustTimeout(MAX_REACH_MS) * 1_000_000L) {
            throw new AssertionError("Unexpected full GC samples or excessive time to safepoint");
        }
        String xml = Files.readString(log);
        var method = Pattern.compile("<nmethod .*compile_id='([0-9]+)'.*compiler='jeandle'.*method='"
                + Pattern.quote(TestStringSafepointLatency.class.getName()) + " search ").matcher(xml);
        if (!method.find()) {
            throw new AssertionError("Missing Jeandle compilation of the search root");
        }
        String id = "compile_id='" + method.group(1) + "'";
        if (xml.lines().anyMatch(line -> line.startsWith("<make_not_entrant ") && line.contains(id))) {
            throw new AssertionError("Search nmethod invalidated during measurement");
        }
    }

    private static void runChild() throws Exception {
        String source = "a".repeat(SOURCE_CHARS);
        String needle = "a".repeat(NEEDLE_CHARS / 2) + "b" + "a".repeat(NEEDLE_CHARS - NEEDLE_CHARS / 2 - 1);
        exercise(source, needle);
        String block = "a".repeat(4095) + "b";
        exercise(block.repeat(1024), "a".repeat(8192));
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
        Thread worker = new Thread(() -> {
            while (running) {
                sink += search(source, needle);
            }
        });
        worker.start();
        long worstGc = 0;
        try {
            for (int i = 0; i < GC_PROBES; i++) {
                int previous = sink;
                if (!Utils.waitForCondition(() -> previous != sink, Utils.adjustTimeout(5000), 1)) {
                    throw new AssertionError("search worker made no progress");
                }
                long begin = System.nanoTime();
                System.gc();
                worstGc = Math.max(worstGc, System.nanoTime() - begin);
                int resumed = sink;
                if (!Utils.waitForCondition(() -> resumed != sink, Utils.adjustTimeout(5000), 1)) {
                    throw new AssertionError("search worker did not resume after GC");
                }
            }
        } finally {
            running = false;
            worker.join();
        }
        long searchMs = (worstSearch + 500_000) / 1_000_000;
        long gcMs = (worstGc + 500_000) / 1_000_000;
        System.out.println("worst adversarial search: " + searchMs + " ms");
        System.out.println("worst full GC while searching: " + gcMs + " ms");
        System.out.println("sink: " + sink);
        if (searchMs > Utils.adjustTimeout(MAX_SEARCH_MS)) {
            throw new AssertionError("single adversarial search took " + searchMs + " ms");
        }
    }

    public static int search(String source, String target) {
        return source.indexOf(target, 0);
    }
}
