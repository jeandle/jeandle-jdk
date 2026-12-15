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
 * @summary Verify call coverage and conservative safepoint poll elimination
 * @library /test/lib /
 * @build jdk.test.lib.Asserts compiler.jeandle.utils.IRDumpParser
 * @run driver TestSafepointLoopCoverage structural
 */
/*
 * @test
 * @summary Verify loop safepoint coverage decisions via pass trace
 * @requires vm.debug
 * @library /test/lib /
 * @build jdk.test.lib.Asserts compiler.jeandle.utils.IRDumpParser
 * @run driver TestSafepointLoopCoverage trace
 */

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import compiler.jeandle.utils.IRDumpParser;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

public class TestSafepointLoopCoverage {
    private static final String CLASS = "TestSafepointLoopCoverage";
    private static final int N = 5000;
    private static final String STRUCTURAL_OPTIONS =
        "--print-after=safepoint-poll-elimination";
    private static final String TRACE_OPTIONS =
        "--debug-only=safepoint-poll-elimination";

    private static final String[] SCENARIOS = {
        "unconditionalCall", "conditionalCall", "allocationOnly",
        "callsOnBothBranches", "multipleBackedges", "nestedDoWhileCall",
        "fieldLimit", "volatileLimit", "aliasedLimit"
    };

    private static volatile int callSink;
    private static volatile Object objectSink;

    static int guaranteedSafepoint(int value) {
        callSink = value;
        return value + 1;
    }

    // Keep the step dynamic so coverage depends on servicing every backedge
    // path, even on collectors that elide int counted-loop polls.
    static int unconditionalCall(int n, int step) {
        int sum = 0;
        for (int i = 0; i < n; i += step) {
            sum += guaranteedSafepoint(i);
        }
        return sum;
    }

    static int conditionalCall(int n, int step) {
        int sum = 0;
        for (int i = 0; i < n; i += step) {
            if ((i & 1) == 0) {
                guaranteedSafepoint(i);
            }
            sum += i;
        }
        return sum;
    }

    static int allocationOnly(int n, int step) {
        int sum = 0;
        for (int i = 0; i < n; i += step) {
            objectSink = new int[1];
            sum += i;
        }
        return sum;
    }

    static int callsOnBothBranches(int n, int step) {
        int sum = 0;
        for (int i = 0; i < n; i += step) {
            if ((i & 1) == 0) {
                sum += guaranteedSafepoint(i);
            } else {
                sum += guaranteedSafepoint(-i);
            }
        }
        return sum;
    }

    static int multipleBackedges(int n, int step) {
        int sum = 0;
        for (int i = 0; i < n;) {
            if ((i & 1) == 0) {
                sum += i;
                i += step;
                continue;
            }
            sum += i;
            i += step;
        }
        return sum;
    }

    static int nestedDoWhileCall(int outer, int inner, int step) {
        int sum = 0;
        for (int i = 0; i < outer; i += step) {
            int j = 0;
            do {
                sum += guaranteedSafepoint(i + j);
                j += step;
            } while (j < inner);
        }
        return sum;
    }

    static final class Scan {
        int[] values = new int[N];
        int limit = N;
        volatile int orderedLimit = N;
    }

    static int fieldLimit(Scan scan) {
        int sum = 0;
        for (int i = 0; i < scan.limit; i++) {
            sum += scan.values[i];
        }
        return sum;
    }

    static int volatileLimit(Scan scan) {
        int sum = 0;
        for (int i = 0; i < scan.orderedLimit; i++) {
            sum += scan.values[i];
        }
        return sum;
    }

