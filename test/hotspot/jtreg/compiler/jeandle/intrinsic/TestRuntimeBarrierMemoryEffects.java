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
 * You should have received a copy of the GNU General Public License
 * version 2 along with this work; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Collector barriers preserve heap load reuse and ordered memory accesses
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm compiler.jeandle.intrinsic.TestRuntimeBarrierMemoryEffects
 */
package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestRuntimeBarrierMemoryEffects {
    private static final int MAX_LENGTH = 64;
    private static final Unsafe U = Unsafe.getUnsafe();
    private static final long COUNT = U.objectFieldOffset(Holder.class, "count");
    private static final long REF = U.objectFieldOffset(Holder.class, "reference");

    public static class Holder {
        int count;
        volatile int ordered;
        Object reference;
    }

    public static class Ops {
        public static int loop(Holder holder, Object update, int length) {
            int sum = 0;
            int end = Math.min(length, MAX_LENGTH);
            for (int i = 0; i < end; i++) {
                sum += holder.count;
                holder.reference = update;
            }
            return sum;
        }
        public static int store(Holder holder, Object update) {
            int before = holder.count;
            holder.reference = update;
            return before + holder.count;
        }
        public static int ordered(Holder holder, Object update) {
            int before = holder.ordered;
            holder.reference = update;
            return before + holder.ordered;
        }
        public static int exchange(Holder holder, Object update) {
            int before = holder.count;
            U.getAndSetReference(holder, REF, update);
            return before + holder.count;
        }
        public static int changed(Holder holder, Object update) {
            int before = holder.count;
            U.getAndAddInt(holder, COUNT, 1);
            holder.reference = update;
            return before + holder.count;
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean compressed : new boolean[] {true, false}) {
            for (String gc : new String[] {"G1", "Serial"}) {
                Path dump = Files.createTempDirectory("runtime-barrier-memory-");
                ProcessTools.executeCommand(ProcessTools.createLimitedTestJavaProcessBuilder(
                        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
                        "-Xbootclasspath/a:.", "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI",
                        "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xmx256m",
                        "-XX:+Use" + gc + "GC",
                        // Let the field load move across reference stores in a poll-free loop.
                        "-XX:JeandleLoopStripMiningIter=" + (MAX_LENGTH + 1),
                        "-XX:" + (compressed ? "+" : "-") + "UseCompressedOops",
                        "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dump,
                        "-XX:CompileCommand=compileonly," + Ops.class.getName() + "::*",
                        Runner.class.getName()))
                        .shouldHaveExitValue(0).shouldContain("RUNTIME-BARRIER-MEMORY-PASSED");
                for (Method method : Ops.class.getDeclaredMethods()) {
                    String before = body(dump, method, false);
                    String after = body(dump, method, true);
                    if (method.getName().equals("loop")) {
                        Asserts.assertEquals(countLoadsInStoreLoop(before), 1L,
                                "field load must reach the counted loop");
                        Asserts.assertEquals(countLoadsInStoreLoop(after), 0L,
                                "count load must leave the inner reference-store loop");
                        Asserts.assertEquals(countLoads(after), 1L);
                        continue;
                    }
                    Asserts.assertEquals(countLoads(before), 2L,
                            method + ": real pair of Java field loads must reach pipeline");
                    Asserts.assertEquals(countLoads(after), method.getName().equals("store") ? 1L : 2L,
                            method + ": reuse only unordered disjoint loads");
                    if (method.getName().equals("exchange")) {
                        Asserts.assertTrue(after.contains("atomicrmw xchg"));
                    } else if (method.getName().equals("changed")) {
                        Asserts.assertTrue(after.contains("atomicrmw add"));
                    }
                }
            }
        }
    }

    private static long countLoadsInStoreLoop(String body) {
        Map<String, StringBuilder> blocks = new HashMap<>();
        String block = "entry";
        blocks.put(block, new StringBuilder());
        Pattern label = Pattern.compile("^([^ :]+):.*");
        for (String line : body.split("\\n")) {
            Matcher match = label.matcher(line);
            if (match.matches()) {
                block = match.group(1);
                blocks.put(block, new StringBuilder());
            } else {
                blocks.get(block).append(line).append('\n');
            }
        }
        Map<String, Set<String>> edges = new HashMap<>();
        Pattern successor = Pattern.compile("label %([A-Za-z0-9_.$-]+)");
        for (var entry : blocks.entrySet()) {
            Set<String> targets = new HashSet<>();
            Matcher match = successor.matcher(entry.getValue());
            while (match.find()) targets.add(match.group(1));
            edges.put(entry.getKey(), targets);
        }
        Map<String, Set<String>> predecessors = new HashMap<>();
        for (String name : blocks.keySet()) predecessors.put(name, new HashSet<>());
        for (var edge : edges.entrySet()) {
            for (String target : edge.getValue()) {
                Asserts.assertTrue(predecessors.containsKey(target), "known CFG successor");
                predecessors.get(target).add(edge.getKey());
            }
        }
        Map<String, Set<String>> dominators = new HashMap<>();
        for (String name : blocks.keySet()) {
            dominators.put(name, name.equals("entry")
                    ? new HashSet<>(Set.of(name)) : new HashSet<>(blocks.keySet()));
        }
        boolean changed;
        do {
            changed = false;
            for (String name : blocks.keySet()) {
                if (name.equals("entry")) continue;
                Set<String> next = new HashSet<>(blocks.keySet());
                for (String pred : predecessors.get(name)) next.retainAll(dominators.get(pred));
                next.add(name);
                if (!next.equals(dominators.get(name))) {
                    dominators.put(name, next);
                    changed = true;
                }
            }
        } while (changed);
        List<Set<String>> loops = new ArrayList<>();
        for (var edge : edges.entrySet()) {
            for (String header : edge.getValue()) {
                if (!dominators.get(edge.getKey()).contains(header)) continue;
                Set<String> loop = new HashSet<>(Set.of(header));
                ArrayDeque<String> work = new ArrayDeque<>();
                if (loop.add(edge.getKey())) work.add(edge.getKey());
                while (!work.isEmpty()) {
                    for (String pred : predecessors.get(work.remove())) {
                        if (loop.add(pred)) work.add(pred);
                    }
                }
                loops.add(loop);
            }
        }
        Set<String> stores = new HashSet<>();
        for (var entry : blocks.entrySet()) {
            if (entry.getValue().toString().contains("store atomic ptr ")) stores.add(entry.getKey());
        }
        Asserts.assertFalse(stores.isEmpty(), "reference store must survive in the loop fixture");
        Set<String> innerBlocks = new HashSet<>();
        for (String store : stores) {
            // Serial's card marking can allow the entire loop to collapse.
            Set<String> inner = loops.stream().filter(loop -> loop.contains(store))
                    .min(Comparator.comparingInt(Set::size)).orElse(Set.of());
            innerBlocks.addAll(inner);
        }
        long loads = innerBlocks.stream().mapToLong(name -> countLoads(blocks.get(name).toString())).sum();
        return loads;
    }

    private static long countLoads(String body) {
        return body.lines().filter(line -> line.matches(".* = load atomic i32,.*")).count();
    }

    private static String body(Path directory, Method method, boolean optimized) throws Exception {
        String prefix = Ops.class.getName().replace('.', '_') + "_" + method.getName() + "_";
        Path dump;
        try (Stream<Path> files = Files.list(directory)) {
            dump = files.filter(path -> path.getFileName().toString().startsWith(prefix))
                    .filter(path -> path.toString().endsWith(".ll"))
                    .filter(path -> path.toString().endsWith("_optimized.ll") == optimized)
                    .max(Comparator.comparing(path -> path.getFileName().toString())).orElseThrow();
        }
        String symbol = Ops.class.getName().replace('.', '_') + "_" + method.getName() + "(";
        Matcher function = Pattern.compile("(?ms)^define [^\\n]*" + Pattern.quote(symbol)
                + "[^\\n]*\\{\\n(.*?)^}").matcher(Files.readString(dump));
        Asserts.assertTrue(function.find(), "compiled root function must exist: " + method);
        return function.group(1);
    }

    public static class Runner {
        private static void cases(Holder holder, Object update) {
            for (int i : new int[] {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
                holder.count = i;
                holder.ordered = i;
                for (int length : new int[] {-7, 0, 1, 7, 31, MAX_LENGTH + 1}) {
                    Asserts.assertEquals(Ops.loop(holder, update, length), i * Math.clamp(length, 0, MAX_LENGTH));
                }
                Asserts.assertEquals(Ops.store(holder, update), i + i);
                Asserts.assertSame(holder.reference, update);
                Asserts.assertEquals(Ops.ordered(holder, null), i + i);
                Asserts.assertNull(holder.reference);
                Asserts.assertEquals(Ops.exchange(holder, update), i + i);
                Asserts.assertSame(holder.reference, update);
                Asserts.assertEquals(Ops.changed(holder, null), i + i + 1);
                Asserts.assertEquals(holder.count, i + 1);
            }
        }
        public static void main(String[] args) throws Exception {
            Holder holder = new Holder();
            Object update = new Object();
            cases(holder, update);
            for (Method method : Ops.class.getDeclaredMethods()) {
                Asserts.assertTrue(WhiteBox.getWhiteBox().enqueueMethodForCompilation(method, 4));
                Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method), method.toString());
            }
            WhiteBox.getWhiteBox().fullGC();
            for (int i = 0; i < 20; i++) {
                cases(holder, new Object());
                WhiteBox.getWhiteBox().youngGC();
            }
            for (Method method : Ops.class.getDeclaredMethods()) {
                Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method), method.toString());
            }
            // A null holder can invalidate a hoisted loop predicate even on a zero-trip loop.
            Asserts.assertEquals(Ops.loop(null, update, 0), 0,
                    "zero-trip loop must not dereference a null holder");
            System.out.println("RUNTIME-BARRIER-MEMORY-PASSED");
        }
    }
}
