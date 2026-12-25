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
 * FITNESS FOR A PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version 2
 * along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

package compiler.jeandle.pea;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import jdk.test.lib.Asserts;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;

/**
 * Workload-VM launching and {@code -XX:+JeandlePrintInlineTree} parsing shared
 * by the {@code TestPEAInlineDevirt*} tests.
 *
 * <p>An inline tree is printed as
 * <pre>
 *   compiler/jeandle/pea/TestPEAInlineDevirt::dispatch
 *   |- @15 compiler/jeandle/pea/TestPEAInlineDevirt$Holder::run  [inline (hot)]
 *   |  `- @5 compiler/jeandle/pea/TestPEAInlineDevirt$Add::apply  [inline (hot)]
 *   `- @52 compiler/jeandle/pea/TestPEAInlineDevirt$Holder::run  [inline (hot)]
 *      `- @5 compiler/jeandle/pea/TestPEAInlineDevirt$Xor::apply  [inline (hot)]
 * </pre>
 * The first line names the compilation root. Every other line is one inline
 * attempt: three columns of indentation per level ("|  " for a non-last child,
 * "   " for a last one), the branch "|- " or "`- ", the caller bci after "@"
 * (after "X@ " for a failed attempt), the callee as {@code holder::name}, and
 * the reason in brackets.
 */
public final class InlineDevirtUtils {
    private InlineDevirtUtils() {}

    /** Launch the workload VM of {@code test} with the shared flags plus {@code extraFlags}. */
    public static OutputAnalyzer runWorkload(Class<?> test, String... extraFlags) throws Exception {
        return runWorkload(test, List.of(extraFlags), List.of());
    }

    /** As above, with program arguments appended after the workload's {@code run} mode. */
    public static OutputAnalyzer runWorkload(Class<?> test, List<String> extraFlags,
                                             List<String> programArgs) throws Exception {
        String testClass = test.getName();
        List<String> cmd = new ArrayList<>();
        cmd.add("-Xbootclasspath/a:.");
        cmd.add("-XX:+UnlockDiagnosticVMOptions");
        cmd.add("-XX:+WhiteBoxAPI");
        cmd.add("-XX:+UseJeandleCompiler");
        cmd.add("-XX:-TieredCompilation");
        cmd.add("-Xbatch");
        cmd.add("-XX:+JeandlePrintInlineTree");
        cmd.add("-XX:CompileCommand=quiet");
        // Only the dispatch roots and the methods they inline may be compiled, so
        // every other method of the test (in particular a deopt helper called from
        // inside the compiled frame) keeps its own interpreted frame.
        cmd.add("-XX:CompileCommand=compileonly," + testClass + "::dispatch*");
        cmd.add("-XX:CompileCommand=compileonly," + testClass + "$Holder::run");
        cmd.add("-XX:CompileCommand=compileonly," + testClass + "$*::apply");
        cmd.addAll(extraFlags);
        cmd.add(testClass);
        cmd.add("run");
        cmd.addAll(programArgs);
        ProcessBuilder pb = ProcessTools.createLimitedTestJavaProcessBuilder(cmd);
        return ProcessTools.executeProcess(pb);
    }

    /** The last inline tree whose root is {@code rootMethod}, or fail with the whole output. */
    public static List<String> inlineTreeFor(OutputAnalyzer output, String rootMethod) {
        List<String> lines = output.asLines();
        List<String> lastMatch = null;
        for (int i = 0; i < lines.size(); i++) {
            if (!"Jeandle inline tree:".equals(lines.get(i))) {
                continue;
            }
            if (++i >= lines.size()) {
                break;
            }
            List<String> tree = new ArrayList<>();
            tree.add(lines.get(i));
            for (int j = i + 1; j < lines.size(); j++) {
                String line = lines.get(j);
                if ("Jeandle inline tree:".equals(line)) {
                    break;
                }
                if (line.startsWith("`- ") || line.startsWith("|- ") ||
                    line.startsWith("   ") || line.startsWith("|  ")) {
                    tree.add(line);
                    continue;
                }
                break;
            }
            if (containsMethodName(tree.get(0), rootMethod)) {
                lastMatch = tree;
            }
        }
        if (lastMatch != null) {
            return lastMatch;
        }
        throw new AssertionError("did not find Jeandle inline tree for " + rootMethod
                + "\n" + output.getOutput());
    }

