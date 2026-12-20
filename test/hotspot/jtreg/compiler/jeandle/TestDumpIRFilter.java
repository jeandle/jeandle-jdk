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
 *
 */

/*
 * @test
 * @summary Filter Jeandle IR dumps by the root Java method, independently of runtime stubs
 * @requires vm.flavor == "server"
 * @library /test/lib
 * @run driver/timeout=360 compiler.jeandle.TestDumpIRFilter
 */

package compiler.jeandle;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class TestDumpIRFilter {
    private static final String CLASS = Demo.class.getName();
    private static final String SCOPE = CLASS + "::";
    private static final String SLASH = CLASS.replace('.', '/') + ".";
    private static final String INT = "hot (I)I", LONG = "hot (J)J", COLD = "cold (I)I";
    private static final Set<String> HOT = Set.of(INT, LONG), ALL = Set.of(INT, LONG, COLD);
    private static final Pattern COMPILER_THREAD = Pattern.compile("<start_compile_thread name='(Jeandle CompilerThread[0-9]+)'");
    private static final Pattern JAVA_IR = Pattern.compile("; jeandle compile_id=(\\d+) entry_bci=-1 pid=\\d+");
    private static final Pattern DUMP_NAME = Pattern.compile("(.+)_(\\d+)(_optimized)?\\.ll");

    static class Demo {
        static int hot(int x) { return x + 3; }
        static long hot(long x) { return x - 4; }
        static int cold(int x) { return hot(x) * 2; }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            exercise();
            return;
        }
        runVM("flags", List.of("-XX:+PrintFlagsFinal", "-version"))
                .shouldMatch("(?m)^\\s*ccstr\\s+JeandleDumpIRFilter\\s+=\\s+\\{Jeandle product\\}\\s+\\{default\\}");
        if (Platform.isDebugBuild()) {
            runVM("help", List.of("-XX:+PrintFlagsWithComments", "-version"))
                    .shouldMatch("(?m)JeandleDumpIRFilter[^\\n]*Java root method[^\\n]*HotSpot method pattern"
                            + "[^\\n]*does not itself enable IR dumping");
        }

        check(null, ALL);
        check("", ALL);
        check(SCOPE + "hot", HOT);
        check(SLASH + "hot", HOT);
        check(SLASH + "hot(I)I", Set.of(INT));
        check(SLASH + "hot(J)J", Set.of(LONG));
        check("compiler.jeandle.*::*", ALL);
        check(SCOPE + "ho*", HOT);
        check("*Demo*::*hot*", HOT);
        check("*::*", ALL);
        check(SCOPE + "HOT", Set.of());
        check("other.Demo::*", Set.of());
        check(SCOPE + "hot", false, false, null, Set.of());
        check(SCOPE + "ho*t", true, false, "Embedded * not allowed", Set.of());
        check(CLASS.replace('.', '/') + "::hot", true, false, "uses '/' together with '::'", Set.of());
        check(SCOPE, true, false, "Could not parse method pattern", Set.of());
        check(SCOPE + "hot extra", true, false, "Unrecognized trailing text", Set.of());

        // Compare the actual set of before/after stub dumps, not just a zero exit code.
        Set<String> stubs = check(null, true, true, null, ALL);
        Asserts.assertFalse(stubs.isEmpty(), "No runtime stub IR in the unfiltered control");
        Asserts.assertEQ(check(null, false, true, null, Set.of()), stubs);
        Asserts.assertEQ(check(SCOPE + "hot", true, true, null, HOT), stubs);
        Asserts.assertEQ(check(SCOPE + "ho*t", true, true, "Embedded * not allowed", Set.of()), stubs);
    }

    private static Path directory(String label) throws Exception {
        return Files.createTempDirectory(Path.of("."), "jeandle-dump-" + label + "-").toAbsolutePath();
    }

    private static OutputAnalyzer runVM(String label, List<String> args) throws Exception {
        return runVM(directory(label), args);
    }

    private static OutputAnalyzer runVM(Path dir, List<String> args) throws Exception {
        var pb = ProcessTools.createLimitedTestJavaProcessBuilder(args);
        return ProcessTools.executeProcess(pb.directory(dir.toFile())).shouldHaveExitValue(0);
    }

    private static void check(String filter, Set<String> expected) throws Exception {
        check(filter, true, false, null, expected);
    }

    private static Set<String> check(String filter, boolean dump, boolean stubs,
                                     String reason, Set<String> expected) throws Exception {
        Path dir = directory("run");
        Path log = dir.resolve("compilation.xml");
        var cmd = new ArrayList<>(List.of("-XX:+UnlockDiagnosticVMOptions", "-XX:+UseJeandleCompiler",
                "-XX:-TieredCompilation", "-Xbatch", "-XX:CompileThreshold=100", "-XX:CICompilerCount=2", "-XX:+JeandlePrintInlineTree",
                "-XX:-UseDynamicNumberOfCompilerThreads", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                "-XX:CompileCommand=quiet", "-XX:CompileCommand=compileonly," + SCOPE + "hot",
                "-XX:CompileCommand=compileonly," + SCOPE + "cold", "-XX:CompileCommand=inline," + SCOPE + "hot",
                "-XX:JeandleDumpDirectory=" + dir));
        if (dump) cmd.add("-XX:+JeandleDumpIR");
        if (stubs) cmd.add("-XX:+JeandleDumpRuntimeStubs");
        if (filter != null) cmd.add("-XX:JeandleDumpIRFilter=" + filter);
        cmd.add(TestDumpIRFilter.class.getName());
        cmd.add("child");
        var out = runVM(dir, cmd).shouldContain("observed 10 16 47");
        // Only the root should select the dump: the successful @bci edge proves
        // that cold really did inline hot (a rejected attempt is printed X@bci).
        String holder = Pattern.quote(CLASS.replace('.', '/'));
        out.shouldMatch("(?m)^Jeandle inline tree:\\R" + holder + "::cold\\R(?:`-|\\|-) @\\d+ " + holder + "::hot ");
        var warnings = out.getOutput().lines().filter(l -> l.contains("Invalid JeandleDumpIRFilter:")).toList();
        Asserts.assertEQ(warnings.size(), reason == null ? 0 : 1, "diagnostics: " + warnings);
        if (reason != null) Asserts.assertTrue(warnings.get(0).contains(reason), warnings.get(0));

        // The VM records the signature in its installation log; IR pairs carry that compile_id.
        // The dump filename alone cannot distinguish overloads.
        Map<String, String> installed = new HashMap<>();
        Set<String> workers = new HashSet<>();
        Map<String, String> workerById = new HashMap<>();
        try (var reader = Files.newBufferedReader(log)) {
            String worker = null;
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.startsWith("<compilation_log ") || line.startsWith("</compilation_log>")) {
                    worker = null;
                }
                var started = COMPILER_THREAD.matcher(line);
                if (started.find()) {
                    worker = started.group(1);
                    workers.add(worker);
                }
                if (worker != null && line.startsWith("<task compile_id='")) {
                    workerById.put(line.split("'", 3)[1], worker);
                }
                if (line.contains("<nmethod ") && line.contains("compiler='jeandle'") && !line.contains("compile_kind='osr'")) {
                    for (String method : ALL) {
                        if (line.contains("method='" + CLASS + " " + method + "'")) {
                            installed.put(line.split(" compile_id='", 2)[1].split("'", 2)[0], method);
                        }
                    }
                }
            }
        }
        Asserts.assertEQ(workers.size(), 2, "Expected two started Jeandle compiler threads in " + log);
        Asserts.assertEQ(new HashSet<>(installed.values()), ALL, "Missing installed Jeandle nmethod in " + log);
        // Report which worker actually handled each installed fixture. Requiring
        // both workers to win a task in every child would be scheduler-dependent.
        workerById.keySet().retainAll(installed.keySet());
        Asserts.assertEQ(workerById.keySet(), installed.keySet(), "Missing per-worker tasks in " + log);
        Set<String> before = new HashSet<>(), after = new HashSet<>();
        Set<String> stubBefore = new HashSet<>(), stubAfter = new HashSet<>();
        try (var files = Files.list(dir)) {
            for (Path path : files.filter(p -> p.toString().endsWith(".ll")).sorted().toList()) {
                String name = path.getFileName().toString();
                var file = DUMP_NAME.matcher(name);
                Asserts.assertTrue(file.matches(), "Unexpected IR filename: " + path);
                try (var reader = Files.newBufferedReader(path)) {
                    String line = reader.readLine();
                    var id = JAVA_IR.matcher(line);
                    if (id.matches()) {
                        String method = installed.get(id.group(1));
                        Asserts.assertNotNull(method, "No ordinary Jeandle nmethod for " + path + ": " + line);
                        String stem = CLASS.replace('.', '_') + "_" + method.split(" ")[0];
                        Asserts.assertEQ(file.group(1), stem, name);
                        (file.group(3) == null ? before : after).add(id.group(1));
                        System.out.println(path + " -> " + method + " [compile_id=" + id.group(1) + "]");
                    } else {
                        Asserts.assertTrue(stubs && line.startsWith("; ModuleID = '")
                                && !file.group(1).startsWith(CLASS.replace('.', '_')), "Unexpected IR: " + path);
                        (file.group(3) == null ? stubBefore : stubAfter).add(file.group(1));
                    }
                }
            }
        }
        Asserts.assertEQ(before, after, "Unpaired Java IR in " + dir);
        Set<String> expectedIds = new HashSet<>();
        installed.forEach((id, method) -> { if (expected.contains(method)) expectedIds.add(id); });
        Asserts.assertEQ(before, expectedIds, "filter=" + filter + ", directory=" + dir);
        Asserts.assertEQ(stubBefore, stubAfter, "Unpaired stub IR in " + dir);
        System.out.println("filter=" + filter + ", dir=" + dir + ", installed=" + installed + ", taskWorkers=" + workerById + ", stubs=" + stubBefore.size());
        return stubBefore;
    }

    private static void exercise() throws Exception {
        // Request distinct roots from two application threads with two compiler threads available.
        int[] results = new int[2];
        CountDownLatch start = new CountDownLatch(1);
        // Warm up through the interpreter: -Xcomp alone would leave the
        // cold -> hot call site unresolved and would not exercise inlining.
        Thread h = Thread.ofPlatform().start(() -> {
            await(start);
            for (int i = 0; i < 5_000; ++i) results[0] = Demo.hot(7);
        });
        Thread c = Thread.ofPlatform().start(() -> {
            await(start);
            for (int i = 0; i < 5_000; ++i) results[1] = Demo.cold(5);
        });
        start.countDown();
        h.join();
        c.join();
        // The existing dump filename does not contain the signature. Keep the two
        // overloads' compilation timestamps distinct, even on a fast machine.
        long millis = System.currentTimeMillis();
        while (System.currentTimeMillis() == millis) Thread.onSpinWait();
        long result = 0;
        for (int i = 0; i < 5_000; ++i) result = Demo.hot(51L);
        Asserts.assertEQ(results[0], 10);
        Asserts.assertEQ(results[1], 16);
        Asserts.assertEQ(result, 47L);
        System.out.printf("observed %d %d %d%n", results[0], results[1], result);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
