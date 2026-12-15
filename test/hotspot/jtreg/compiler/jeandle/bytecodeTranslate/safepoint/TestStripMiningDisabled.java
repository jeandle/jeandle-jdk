/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without the implied warranty of MERCHANTABILITY or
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
 * @summary Verify Jeandle and C2 strip-mining flags are independent (structural IR checks)
 * @requires vm.gc.Serial & vm.gc.G1
 * @library /test/lib /
 * @build jdk.test.lib.Asserts compiler.jeandle.utils.IRDumpParser
 * @run driver TestStripMiningDisabled structural
 */
/*
 * @test
 * @summary Verify Jeandle and C2 strip-mining flags are independent via pass trace
 * @requires vm.debug & vm.gc.Serial & vm.gc.G1
 * @library /test/lib /
 * @build jdk.test.lib.Asserts compiler.jeandle.utils.IRDumpParser
 * @run driver TestStripMiningDisabled trace
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import compiler.jeandle.utils.IRDumpParser;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

/**
 * Checks Serial and G1 defaults and overrides in both directions. With a
 * zero budget a finite int counted loop needs no backedge poll, including
 * when its limit is Integer.MAX_VALUE. A runtime-bound long loop still
 * needs coverage. A positive Jeandle budget batches the long-running loop.
 */
public class TestStripMiningDisabled {

    private static final String CLASS = "TestStripMiningDisabled";
    private static final int N = 100000;
    private static final long NL = 100000L;
    private static final int SEED = 17;
    private static volatile int stopAt;

    private static final String STRUCTURAL_OPTIONS =
        "--print-before=safepoint-poll-elimination --print-after=safepoint-poll-elimination " +
        "--print-before=safepoint-strip-mining --print-after=safepoint-strip-mining " +
        "--print-after=jeandle-long-counted-loop --print-after=safepoint-loop-limit-versioning";
    private static final String TRACE_OPTIONS =
        "--debug-only=safepoint-poll-elimination,safepoint-strip-mining";

    private static final FlagVariant[] FLAG_VARIANTS = {
        new FlagVariant(false, "Serial default", "-XX:+UseSerialGC"),
        new FlagVariant(true, "G1 default", "-XX:+UseG1GC"),
        new FlagVariant(false, "Jeandle disabled, C2 enabled",
                        "-XX:+UseG1GC",
                        "-XX:JeandleLoopStripMiningIter=0",
                        "-XX:+UseCountedLoopSafepoints"),
        new FlagVariant(true, "Jeandle enabled, C2 disabled",
                        "-XX:+UseSerialGC",
                        "-XX:JeandleLoopStripMiningIter=1000",
                        "-XX:-UseCountedLoopSafepoints"),
    };

    private record FlagVariant(boolean jeandleEnabled, String description,
                               String... vmFlags) { }

    private static final List<String> INT_COUNTED = List.of(
        "countedIntRuntimeBound", "countedIntBelowExclusiveLimit",
        "countedIntAtExclusiveLimit", "fixedRecurrence", "arraySum");

    private static final String[] SCENARIOS = {
        "countedIntRuntimeBound", "countedIntBelowExclusiveLimit",
        "countedIntAtExclusiveLimit", "countedConst5000", "fixedRecurrence", "arraySum",
        "countedLongRuntimeBound", "runtimeInclusive", "wrappingStride",
        "shortCountdown", "largeStride", "nested", "dynamicNest", "notEqual"
    };

    // =========================================================================
    // Scenarios under test.
    // =========================================================================

    static int countedIntRuntimeBound(int n) {
        int s = 0;
        for (int i = 0; i < n; i++) {
            s = (s ^ i) * 107 + (s >>> 7);
        }
        return s;
    }

    static int countedIntBelowExclusiveLimit(boolean run, int seed) {
        int s = seed;
        if (run) {
            for (int i = 0; i < Integer.MAX_VALUE - 1; i++) {
                s = s * 31 + (i ^ seed);
            }
        }
        return s;
    }

    static int countedIntAtExclusiveLimit(boolean run, int seed) {
        int s = seed;
        if (run) {
            for (int i = 0; i < Integer.MAX_VALUE; i++) {
                s = s * 31 + (i ^ seed);
            }
        }
        return s;
    }

    static long arraySum(int[] values) {
        long sum = 0;
        for (int i = 0; i < values.length; i++) {
            sum += values[i];
        }
        return sum;
    }