    static int aliasedLimit(Scan scan, Scan other) {
        int sum = 0;
        for (int i = 0; i < scan.limit; i++) {
            sum += scan.values[i];
            other.limit = N / 2;
        }
        return sum;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("expected one mode argument");
        }
        switch (args[0]) {
            case "structural" -> runStructural();
            case "trace" -> runTrace();
            case "child" -> runChild();
            default -> throw new IllegalArgumentException("unknown mode: " + args[0]);
        }
    }

    private static void runChild() {
        System.out.println("RESULT unconditionalCall " + unconditionalCall(N, 1));
        System.out.println("RESULT conditionalCall " + conditionalCall(N, 1));
        System.out.println("RESULT allocationOnly " + allocationOnly(N, 1));
        System.out.println("RESULT callsOnBothBranches " + callsOnBothBranches(N, 1));
        System.out.println("RESULT multipleBackedges " + multipleBackedges(N, 1));
        System.out.println("RESULT nestedDoWhileCall " + nestedDoWhileCall(101, 3, 1));
        Scan scan = new Scan();
        for (int i = 0; i < N; i++) {
            scan.values[i] = i;
        }
        System.out.println("RESULT fieldLimit " + fieldLimit(scan));
        System.out.println("RESULT volatileLimit " + volatileLimit(scan));
        System.out.println("RESULT aliasedLimit " + aliasedLimit(scan, scan));
    }

    private static OutputAnalyzer runChild(String llvmOptions) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("-Dtest.classes=" + System.getProperty("test.classes", "."));
        cmd.addAll(List.of("-Xcomp", "-Xbatch", "-XX:-TieredCompilation",
                           "-XX:+UnlockDiagnosticVMOptions", "-XX:+UseJeandleCompiler",
                           // These tests unit-test safepoint-pass decisions on
                           // frontend-shaped IR. The pre-PEA loop canonicalization
                           // legitimately changes those decisions, so pin the
                           // pipeline to PEA-off (same treatment as the LLVM-side
                           // SafepointElimination/pipeline-position.ll test).
                           "-XX:-JeandleDoPEA",
                           "-XX:JeandleLoopStripMiningIter=0",
                           "-XX:CompileCommand=dontinline," + CLASS + "::guaranteedSafepoint"));
        for (String scenario : SCENARIOS) {
            cmd.add("-XX:CompileCommand=compileonly," + CLASS + "::" + scenario);
        }
        cmd.add("-XX:JeandleLLVMOptions=" + llvmOptions);
        cmd.add(CLASS);
        cmd.add("child");
        return ProcessTools.executeProcess(
            ProcessTools.createLimitedTestJavaProcessBuilder(cmd));
    }

    private static void verifyResults(String stdout) {
        int arithmetic = N * (N - 1) / 2;
        int branchCalls = 0;
        for (int i = 0; i < N; i++) {
            branchCalls += (i & 1) == 0 ? i + 1 : -i + 1;
        }
        int nested = 0;
        for (int i = 0; i < 101; i++) {
            nested += 3 * i + 6;
        }
        Map<String, Integer> expected = new LinkedHashMap<>();
        expected.put("unconditionalCall", N * (N + 1) / 2);
        expected.put("conditionalCall", arithmetic);
        expected.put("allocationOnly", arithmetic);
        expected.put("callsOnBothBranches", branchCalls);
        expected.put("multipleBackedges", arithmetic);
        expected.put("nestedDoWhileCall", nested);
        expected.put("fieldLimit", arithmetic);
        expected.put("volatileLimit", arithmetic);
        expected.put("aliasedLimit", N / 2 * (N / 2 - 1) / 2);
        for (Map.Entry<String, Integer> entry : expected.entrySet()) {
            String prefix = "RESULT " + entry.getKey() + " ";
            Asserts.assertTrue(stdout.contains(prefix + entry.getValue()),
                entry.getKey() + ": compiled result differs from the hand-computed result");
        }
    }

    private static String earlySection(String output, String method) {
        return IRDumpParser.extractNthSection(
            output, "After", "SafepointPollElimination", CLASS + "_" + method, 0);
    }

    private static void assertEarlyPolls(String output, String method, int expected) {
        String section = earlySection(output, method);
        Asserts.assertFalse(section.isEmpty(), method + ": missing early elimination IR dump");
        Asserts.assertEquals(IRDumpParser.countPolls(section), expected,
            method + ": unexpected poll count after early elimination");
    }

    private static void runStructural() throws Exception {
        OutputAnalyzer out = runChild(STRUCTURAL_OPTIONS);
        out.shouldHaveExitValue(0);
        verifyResults(out.getStdout());
        String output = out.getOutput();

        assertEarlyPolls(output, "unconditionalCall", 1);
        assertEarlyPolls(output, "conditionalCall", 2);
        assertEarlyPolls(output, "allocationOnly", 2);
        assertEarlyPolls(output, "callsOnBothBranches", 1);
        assertEarlyPolls(output, "multipleBackedges", 3);
        assertEarlyPolls(output, "nestedDoWhileCall", 1);
        assertEarlyPolls(output, "fieldLimit", 1);
        assertEarlyPolls(output, "volatileLimit", 2);
        assertEarlyPolls(output, "aliasedLimit", 2);
    }

    private static void assertTrace(String output, String method, String needle) {
        Asserts.assertTrue(IRDumpParser.traceChunkContains(
                output, CLASS + "_" + method, needle),
            method + ": expected trace decision: " + needle);
    }

    private static void runTrace() throws Exception {
        OutputAnalyzer out = runChild(TRACE_OPTIONS);
        out.shouldHaveExitValue(0);
        verifyResults(out.getStdout());
        String output = out.getOutput();

        assertTrace(output, "unconditionalCall", "retained-poll-cut (kept 0 of 1)");
        assertTrace(output, "conditionalCall", "retained-poll-cut (kept 1 of 1)");
        assertTrace(output, "allocationOnly", "retained-poll-cut (kept 1 of 1)");
        assertTrace(output, "callsOnBothBranches", "retained-poll-cut (kept 0 of 1)");
        assertTrace(output, "multipleBackedges", "retained-poll-cut (kept 2 of 2)");
        assertTrace(output, "nestedDoWhileCall", "retained-poll-cut (kept 0 of 1)");
        assertTrace(output, "fieldLimit", "retained-poll-cut (kept 0 of 1)");
        assertTrace(output, "volatileLimit", "retained-poll-cut (kept 1 of 1)");
        assertTrace(output, "aliasedLimit", "retained-poll-cut (kept 1 of 1)");
    }
}
