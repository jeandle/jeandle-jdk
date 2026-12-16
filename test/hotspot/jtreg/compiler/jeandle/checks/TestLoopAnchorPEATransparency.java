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
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Loop anchors preserve pre-PEA unrolling, scalar replacement, and virtual-state recovery
 * @requires vm.debug == true
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver/timeout=300 compiler.jeandle.checks.TestLoopAnchorPEATransparency
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestLoopAnchorPEATransparency {
    static final List<String> MATRIX = List.of("test63", "test64", "test65", "test79", "test80", "test81",
                                               "testNested", "testDeadInner", "testLocked");
    static final String RECOVERY = "testVirtualRecovery";
    static final Pattern ALLOCATION = Pattern.compile("\\b(?:call|invoke)\\b[^\\n]*@jeandle\\.new_(?:array|instance)\\(");
    static final Pattern MONITOR = Pattern.compile("\\b(?:call|invoke)\\b[^\\n]*@jeandle\\.monitor(?:enter|exit)[^(]*\\(");
    static final Pattern MONITOR_ENTRY = Pattern.compile("\\b(?:call|invoke)\\b[^\\n]*@jeandle\\.monitorenter[^ (]*\\(");
    static final Pattern MARKER = Pattern.compile("\\bcall\\b[^\\n]*@jeandle\\.loop\\.anchor\\.condition\\(");
    static final Pattern POLL = Pattern.compile("\\bcall\\b[^\\n]*@jeandle\\.safepoint_poll\\(");

    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            if (args[0].equals("matrix")) {
                Child.matrix();
            } else {
                Child.recovery(args[1].equals("on"));
            }
            return;
        }
        for (String fixture : List.of("matrix", "recovery")) {
            Map<String, Shape> off = run(fixture, false);
            Map<String, Shape> on = run(fixture, true);
            require(off.equals(on), fixture + " anchor modes must preserve PEA capacity: " + off + " / " + on);
        }
    }

    static Map<String, Shape> run(String fixture, boolean anchors) throws Exception {
        String mode = anchors ? "on" : "off";
        Path directory = Files.createTempDirectory(Path.of(".").toAbsolutePath(), "pea-" + fixture + "-" + mode);
        String child = Child.class.getName();
        List<String> options = new ArrayList<>(List.of(
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                "-Xbootclasspath/a:" + System.getProperty("user.dir"),
                "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler", "-XX:+JeandleDoPEA",
                "-XX:CompileThreshold=100000000", "-XX:" + (anchors ? "+" : "-") + "JeandleLoopCheckAnchors",
                "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + directory,
                "-XX:JeandleLLVMOptions=" + (fixture.equals("recovery") ? "-unroll-allow-peeling=false " : "")
                        + "-jeandle-dump-pea-ir=TestLoopAnchorPEATransparency",
                "-Xlog:jeandle=debug", "-XX:+LogCompilation", "-XX:LogFile=hotspot.xml",
                "-XX:CompileCommand=compileonly," + child + "::test*",
                TestLoopAnchorPEATransparency.class.getName(), fixture, mode));
        ProcessBuilder builder = ProcessTools.createTestJavaProcessBuilder(options);
        builder.directory(directory.toFile()).redirectErrorStream(true);
        Files.write(directory.resolve("command.txt"), builder.command());
        OutputAnalyzer output = new OutputAnalyzer(builder.start());
        Files.writeString(directory.resolve("output.log"), output.getOutput());
        output.shouldHaveExitValue(0).shouldContain("PEA_EXECUTED " + fixture);
        String xml = Files.readString(directory.resolve("hotspot.xml"));
        Map<String, Shape> shapes = new LinkedHashMap<>();
        for (String method : fixture.equals("matrix") ? MATRIX : List.of(RECOVERY)) {
            int compilations = method.equals(RECOVERY) ? 2 : 1;
            List<String> installed = installations(xml, method);
            require(installed.size() == compilations, method + " exact installed compilations: " + installed);
            verifyModules(directory, method, compilations, anchors);
            for (int sequence = 0; sequence < compilations; sequence++) {
                String identity = method + "#" + sequence;
                String window = window(output.getOutput(), identity);
                String before = peaSnapshot(window, method, true);
                String after = peaSnapshot(window, method, false);
                Files.writeString(directory.resolve(identity + "-before.ll"), before);
                Files.writeString(directory.resolve(identity + "-after.ll"), after);
                boolean recovery = method.equals(RECOVERY);
                int allocations = recovery || method.equals("testLocked") ? 2 : 1;
                require(count(ALLOCATION, before) == allocations, identity + " source allocations at PEA entry");
                require(count(ALLOCATION, after) == 0, identity + " PEA eliminated all source allocations");
                require(cyclic(before) == recovery, identity + " exact pre-PEA CFG cycle state");
                require(cyclic(after) == recovery, identity + " post-PEA CFG cycle state");
                require(count(MONITOR_ENTRY, before) == (allocations == 2 ? 1 : 0), identity + " source monitor entry");
                require(count(MONITOR, after) == 0, identity + " PEA eliminated local monitor");
                require(count(POLL, before) > 0, identity + " real safepoint polls");
                // The unrolled loops have only polls left. The recovery loop
                // still checks an external array and needs its entry state.
                int markers = anchors && recovery ? 1 : 0;
                require(count(MARKER, before) == markers && count(MARKER, after) == markers,
                        identity + " live anchors across PEA");
                if (recovery) {
                    require(before.contains("@jeandle.arraylength(") && before.contains("!jeandle.null.check")
                            && before.contains("!jeandle.range.check"), identity + " checked access at PEA entry");
                } else {
                    require(!before.contains("@jeandle.arraylength("), identity + " no high-level length at PEA entry");
                    require(!before.contains("@llvm.experimental.deoptimize."), identity + " no stale checkpoint state");
                }
                Shape shape = new Shape(allocations, cyclic(before), count(MONITOR, before), count(POLL, before),
                                        count(POLL, after));
                shapes.put(identity, shape);
                System.out.println("PEA_VERIFIED " + fixture + " " + mode + " " + identity + " " + shape);
            }
            if (method.equals(RECOVERY)) {
                verifyRecovery(output.getOutput(), xml, installed, anchors);
            }
        }
        return shapes;
    }

    record Shape(int allocations, boolean cyclic, int monitors, int pollsBefore, int pollsAfter) { }

    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static int count(Pattern pattern, String text) {
        return (int) pattern.matcher(text).results().count();
    }

    static String window(String output, String identity) {
        String begin = "COMPILE_BEGIN " + identity + "\n";
        String end = "COMPILE_END " + identity + "\n";
        int start = output.indexOf(begin);
        require(start >= 0 && output.indexOf(begin, start + begin.length()) < 0, "unique " + begin);
        int stop = output.indexOf(end, start);
        require(stop >= 0 && output.indexOf(end, stop + end.length()) < 0, "unique " + end);
        return output.substring(start + begin.length(), stop);
    }

    static String peaSnapshot(String window, String method, boolean first) {
        Pattern dump = Pattern.compile("(?m)^;; PEA-DUMP (before|after) iter=(\\d+) function ([^\\n]+)\\n"
                                       + "(?:; Function Attrs:[^\\n]*\\n)?(define [\\s\\S]*?^}\\n)");
        Matcher matcher = dump.matcher(window);
        String selected = null;
        int beforeCount = 0;
        int afterCount = 0;
        String function = null;
        while (matcher.find()) {
            require(matcher.group(3).contains("_" + method + "("), "PEA dump belongs to " + method);
            String name = matcher.group(3).split(" ")[0];
            if (function == null) function = name;
            require(function.equals(name), "same PEA function across iterations");
            int iteration = Integer.parseInt(matcher.group(2));
            if (matcher.group(1).equals("before")) {
                require(iteration == beforeCount++ && beforeCount == afterCount + 1, "ordered PEA before iterations");
                if (first && selected == null) selected = matcher.group(4);
            } else {
                require(iteration == afterCount++ && beforeCount == afterCount, "ordered PEA after iterations");
                if (!first) selected = matcher.group(4);
            }
        }
        require(selected != null && beforeCount == afterCount && beforeCount > 0, "complete exact PEA snapshots");
        return selected;
    }

    static void verifyModules(Path directory, String method, int expected, boolean anchors) throws Exception {
        List<Path> inputs;
        try (var paths = Files.list(directory)) {
            inputs = paths.filter(path -> path.getFileName().toString().contains("_" + method + "_"))
                    .filter(path -> path.toString().endsWith(".ll") && !path.toString().endsWith("_optimized.ll")).toList();
        }
        require(inputs.size() == expected, method + " frontend dump count: " + inputs);
        for (Path input : inputs) {
            String module = Files.readString(input);
            Matcher root = Pattern.compile("(?m)^define [^\\n]*_" + method + "\\([^\\n]*\\n[\\s\\S]*?^}\\n").matcher(module);
            require(root.find(), method + " frontend root function");
            require((count(MARKER, root.group()) > 0) == anchors, method + " actual frontend marker input");
            Path optimized = Path.of(input.toString().replace(".ll", "_optimized.ll"));
            require(!Files.readString(optimized).contains("jeandle.loop.anchor.condition"), method + " final anchor lowering");
        }
    }

    // Follow actual successor edges, including invoke unwind edges; PHIs alone do not establish a loop.
    static boolean cyclic(String function) {
        Map<String, Set<String>> successors = new HashMap<>();
        String current = null;
        Pattern label = Pattern.compile("^([a-zA-Z0-9_.$-]+):.*");
        Pattern edge = Pattern.compile("\\blabel %([a-zA-Z0-9_.$-]+)");
        for (String line : function.split("\n")) {
            Matcher block = label.matcher(line);
            if (block.matches()) {
                current = block.group(1);
                require(successors.put(current, new HashSet<>()) == null, "unique CFG block " + current);
            } else if (current != null) {
                Matcher target = edge.matcher(line.split(";", 2)[0]);
                while (target.find()) successors.get(current).add(target.group(1));
            }
        }
        require(successors.containsKey("entry"), "parsed function CFG");
        Set<String> active = new HashSet<>();
        Set<String> done = new HashSet<>();
        for (String block : successors.keySet()) {
            if (cycle(block, successors, active, done)) return true;
        }
        return false;
    }

    static boolean cycle(String block, Map<String, Set<String>> successors, Set<String> active, Set<String> done) {
        require(successors.containsKey(block), "parsed CFG successor " + block);
        if (active.contains(block)) return true;
        if (done.contains(block)) return false;
        active.add(block);
        for (String target : successors.get(block)) {
            if (cycle(target, successors, active, done)) return true;
        }
        active.remove(block);
        done.add(block);
        return false;
    }

    static List<String> installations(String xml, String method) {
        Matcher matcher = Pattern.compile("<nmethod ([^>]+)/>").matcher(xml);
        List<String> ids = new ArrayList<>();
        while (matcher.find()) {
            String attributes = matcher.group(1);
            if (attributes.contains("method='" + Child.class.getName() + " " + method + " ")) {
                require(attributes.contains("compiler='jeandle'"), method + " installed by Jeandle");
                require(!attributes.contains("compile_kind='osr'"), method + " ordinary entry");
                ids.add(attribute(attributes, "compile_id"));
            }
        }
        return ids;
    }

    static String attribute(String attributes, String name) {
        Matcher value = Pattern.compile("(?:^|\\s)" + name + "='([^']*)'").matcher(attributes);
        require(value.find(), "XML attribute " + name + " in " + attributes);
        return value.group(1);
    }

    static void verifyRecovery(String output, String xml, List<String> installed, boolean anchors) {
        String first = window(output, RECOVERY + "#0");
        String second = window(output, RECOVERY + "#1");
        Matcher initial = Pattern.compile("loop anchor header=(\\d+) resume=(\\d+) open=1 capacity=(\\d+)").matcher(first);
        String resume = null;
        if (anchors) {
            require(initial.find(), "initial real open anchor");
            resume = initial.group(2);
            String header = initial.group(1);
            require(!initial.find(), "one canonical recovery anchor");
            require(second.contains("loop anchor header=" + header + " resume=" + resume + " open=0 capacity="),
                    "fresh compilation closes same canonical header/resume");
            require(!second.contains("open=1 capacity="), "fresh recovery permission remains closed");
        } else {
            require(!first.contains("loop anchor header=") && !second.contains("loop anchor header="), "anchors disabled");
        }
        int predicates = 0;
        boolean nullCheck = false;
        Matcher events = Pattern.compile("<uncommon_trap ([^>]*\\bcompile_id='[^']+'[^>]*)>([\\s\\S]*?)</uncommon_trap>").matcher(xml);
        while (events.find()) {
            String reason = attribute(events.group(1), "reason");
            String id = attribute(events.group(1), "compile_id");
            String scopes = events.group(2);
            if (reason.equals("profile_predicate")) {
                predicates++;
                require(anchors && id.equals(installed.get(0)), "predicate belongs to first installed compilation");
                require(attribute(events.group(1), "action").equals("reinterpret"), "predicate reinterpret recovery");
                require(scopes.contains("<jvms bci='" + resume + "' method='" + Child.class.getName() + " " + RECOVERY + " "),
                        "runtime predicate scope matches canonical resume");
                require(count(Pattern.compile("<jvms "), scopes) == 1, "root recovery scope");
                require(events.start() < xml.indexOf("<nmethod compile_id='" + installed.get(1) + "'"),
                        "actual predicate precedes fresh installation");
            } else if (reason.equals("null_check") && id.equals(installed.get(1))) {
                require(scopes.contains("method='" + Child.class.getName() + " " + RECOVERY + " "), "NPE belongs to fresh target");
                nullCheck = true;
            }
        }
        require(predicates == (anchors ? 1 : 0), "exact runtime predicate count without repeats");
        require(nullCheck, "actual null access after closure");
    }

    static class Child {
        static final WhiteBox WB = WhiteBox.getWhiteBox();
        static class Cell { int value; }

        static void compile(Method method, int sequence) {
            WB.deoptimizeMethod(method);
            require(!WB.isMethodCompiled(method), "deoptimized " + method);
            String identity = method.getName() + "#" + sequence;
            System.out.println("COMPILE_BEGIN " + identity);
            require(WB.enqueueMethodForCompilation(method, 4), "enqueue " + identity);
            require(WB.isMethodCompiled(method), "installed " + identity);
            require(WB.getMethodCompilationLevel(method) == 4, "ordinary level 4 " + identity);
            System.out.println("COMPILE_END " + identity);
        }

        static void matrix() throws Exception {
            for (String name : MATRIX) {
                Method method = Child.class.getDeclaredMethod(name, int.class);
                for (int i = 0; i < 100; i++) method.invoke(null, i);
                compile(method, 0);
                for (int seed : new int[] {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                    int expected = switch (name) {
                        case "testNested" -> seed + seed + 1;
                        case "testDeadInner" -> 0;
                        case "testLocked" -> seed + 3;
                        default -> (Integer.parseInt(name.substring(4)) - 1) ^ seed;
                    };
                    require((int) method.invoke(null, seed) == expected, name + " compiled semantics seed=" + seed);
                }
                require(WB.isMethodCompiled(method), name + " remains installed after execution");
                System.out.println("INSTALLED_EXECUTED " + name);
            }
            System.out.println("PEA_EXECUTED matrix");
        }

        static void recovery(boolean anchors) throws Exception {
            int[] array = {2, 3, 5, 7};
            for (int i = 0; i < 1000; i++) require(testVirtualRecovery(array, 4, 11) == 38, "training semantics");
            Method method = Child.class.getDeclaredMethod(RECOVERY, int[].class, int.class, int.class);
            compile(method, 0);
            require(testVirtualRecovery(array, 4, 11) == 38, "installed recovery semantics");
            int before = WB.getMethodTrapCount(method, "profile_predicate");
            WB.fullGC();
            require(testVirtualRecovery(null, 0, 11) == 23, "unused access preserves virtual state");
            require(WB.getMethodTrapCount(method, "profile_predicate") == before, "zero trips skip entry checks");
            // A conditional access can fail its speculative predicate without
            // triggering a Java null exception and making the check hot.
            require(testVirtualRecovery(null, 1, 11) == 23, "recover virtual object, array, and monitor");
            int recorded = WB.getMethodTrapCount(method, "profile_predicate");
            require(anchors ? recorded > before : recorded == before, "actual predicate feedback " + before + " -> " + recorded);
            compile(method, 1);
            for (int i = 0; i < 3; i++) {
                require(testVirtualRecovery(null, 0, 11) == 23, "closed unused-null semantics");
                require(testVirtualRecovery(array, 4, 11) == 38, "closed valid semantics");
            }
            require(WB.getMethodTrapCount(method, "profile_predicate") == recorded, "closed permission never repeats predicate");
            try {
                testVirtualRecovery(null, 2, 11);
                throw new AssertionError("missing NPE for actual Java access");
            } catch (NullPointerException expected) { }
            require(testVirtualRecovery(array, 4, 11) == 38, "monitor semantics after exception");
            require(WB.getMethodTrapCount(method, "profile_predicate") == recorded, "NPE does not reopen anchor");
            System.out.println("PEA_EXECUTED recovery");
        }

        static int testVirtualRecovery(int[] external, int n, int seed) {
            Cell cell = new Cell();
            int[] local = {seed, seed + 1};
            synchronized (cell) {
                for (int i = 0; i < n; i++) {
                    if (i != 0) cell.value += external[i];
                }
                return cell.value + local[0] + local[1];
            }
        }

        static int test63(int seed) {
            int[] array = new int[63];
            for (int i = 0; i < 63; i++) array[i] = i ^ seed;
            return array[62];
        }

        static int test64(int seed) {
            int[] array = new int[64];
            for (int i = 0; i < 64; i++) array[i] = i ^ seed;
            return array[63];
        }

        static int test65(int seed) {
            int[] array = new int[65];
            for (int i = 0; i < 65; i++) array[i] = i ^ seed;
            return array[64];
        }

        static int test79(int seed) {
            int[] array = new int[79];
            for (int i = 0; i < 79; i++) array[i] = i ^ seed;
            return array[78];
        }

        static int test80(int seed) {
            int[] array = new int[80];
            for (int i = 0; i < 80; i++) array[i] = i ^ seed;
            return array[79];
        }

        static int test81(int seed) {
            int[] array = new int[81];
            for (int i = 0; i < 81; i++) array[i] = i ^ seed;
            return array[80];
        }

        static int testNested(int seed) {
            int[] array = new int[4];
            for (int i = 0; i < 2; i++) {
                for (int j = 0; j < 4; j++) array[j] += seed + i;
            }
            return array[3];
        }

        static int testDeadInner(int seed) {
            int[] array = new int[4];
            for (int i = 0; i < 80; i++) {
                for (int j = 0; j < 0; j++) array[j] += seed + i;
            }
            return array[3];
        }

        static int testLocked(int seed) {
            Object lock = new Object();
            synchronized (lock) {
                int[] array = new int[4];
                for (int i = 0; i < 4; i++) array[i] = seed + i;
                return array[3];
            }
        }
    }
}
