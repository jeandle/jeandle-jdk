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

package compiler.jeandle.checks;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

public final class CheckLoopShape {
    private static final Pattern LABEL = Pattern.compile("^([a-zA-Z0-9_.$-]+):");
    private static final Pattern EDGE = Pattern.compile("label %([a-zA-Z0-9_.$-]+)");
    private static final Pattern VECTOR_OOP = Pattern.compile(
            "<(?:vscale x )?\\d+ x ptr addrspace\\([13]\\)>|@llvm\\.(?:masked|vp)\\.(?:gather|scatter)\\.");

    public static void assertNoVectorOops(String ir, String name) {
        Asserts.assertFalse(VECTOR_OOP.matcher(ir).find(), "Unexpected vector of heap pointers in " + name);
    }

    private static Set<String> reachable(String start, String stop, Map<String, List<String>> edges) {
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> work = new ArrayDeque<>();
        work.add(start);
        while (!work.isEmpty()) {
            String block = work.removeFirst();
            if (visited.add(block) && !block.equals(stop)) {
                work.addAll(edges.getOrDefault(block, List.of()));
            }
        }
        return visited;
    }

    private static String symbol(Method method) {
        return method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName();
    }

    private static String root(Method method, boolean osr, boolean optimized) throws Exception {
        String id = "\\d+";
        String bci = osr ? "\\d+" : "-1";
        // The -Xcomp tests run without the WhiteBox bootstrap classes.
        if (WhiteBox.class.getClassLoader() == null) {
            WhiteBox wb = WhiteBox.getWhiteBox();
            Object[] code = wb.getNMethod(method, osr);
            Asserts.assertNotNull(code, "installed entry for " + method);
            id = code[3].toString();
            if (osr) bci = Integer.toString(wb.getMethodEntryBci(method));
        }
        String name = symbol(method);
        Pattern file = Pattern.compile(Pattern.quote(name) + "_[0-9]+" + (optimized ? "_optimized" : "") + "\\.ll");
        Pattern header = Pattern.compile("^; jeandle compile_id=" + id + " entry_bci=" + bci
                + " pid=" + ProcessHandle.current().pid() + "\\R");
        String desc = MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString();
        String signature = (osr ? "__jeandle_osr." : "") + name + desc;
        Pattern definition = Pattern.compile("(?m)^define [^\\n]*?@\"" + Pattern.quote(signature)
                + "\\.\\d+\\.root\"\\([^\\n]*\\n");
        String result = null;
        try (var paths = Files.list(Path.of(System.getProperty("user.dir")))) {
            for (Path path : paths.filter(p -> file.matcher(p.getFileName().toString()).matches()).toList()) {
                String text = Files.readString(path);
                if (!header.matcher(text).find()) continue;
                Matcher match = definition.matcher(text);
                while (match.find()) {
                    Asserts.assertNull(result, "ambiguous root for " + method);
                    result = text.substring(match.end(), text.indexOf("\n}", match.end()));
                }
            }
        }
        Asserts.assertNotNull(result, "missing " + (osr ? "OSR" : "ordinary") + " root for " + method);
        return result;
    }

