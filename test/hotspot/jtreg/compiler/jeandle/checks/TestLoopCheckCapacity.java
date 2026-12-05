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
 * @summary Loop-entry trap capacity distinguishes records, full snapshots, and stale permissions
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run driver/timeout=300 compiler.jeandle.checks.TestLoopCheckCapacity
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;

public class TestLoopCheckCapacity {
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            Child.run(args[0].equals("existing"));
            return;
        }
        for (String mode : List.of("snapshot", "existing")) {
            Path directory = Files.createTempDirectory(Path.of(".").toAbsolutePath(), "capacity-" + mode);
            String child = Child.class.getName();
            ProcessBuilder builder = ProcessTools.createTestJavaProcessBuilder(
                    "-XX:+UnlockExperimentalVMOptions", "-XX:+UnlockDiagnosticVMOptions",
                    "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:" + System.getProperty("user.dir"),
                    "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                    "-XX:CompileThreshold=10000", "-XX:SpecTrapLimitExtraEntries=0",
                    "-XX:-JeandleSpeculativeNullChecks",
                    "-XX:JeandleLLVMOptions=-unroll-allow-peeling=false",
                    "-XX:+LogCompilation", "-XX:LogFile=hotspot.xml",
                    "-Xlog:jeandle=debug:file=jeandle.log",
                    "-XX:CompileCommand=compileonly," + child + "::wrapper*",
                    "-XX:CompileCommand=inline," + child + "::target",
                    TestLoopCheckCapacity.class.getName(), mode);
            builder.directory(directory.toFile());
            new OutputAnalyzer(builder.start()).shouldHaveExitValue(0)
                    .shouldContain("CAPACITY_" + mode + "_CONVERGED");
            String log = Files.readString(directory.resolve("hotspot.xml"));
            require(log.contains("compiler='jeandle'"), "Jeandle installed methods");
            require(log.matches("(?s).*<uncommon_trap[^>]*reason='profile_predicate'[^>]*action='reinterpret'[^>]*>\\s*"
                    + "<jvms bci='[0-9]+' method='[^']*\\$Child target [^']*'[^>]*/>\\s*"
                    + "<jvms bci='4' method='[^']*\\$Child wrapperA [^']*'[^>]*/>.*"),
                    "predicate recovery belongs to inlinee and compiled caller");
            require(log.contains("<missing_mdp") == mode.equals("snapshot"),
                    "stale snapshot alone must lose its trap record");
        }
    }

    static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    static class Child {
        static final WhiteBox WB = WhiteBox.getWhiteBox();
        static class Box { int value = 7; }
        static class Node { Node next; boolean run; boolean use; }
        static int target(int which, Box[] boxes, Node node, int[] array) {
            int seed;
            switch (which) {
                case 0: seed = boxes[0].value; break;
                case 1: seed = boxes[1].value; break;
                case 2: seed = boxes[2].value; break;
                case 3: seed = boxes[3].value; break;
                case 4: seed = boxes[4].value; break;
                case 5: seed = boxes[5].value; break;
                case 6: seed = boxes[6].value; break;
                case 7: seed = boxes[7].value; break;
                case 8: seed = boxes[8].value; break;
                case 9: seed = boxes[9].value; break;
                case 10: seed = boxes[10].value; break;
                case 11: seed = boxes[11].value; break;
                case 12: seed = boxes[12].value; break;
                case 13: seed = boxes[13].value; break;
                case 14: seed = boxes[14].value; break;
                case 15: seed = boxes[15].value; break;
                default: seed = 0;
            }
            Node start = node;
            int sum = seed;
            while (node.run) {
                if (node.use) sum += array[0];
                node = node.next;
            }
            node = start;
            while (node.run) {
                if (node.use) sum += array[0];
                node = node.next;
            }
            return sum;
        }
        static int wrapperA(int which, Box[] boxes, Node node, int[] array) { return target(which, boxes, node, array); }
        static int wrapperB(int which, Box[] boxes, Node node, int[] array) { return target(which, boxes, node, array); }

        static List<String> compile(Method method) throws Exception {
            Path log = Path.of("jeandle.log");
            long previous = Files.exists(log) ? Files.readAllLines(log).stream()
                    .filter(line -> line.contains("loop anchor header=")).count() : 0;
            WB.deoptimizeMethod(method);
            require(WB.enqueueMethodForCompilation(method, 4), "enqueue " + method);
            require(WB.isMethodCompiled(method), "installed " + method);
            List<String> anchors = Files.readAllLines(log).stream()
                    .filter(line -> line.contains("loop anchor header=")).toList();
            require(anchors.size() == previous + 2, "this compilation queried both inlinee headers");
            List<String> fresh = anchors.subList((int) previous, anchors.size());
            require(fresh.get(0).contains("header=276 resume=276 "), "first inlinee header: " + fresh);
            require(fresh.get(1).contains("header=309 resume=309 "), "second inlinee header: " + fresh);
            return fresh;
        }

        static void state(String anchor, int open, int capacity) {
            require(anchor.contains("open=" + open + " capacity=" + capacity), anchor);
        }

        static Node chain(boolean active) {
            Node last = new Node();
            for (int i = 0; i < 4; i++) {
                Node node = new Node();
                node.run = true;
                node.use = active && (i & 1) == 0;
                node.next = last;
                last = node;
            }
            return last;
        }

        static void run(boolean existing) throws Exception {
            Box[] boxes = new Box[16];
            for (int i = 0; i < boxes.length; i++) {
                boxes[i] = new Box();
            }
            Node used = chain(true);
            Node unused = chain(false);
            int[] array = {7};
            for (int i = 0; i < 6000; i++) {
                require(target(i & 15, boxes, used, array) == 35, "training semantics");
            }
            Method target = Child.class.getDeclaredMethod("target", int.class, Box[].class, Node.class, int[].class);
            Method a = Child.class.getDeclaredMethod("wrapperA", int.class, Box[].class, Node.class, int[].class);
            Method b = Child.class.getDeclaredMethod("wrapperB", int.class, Box[].class, Node.class, int[].class);
            List<String> initial = compile(a);
            initial.forEach(anchor -> state(anchor, 1, 2));
            require(WB.getMethodData(target) != 0, "real shared inlinee MDO");
            require(WB.getMethodTrapCount(target, "profile_predicate") == 0, "initial predicate history");
            if (existing) {
                require(wrapperA(0, boxes, unused, null) == 7, "recorded predicate semantics");
                require(WB.getMethodTrapCount(target, "profile_predicate") > 0, "recorded predicate event");
                List<String> recorded = compile(a);
                state(recorded.get(0), 0, 1);
                state(recorded.get(1), 1, 2);
            }
            int predicates = WB.getMethodTrapCount(target, "profile_predicate");
            boolean full = false;
            for (int i = 0; i <= boxes.length; i++) {
                List<String> snapshot = compile(b);
                if (snapshot.get(1).contains("capacity=0")) {
                    state(snapshot.get(0), 0, existing ? 1 : 0);
                    state(snapshot.get(1), 0, 0);
                    full = true;
                    break;
                }
                require(i < boxes.length, "ordinary extra slots must fill");
                Box saved = boxes[i];
                boxes[i] = null;
                try {
                    wrapperB(i, boxes, used, array);
                    throw new AssertionError("missing null exception");
                } catch (NullPointerException expected) {
                    boxes[i] = saved;
                }
                require(WB.getMethodTrapCount(target, "profile_predicate") == predicates,
                        "null reasons alone fill remaining slots");
            }
            require(full && WB.getMethodTrapCount(target, "null_check") > 0, "real full snapshot");
            if (!existing) {
                require(WB.isMethodCompiled(a), "old snapshot remains installed");
                require(wrapperA(0, boxes, unused, null) == 7, "stale permission semantics");
                require(WB.getMethodTrapCount(target, "profile_predicate") > predicates,
                        "stale snapshot causes actual predicate event");
                compile(a).forEach(anchor -> state(anchor, 0, 0));
            } else {
                List<String> fresh = compile(a);
                state(fresh.get(0), 0, 1);
                state(fresh.get(1), 0, 0);
            }
            predicates = WB.getMethodTrapCount(target, "profile_predicate");
            require(wrapperA(0, boxes, unused, null) == 7, "closed permission semantics");
            require(WB.getMethodTrapCount(target, "profile_predicate") == predicates,
                    "fresh compilation does not reopen permission");
            System.out.println("CAPACITY_" + (existing ? "existing" : "snapshot") + "_CONVERGED");
        }
    }
}