    /** Whether the line names {@code holder} (a class simple name, nested or top-level) and {@code method}. */
    private static boolean isMethod(String line, String holder, String method) {
        int separator = line.indexOf("::");
        if (separator < 0) {
            return false;
        }
        // The callee name follows the "@<bci> " of the line; the root line has neither.
        int start = 0;
        int at = line.indexOf('@');
        if (at >= 0) {
            start = at + 1;
            while (start < separator && Character.isDigit(line.charAt(start))) {
                start++;
            }
            if (start < separator && line.charAt(start) == ' ') {
                start++;
            }
        }
        String holderName = line.substring(start, separator);
        if (!holderName.equals(holder) && !holderName.endsWith("$" + holder)
                && !holderName.endsWith("/" + holder)) {
            return false;
        }
        return containsMethodName(line.substring(separator), method);
    }

    private static boolean containsMethodName(String line, String method) {
        String marker = "::" + method;
        int idx = line.indexOf(marker);
        if (idx < 0) {
            return false;
        }
        int end = idx + marker.length();
        return end == line.length() || line.charAt(end) == '(' || Character.isWhitespace(line.charAt(end));
    }

    /** Number of successful inlines of {@code holder::method} in the tree. */
    private static int countInlined(List<String> tree, String holder, String method) {
        int count = 0;
        for (int i = 1; i < tree.size(); i++) {
            if (isSuccessfulInline(tree.get(i)) && isMethod(tree.get(i), holder, method)) {
                count++;
            }
        }
        return count;
    }

    /** Number of failed inline attempts of {@code holder::method} in the tree that cite {@code reason}. */
    public static int countFailed(List<String> tree, String holder, String method, String reason) {
        int count = 0;
        for (int i = 1; i < tree.size(); i++) {
            String line = tree.get(i);
            if (!isSuccessfulInline(line) && line.contains("[failed: " + reason + "]")
                    && isMethod(line, holder, method)) {
                count++;
            }
        }
        return count;
    }

    /** The caller bci of an inline attempt. */
    private static int bci(String line) {
        int at = line.indexOf('@');
        int end = at + 1;
        while (end < line.length() && Character.isDigit(line.charAt(end))) {
            end++;
        }
        return Integer.parseInt(line.substring(at + 1, end));
    }

    /**
     * Assert the cutoff-relaxation shape for {@code holder}::{@code method}: one
     * attempt was refused by the node-count cutoff in an early inline round, and
     * the final tree shows the callee inlined at that same call site, with no
     * other failed attempt for it.
     */
    public static void assertRefusedByCutoffThenInlined(List<String> tree, String holder, String method) {
        int cutoffRefusals = countFailed(tree, holder, method, "node count inlining cutoff");
        int failures = 0;
        int inlined = 0;
        int refusedBci = -1;
        int inlinedBci = -1;
        for (int i = 1; i < tree.size(); i++) {
            String line = tree.get(i);
            if (!isMethod(line, holder, method)) {
                continue;
            }
            if (isSuccessfulInline(line)) {
                inlined++;
                inlinedBci = bci(line);
            } else {
                failures++;
                refusedBci = bci(line);
            }
        }
        Asserts.assertEquals(cutoffRefusals, 1,
                "expected one node-count cutoff refusal of " + holder + "." + method + "\n" + formatTree(tree));
        Asserts.assertEquals(failures, 1,
                "expected the cutoff to be the only failed attempt at " + holder + "." + method + "\n" + formatTree(tree));
        Asserts.assertEquals(inlined, 1,
                "expected " + holder + "." + method + " to be inlined after the refusal\n" + formatTree(tree));
        Asserts.assertEquals(inlinedBci, refusedBci,
                "expected the refusal and the inline at the same call site of " + holder + "." + method + "\n" + formatTree(tree));
    }

    /** Whether {@code holder::method} is inlined anywhere in the tree. */
    private static boolean isInlined(List<String> tree, String holder, String method) {
        return countInlined(tree, holder, method) > 0;
    }

    private static boolean isSuccessfulInline(String line) {
        return !line.contains("[failed:");
    }

    /** Number of indentation levels of a tree line; a direct child of the root is at level 0. */
    private static int depth(String line) {
        int at = line.indexOf('@');
        // "|- X@16 ..." carries the failed marker between the branch and the bci.
        int branch = line.charAt(at - 1) == 'X' ? at - 4 : at - 3;
        Asserts.assertTrue(branch >= 0 && branch % 3 == 0, "malformed inline tree line: " + line);
        return branch / 3;
    }