    static int fixedRecurrence(int x) {
        for (int i = 0; i < 4096; i++) {
            x = (x ^ i) * 107 + (x >>> 7);
        }
        return x;
    }

    static int countedConst5000() {
        int s = 0;
        for (int i = 0; i < 5000; i++) s += i;
        return s;
    }

    static long countedLongRuntimeBound(long n) {
        long s = 0;
        for (long i = 0; i < n; i++) {
            s = (s ^ i) * 107 + (s >>> 7);
        }
        return s;
    }

    // The stop value lets the child exercise the wrap in a few iterations.
    static long shortCountdown(long n, long x) {
        for (long i = n & 65535; i > 0; --i) x = 31 * x + i;
        return x;
    }

    static long largeStride(long n, long x) {
        for (long i = 0; i < (n & 0x7fff_ffff_ffffL); i += 1L << 32) x = 31 * x + i;
        return x;
    }

    static int nested(int x) {
        for (int i = 0; i < 64; ++i)
            for (int j = 0; j < 64; ++j) x = (x * 31) ^ (i + j);
        return x;
    }

    static int dynamicNest(int n, int x) {
        for (int i = 0; i < n; ++i)
            for (int j = 0; j < n; ++j) x = (x * 31) ^ (i + j);
        return x;
    }

    static int notEqual(int start, int limit) {
        int x = 0;
        for (int i = start; i != limit; ++i) x = 31 * x + i;
        return x;
    }

    static int runtimeInclusive(int start, int limit) {
        int trips = 0;
        for (int i = start; i <= limit; i++) {
            if (i == stopAt) break;
            trips++;
        }
        return trips;
    }

    static int wrappingStride(int start) {
        int trips = 0;
        for (int i = start; i < Integer.MAX_VALUE; i += 2) {
            if (i == stopAt) break;
            trips++;
        }
        return trips;
    }

    // =========================================================================
    // Reference implementations (never Jeandle-compiled: not covered by the
    // child's compileonly commands).
    // =========================================================================

    static int refCountedIntRuntimeBound(int n) {
        int s = 0;
        for (int i = 0; i < n; i++) {
            s = (s ^ i) * 107 + (s >>> 7);
        }
        return s;
    }

    static int refCountedConst5000() {
        int s = 0;
        for (int i = 0; i < 5000; i++) s += i;
        return s;
    }

    static long refCountedLongRuntimeBound(long n) {
        long s = 0;
        for (long i = 0; i < n; i++) {
            s = (s ^ i) * 107 + (s >>> 7);
        }
        return s;
    }