    public static int jeandleCompileId(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, "Missing compilation for " + method);
        Asserts.assertTrue("jeandle".equalsIgnoreCase(code.compiler), method.toString());
        return code.compile_id;
    }

    public static String ordinaryRoot(Method method) throws Exception {
        return root(method, false, true);
    }

    static String osrInput(Method method) throws Exception {
        return root(method, true, false);
    }

    private static void addEdges(List<String> edges, String line) {
        Matcher edge = EDGE.matcher(line);
        if (line.startsWith("br i1 false,")) edge.find();
        while (edge.find()) {
            edges.add(edge.group(1));
            if (line.startsWith("br i1 true,")) break;
        }
    }

    static void assertElementLoop(Method method) throws Exception {
        String ir = ordinaryRoot(method);
        Map<String, List<String>> edges = new HashMap<>();
        Set<String> loads = new HashSet<>();
        String entry = null;
        String block = null;
        for (String line : ir.split("\n")) {
            Matcher label = LABEL.matcher(line);
            if (label.find()) {
                block = label.group(1);
                if (entry == null) entry = block;
                edges.put(block, new ArrayList<>());
            } else if (block != null) {
                if (line.contains("load atomic i32") && line.contains("%array_element_address")) loads.add(block);
                addEdges(edges.get(block), line.trim());
            }
        }
        Set<String> live = reachable(entry, null, edges);
        Asserts.assertTrue(loads.stream().anyMatch(b -> live.contains(b)
                && edges.get(b).stream().anyMatch(next -> reachable(next, null, edges).contains(b))),
                "reachable loop with an array element load in " + method.getName());
    }

    static void assertVersioned(Method method) throws Exception {
        assertVersioned(method, false);
    }

    static void assertVersioned(Method method, boolean osr) throws Exception {
        assertVersioned(method, osr, null, 0);
    }

    static void assertVersioned(Method method, boolean osr, String rangeHandler,
                                int expectedHandlerEdges) throws Exception {
        String ir = root(method, osr, true);
        String entry = null;
        Map<String, List<String>> blocks = new HashMap<>();
        Map<String, List<String>> edges = new HashMap<>();
        String block = null;
        for (String line : ir.split("\n")) {
            Matcher label = LABEL.matcher(line);
            if (label.find()) {
                block = label.group(1);
                if (entry == null) entry = block;
                blocks.put(block, new ArrayList<>());
                edges.put(block, new ArrayList<>());
            } else if (block != null) {
                blocks.get(block).add(line.trim());
                addEdges(edges.get(block), line.trim());
            }
        }
        for (String guard : reachable(entry, null, edges)) {
            if (!guard.contains(".affine.check")) continue;
            List<String> successors = edges.get(guard);
            if (successors.size() != 2) continue;
            // Simplifying the guard can invert the comparison and swap its successors.
            boolean slowFirst = successors.get(0).contains(".affine.slow");
            if (slowFirst == successors.get(1).contains(".affine.slow")) continue;
            // A surrounding loop can revisit the guard on its next iteration.
            // Compare the two regions only up to that next version decision.
            Set<String> fast = reachable(successors.get(slowFirst ? 1 : 0), guard, edges);
            Set<String> slow = reachable(successors.get(slowFirst ? 0 : 1), guard, edges);
            Set<String> fastOnly = new HashSet<>(fast);
            fastOnly.removeAll(slow);
            Set<String> slowOnly = new HashSet<>(slow);
            slowOnly.removeAll(fast);
            Asserts.assertTrue(fastOnly.stream().anyMatch(b -> edges.get(b).stream()
                    .anyMatch(next -> reachable(next, guard, edges).contains(b))),
                    "fast region contains a reachable cycle");
            Predicate<String> entersHandler = line -> rangeHandler != null && line.startsWith("br i1 ")
                    && line.contains("!jeandle.range.check") && line.contains("label %" + rangeHandler + ",");
            Predicate<String> failure = line -> entersHandler.test(line) || (line.startsWith("br i1 ")
                    && (line.contains("boundary_check_fail") || line.contains("null_check_fail")));
            Asserts.assertFalse(fastOnly.stream().flatMap(b -> blocks.get(b).stream()).anyMatch(failure),
                    "fast loop has no array-check failure branch");
            if (rangeHandler != null) {
                Asserts.assertEquals(slowOnly.stream().flatMap(b -> blocks.get(b).stream())
                        .filter(entersHandler).count(), (long) expectedHandlerEdges,
                        "slow range failures enter the local handler");
            } else {
                Asserts.assertTrue(slowOnly.stream().flatMap(b -> blocks.get(b).stream()).anyMatch(failure),
                        "slow loop retains array-check failure branch");
            }
            return;
        }
        throw new AssertionError("missing guarded fast/slow loops for " + method.getName());
    }
}