    /**
     * Assert the shape a PEA-driven devirtualization produces in the last tree
     * of {@code rootMethod}: exactly one inlined {@code parentHolder}::
     * {@code parentMethod} per callee, and every {@code calleeHolder} inlined
     * exactly once, directly under a different one of those parents. Returns
     * the tree for further assertions.
     */
    public static List<String> assertOneCalleePerParent(OutputAnalyzer output, String rootMethod,
                                                        String parentHolder, String parentMethod,
                                                        String calleeMethod, String... calleeHolders) {
        List<String> tree = inlineTreeFor(output, rootMethod);
        assertOneCalleePerParent(tree, rootMethod, parentHolder, parentMethod, calleeMethod, calleeHolders);
        return tree;
    }

    /** Tree variant of {@link #assertOneCalleePerParent(OutputAnalyzer, String, String, String, String, String...)}. */
    public static void assertOneCalleePerParent(List<String> tree, String rootMethod,
                                                String parentHolder, String parentMethod,
                                                String calleeMethod, String... calleeHolders) {
        Asserts.assertEquals(countInlined(tree, parentHolder, parentMethod), calleeHolders.length,
                "expected one inlined " + parentHolder + "." + parentMethod + " per callee in "
                + rootMethod + "\n" + formatTree(tree));
        HashSet<Integer> usedParents = new HashSet<>();
        for (String callee : calleeHolders) {
            Asserts.assertEquals(countInlined(tree, callee, calleeMethod), 1,
                    "expected exactly one inlined " + callee + "." + calleeMethod + " in " + rootMethod
                    + "\n" + formatTree(tree));
            for (int i = 1; i < tree.size(); i++) {
                String line = tree.get(i);
                if (!isSuccessfulInline(line) || !isMethod(line, callee, calleeMethod)) {
                    continue;
                }
                int parent = parentIndexOf(tree, i);
                String parentLine = tree.get(parent);
                Asserts.assertTrue(isSuccessfulInline(parentLine) && isMethod(parentLine, parentHolder, parentMethod),
                        "expected " + callee + "." + calleeMethod + " directly under " + parentHolder + "."
                        + parentMethod + " in " + rootMethod + "\n" + formatTree(tree));
                Asserts.assertTrue(usedParents.add(parent),
                        "expected a distinct " + parentHolder + "." + parentMethod + " per callee in "
                        + rootMethod + "\n" + formatTree(tree));
            }
        }
    }

    /** Assert that none of {@code holders} has an inlined {@code method} in the last tree of {@code rootMethod}. */
    public static List<String> assertNoneInlined(OutputAnalyzer output, String rootMethod,
                                                 String method, String... holders) {
        List<String> tree = inlineTreeFor(output, rootMethod);
        assertNoneInlined(tree, rootMethod, method, holders);
        return tree;
    }

    /** Tree variant of {@link #assertNoneInlined(OutputAnalyzer, String, String, String...)}. */
    public static void assertNoneInlined(List<String> tree, String rootMethod,
                                         String method, String... holders) {
        for (String holder : holders) {
            Asserts.assertFalse(isInlined(tree, holder, method),
                    "expected " + holder + "." + method + " not to be inlined into " + rootMethod
                    + "\n" + formatTree(tree));
        }
    }

    /** Assert that exactly {@code expected} successful inlines of {@code holder}::{@code method} exist. */
    public static void assertInlinedCount(List<String> tree, String holder, String method, int expected) {
        Asserts.assertEquals(countInlined(tree, holder, method), expected,
                "unexpected inline count for " + holder + "." + method + "\n" + formatTree(tree));
    }

    /** Assert that every successful inline in the tree is an accessor inline. */
    public static void assertOnlyAccessorsInlined(List<String> tree) {
        for (int i = 1; i < tree.size(); i++) {
            if (isSuccessfulInline(tree.get(i))) {
                Asserts.assertTrue(tree.get(i).endsWith("[accessor]"),
                        "only accessors may be inlined\n" + formatTree(tree));
            }
        }
    }

    /** Index of the nearest enclosing inline attempt, which is one level shallower. */
    private static int parentIndexOf(List<String> tree, int index) {
        int level = depth(tree.get(index));
        for (int i = index - 1; i >= 1; i--) {
            if (depth(tree.get(i)) < level) {
                return i;
            }
        }
        throw new AssertionError("inline tree line has no parent: " + tree.get(index));
    }

    public static String formatTree(List<String> tree) {
        return String.join(System.lineSeparator(), tree);
    }
}