    // =========================================================================
    // Driver / child dispatch.
    // =========================================================================

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("expected one mode argument");
        }
        switch (args[0]) {
            case "structural" -> runStructural();
            case "trace"      -> runTrace();
            case "child"      -> runChild();
            default -> throw new IllegalArgumentException("unknown mode: " + args[0]);
        }
    }

    private static void runChild() {
        System.out.println("RESULT countedIntRuntimeBound " + countedIntRuntimeBound(N));
        System.out.println("RESULT countedIntBelowExclusiveLimit " +
                           countedIntBelowExclusiveLimit(false, SEED));
        System.out.println("RESULT countedIntAtExclusiveLimit " +
                           countedIntAtExclusiveLimit(false, SEED));
        int[] values = new int[N];
        Arrays.fill(values, 3);
        System.out.println("RESULT arraySum " + arraySum(values));
        System.out.println("RESULT fixedRecurrence " + fixedRecurrence(SEED));
        System.out.println("RESULT countedConst5000 " + countedConst5000());
        System.out.println("RESULT countedLongRuntimeBound " + countedLongRuntimeBound(NL));
        System.out.println("RESULT shortCountdown " + shortCountdown(NL, SEED));
        System.out.println("RESULT largeStride " + largeStride(1L << 45, SEED));
        System.out.println("RESULT nested " + nested(SEED));
        System.out.println("RESULT dynamicNest " + dynamicNest(64, SEED));
        System.out.println("RESULT notEqual " + notEqual(-7, 10000));
        System.out.println("RESULT notEqualWrap " + notEqual(Integer.MAX_VALUE - 1, Integer.MIN_VALUE));
        int start = Integer.MAX_VALUE - 3;
        stopAt = Integer.MIN_VALUE;
        System.out.println("RESULT runtimeInclusiveSafe " +
                           runtimeInclusive(start, Integer.MAX_VALUE - 1));
        System.out.println("RESULT runtimeInclusiveWrap " +
                           runtimeInclusive(start, Integer.MAX_VALUE));
        stopAt = Integer.MIN_VALUE + 2;
        System.out.println("RESULT wrappingStride " + wrappingStride(start));
    }

    private static OutputAnalyzer runChild(String llvmOptions, String... extraVmFlags) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("-Dtest.classes=" + System.getProperty("test.classes", "."));
        cmd.addAll(List.of("-Xcomp", "-Xbatch", "-XX:-TieredCompilation",
                           "-XX:+UnlockDiagnosticVMOptions", "-XX:+UseJeandleCompiler",
                           // These tests unit-test safepoint-pass decisions on
                           // frontend-shaped IR. The pre-PEA loop canonicalization
                           // legitimately changes those decisions, so pin the
                           // pipeline to PEA-off (same treatment as the LLVM-side
                           // SafepointElimination/pipeline-position.ll test).
                           "-XX:-JeandleDoPEA"));
        cmd.addAll(Arrays.asList(extraVmFlags));
        for (String m : SCENARIOS) {
            cmd.add("-XX:CompileCommand=compileonly," + CLASS + "::" + m);
        }
        cmd.add("-XX:JeandleLLVMOptions=" + llvmOptions);
        cmd.add(CLASS);
        cmd.add("child");
        ProcessBuilder pb = ProcessTools.createLimitedTestJavaProcessBuilder(cmd);
        return ProcessTools.executeProcess(pb);
    }

    private static void runStructural() throws Exception {
        for (FlagVariant variant : FLAG_VARIANTS) {
            Path dumps = Files.createTempDirectory(Path.of("."), "counted-loop-ir-");
            List<String> flags = new ArrayList<>(List.of(variant.vmFlags()));
            Path log = dumps.toAbsolutePath().resolve("jit.xml");
            flags.add("-XX:+LogCompilation");
            flags.add("-XX:LogFile=" + log);
            flags.add("-XX:+JeandleDumpIR");
            flags.add("-XX:JeandleDumpDirectory=" + dumps.toAbsolutePath());
            OutputAnalyzer out = runChild(STRUCTURAL_OPTIONS, flags.toArray(String[]::new));
            out.shouldHaveExitValue(0);
            verifyResults(out.getStdout());
            List<String> nmethods = Files.readAllLines(log).stream()
                    .filter(line -> line.startsWith("<nmethod ") && line.contains("compiler='jeandle'")
                                    && !line.contains("compile_kind='osr'")).toList();
            for (String method : SCENARIOS) {
                Asserts.assertTrue(nmethods.stream().anyMatch(line -> line.contains(CLASS + " " + method + " ")),
                    variant.description() + ": missing ordinary Jeandle entry for " + method);
            }
            try (var files = Files.list(dumps)) {
                Path root = files.filter(p -> p.getFileName().toString().startsWith(CLASS + "_fixedRecurrence_")
                                       && p.getFileName().toString().endsWith("_optimized.ll"))
                                 .findFirst().orElseThrow();
                long polls = Files.readAllLines(root).stream()
                        .filter(line -> line.contains("@safepoint_handler,")).count();
                Asserts.assertTrue(variant.jeandleEnabled() ? polls > 1 : polls == 1,
                        variant.description() + ": fixed recurrence poll sites including return: " + polls);
            }
            if (variant.jeandleEnabled()) {
                checkEnabledStructural(out.getOutput(), variant.description());
            } else {
                checkDisabledStructural(out.getOutput(), variant.description());
            }
        }
        System.out.println("Structural checks passed.");
    }

    private static void runTrace() throws Exception {
        for (FlagVariant variant : FLAG_VARIANTS) {
            OutputAnalyzer out = runChild(TRACE_OPTIONS, variant.vmFlags());
            out.shouldHaveExitValue(0);
            verifyResults(out.getStdout());
            if (variant.jeandleEnabled()) {
                checkEnabledTrace(out.getOutput(), variant.description());
            } else {
                checkDisabledTrace(out.getOutput(), variant.description());
            }
        }
        System.out.println("Trace checks passed.");
    }

    private static void verifyResults(String stdout) {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("countedIntRuntimeBound", Integer.toString(refCountedIntRuntimeBound(N)));
        expected.put("countedIntBelowExclusiveLimit", Integer.toString(SEED));
        expected.put("countedIntAtExclusiveLimit", Integer.toString(SEED));
        expected.put("arraySum", Long.toString(3L * N));
        expected.put("fixedRecurrence", "200078949");
        expected.put("countedConst5000", Integer.toString(refCountedConst5000()));
        expected.put("countedLongRuntimeBound", Long.toString(refCountedLongRuntimeBound(NL)));
        expected.put("shortCountdown", Long.toString(shortCountdown(NL, SEED)));
        expected.put("largeStride", Long.toString(largeStride(1L << 45, SEED)));
        expected.put("nested", Integer.toString(nested(SEED)));
        expected.put("dynamicNest", Integer.toString(nested(SEED)));
        expected.put("notEqual", Integer.toString(notEqual(-7, 10000)));
        expected.put("notEqualWrap", Integer.toString(notEqual(Integer.MAX_VALUE - 1, Integer.MIN_VALUE)));
        expected.put("runtimeInclusiveSafe", "3");
        expected.put("runtimeInclusiveWrap", "4");
        expected.put("wrappingStride", "3");
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String line = "RESULT " + e.getKey() + " ";
            String value = null;
            for (String l : stdout.split("\\n")) {
                if (l.startsWith(line)) {
                    value = l.substring(line.length()).trim();
                }
            }
            Asserts.assertNotNull(value, "child did not print a result for " + e.getKey());
            Asserts.assertEquals(value, e.getValue(),
                e.getKey() + ": compiled result differs from reference");
        }
    }

    // =========================================================================
    // Checks, run once per disabling mechanism.
    // =========================================================================

    private static void checkPipelineShape(String out, String suffix, String variant) {
        Asserts.assertEquals(
            IRDumpParser.countSections(out, "Before", "SafepointStripMining", suffix), 0,
            variant + ": " + suffix + ": strip-mining must not run when disabled");
        Asserts.assertEquals(
            IRDumpParser.countSections(out, "After", "LongCountedLoop", suffix), 1,
            variant + ": " + suffix + ": missing long counted-loop transformation");
        Asserts.assertEquals(
            IRDumpParser.countSections(out, "Before", "SafepointPollElimination", suffix), 2,
            variant + ": " + suffix + ": poll-elimination must run exactly twice (early, loop-deletion-prep)");
    }

    private static int pollsInEarlyAfter(String out, String suffix) {
        String early = IRDumpParser.extractNthSection(out, "After", "SafepointPollElimination", suffix, 0);
        return IRDumpParser.countPolls(early);
    }

    private static void checkDisabledStructural(String out, String variant) {
        for (String method : INT_COUNTED) {
            String suffix = CLASS + "_" + method;
            checkPipelineShape(out, suffix, variant);
            Asserts.assertEquals(pollsInEarlyAfter(out, suffix), 1,
                variant + ": " + suffix + ": counted loop needs only the return poll");
        }

        for (String method : List.of("shortCountdown", "largeStride", "nested")) {
            String suffix = CLASS + "_" + method;
            checkPipelineShape(out, suffix, variant);
            Asserts.assertEquals(pollsInEarlyAfter(out, suffix), 1,
                variant + " " + method + " needs only a return poll");
        }
        String nest = CLASS + "_dynamicNest";
        checkPipelineShape(out, nest, variant);
        Asserts.assertEquals(pollsInEarlyAfter(out, nest), 2,
            variant + " dynamic nest needs only the outer and return polls");
        String ne = CLASS + "_notEqual";
        String neIR = IRDumpParser.extractNthSection(out, "After", "SafepointPollElimination", ne, 0);
        IRDumpParser.assertContains(neIR, "loop_limit.first_iteration",
            variant + " needs a direction guard for a dynamic != limit");
        IRDumpParser.assertWrappingPolls(neIR, ne, true);

        // Constant-bounded int loop: its live recurrence is needed only by the
        // loop poll's deopt state, so deletion prep removes the loop and poll
        // together. Before deletion prep, the loop and return polls remain.
        String constSuffix = CLASS + "_countedConst5000";
        checkPipelineShape(out, constSuffix, variant);
        Asserts.assertEquals(pollsInEarlyAfter(out, constSuffix), 2,
            variant + ": " + constSuffix + ": early mode must preserve the deletion candidate");
        String afterDeletionPrep = IRDumpParser.extractNthSection(
            out, "After", "SafepointPollElimination", constSuffix, 1);
        Asserts.assertEquals(IRDumpParser.countPolls(afterDeletionPrep), 1,
            variant + ": " + constSuffix + ": deletion prep must leave only the return poll");

        // A dynamic long loop still needs bounded batches.
        String longSuffix = CLASS + "_countedLongRuntimeBound";
        checkPipelineShape(out, longSuffix, variant);
        String longIR = IRDumpParser.extractNthSection(out, "After", "LongCountedLoop", longSuffix, 0);
        IRDumpParser.assertContains(longIR, ".outer.latch", variant + ": missing long outer loop");
        IRDumpParser.assertContains(longIR, "4096", variant + ": wrong long batch span");
        IRDumpParser.assertContains(longIR, IRDumpParser.POLL_CALL + " #",
            variant + ": missing marked outer poll");
        IRDumpParser.assertOuterPolls(IRDumpParser.extractNthSection(
            out, "After", "SafepointPollElimination", longSuffix, 0), longSuffix, false);

        String inclusive = CLASS + "_runtimeInclusive";
        String limitIR = IRDumpParser.extractNthSection(
            out, "After", "SafepointLoopLimitVersioning", inclusive, 0);
        IRDumpParser.assertContains(limitIR, "loop_limit.no_wrap",
            variant + ": missing runtime inclusive limit guard");
        IRDumpParser.assertWrappingPolls(IRDumpParser.extractNthSection(
            out, "After", "SafepointPollElimination", inclusive, 0), inclusive, true);
        String stride = CLASS + "_wrappingStride";
        IRDumpParser.assertWrappingPolls(IRDumpParser.extractNthSection(
            out, "After", "SafepointPollElimination", stride, 0), stride, false);
    }

    private static void checkDisabledTrace(String out, String variant) {
        for (String method : INT_COUNTED) {
            String suffix = CLASS + "_" + method;
            Asserts.assertTrue(IRDumpParser.traceChunkContains(out, suffix, "retained-poll-cut (kept 0 of 1)"),
                variant + ": " + suffix + ": int counted-loop backedge poll must be removed");
        }

        String constSuffix = CLASS + "_countedConst5000";
        Asserts.assertTrue(IRDumpParser.traceChunkContains(out, constSuffix,
                "loop-deletion-prep: deleting"),
            variant + ": " + constSuffix + ": deletion prep must delete the constant loop");

        String longSuffix = CLASS + "_countedLongRuntimeBound";
        Asserts.assertTrue(IRDumpParser.traceChunkContains(out, longSuffix, "batch-stride=4096"),
            variant + ": " + longSuffix + ": expected a 4096-iteration outer poll span");
        Asserts.assertTrue(IRDumpParser.traceChunkContains(out, longSuffix, "retained-poll-cut (kept 1 of 1)"),
            variant + ": " + longSuffix + ": early mode must keep one poll for a runtime-bound loop");
    }

    private static void checkEnabledStructural(String out, String variant) {
        String suffix = CLASS + "_countedIntRuntimeBound";
        Asserts.assertEquals(
            IRDumpParser.countSections(out, "Before", "SafepointStripMining", suffix), 2,
            variant + ": strip-mining must run when the Jeandle budget is nonzero");
        Asserts.assertEquals(
            IRDumpParser.countSections(out, "Before", "SafepointPollElimination", suffix), 3,
            variant + ": all three poll-elimination modes must run");
        boolean wrapped = false;
        for (String section : IRDumpParser.extractSections(
                out, "After", "SafepointStripMining", suffix)) {
            wrapped |= section.contains(".outer.latch");
        }
        Asserts.assertTrue(wrapped,
            variant + ": runtime-bound int loop must be strip-mined despite the C2 flag");
        IRDumpParser.assertOuterPolls(IRDumpParser.extractNthSection(
            out, "After", "SafepointPollElimination", suffix, 1), suffix, false);
    }

    private static void checkEnabledTrace(String out, String variant) {
        String suffix = CLASS + "_countedIntRuntimeBound";
        Asserts.assertTrue(IRDumpParser.traceChunkContains(out, suffix,
                "strip-mine: wrapped loop"),
            variant + ": trace must show Jeandle strip mining despite the C2 flag");
    }
}
