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
 * @summary Invariant array-store subtype checks leave the main loop and preserve failure state
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox jdk.test.whitebox.code.NMethod
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:JeandleLoopStripMiningIter=0
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=100000000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestInvariantArrayStoreChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestInvariantArrayStoreChecks::record
 *      compiler.jeandle.checks.TestInvariantArrayStoreChecks
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:JeandleLoopStripMiningIter=0
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=100000000 -XX:-JeandleDoPEA
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestInvariantArrayStoreChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestInvariantArrayStoreChecks::record
 *      compiler.jeandle.checks.TestInvariantArrayStoreChecks
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

public class TestInvariantArrayStoreChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    interface Marker { }
    static class Value implements Marker { }
    static class SubValue extends Value { }
    private static int effects;
    private static int completed;

    public static void testStore(Object[] array, Object value, int count) {
        for (int i = 0; i < count; i++) array[i] = value;
    }

    public static void testExact(String[] array, String value, int index) {
        array[index] = value;
    }

    private static void record(int i) {
        effects += i + 1;
    }

    public static void testSiblings(Object[] array, Object value, int count) {
        for (int i = 0; i < count; i++) array[i] = value;
        for (int i = 0; i < count; i++) record(i);
    }

    public static void testEffects(Object[] array, Object value, int count) {
        for (int i = 0; i < count; i++) {
            effects++;
            array[i] = value;
            completed++;
        }
    }

    private static Method install(String name) throws Exception {
        Method method = TestInvariantArrayStoreChecks.class.getMethod(
                name, Object[].class, Object.class, int.class);
        if (!WB.isMethodCompiled(method)) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "enqueue " + name);
        }
        Asserts.assertTrue(WB.isMethodCompiled(method), "installed ordinary target " + name);
        System.out.println("INVARIANT_STORE_INSTALLED " + name);
        return method;
    }

    private static void effectFailure(Object[] array, Object value, int count,
                                Class<? extends RuntimeException> exception,
                                int expectedEffects, int expectedCompleted) throws Exception {
        install("testEffects");
        effects = completed = 0;
        try {
            testEffects(array, value, count);
            throw new AssertionError("missing " + exception.getName());
        } catch (RuntimeException actual) {
            Asserts.assertEquals(actual.getClass(), exception, "exception precedence");
            Asserts.assertEquals(effects, expectedEffects, "effects before failing store");
            Asserts.assertEquals(completed, expectedCompleted, "completed prefix");
        }
    }

    private static Set<String> reachable(String start, Map<String, List<String>> edges) {
        Set<String> seen = new HashSet<>();
        List<String> work = new ArrayList<>();
        work.add(start);
        for (int i = 0; i < work.size(); i++) {
            String block = work.get(i);
            if (seen.add(block)) work.addAll(edges.getOrDefault(block, List.of()));
        }
        return seen;
    }

    private record InstalledStore(Method method, int compileId, long entry, Path dump) { }

    private static Set<Path> storeDumps(Method method) throws Exception {
        String prefix = TestInvariantArrayStoreChecks.class.getName().replace('.', '_') + "_" + method.getName() + "_";
        try (var paths = Files.list(Path.of(System.getProperty("user.dir")))) {
            return new HashSet<>(paths.filter(p -> p.getFileName().toString().startsWith(prefix)
                    && p.getFileName().toString().endsWith("_optimized.ll")).toList());
        }
    }

    private static InstalledStore freshStore(String label, Object[][] training,
                                              Object value, Object sub) throws Exception {
        Method method = TestInvariantArrayStoreChecks.class.getMethod(
                "testStore", Object[].class, Object.class, int.class);
        WB.deoptimizeMethod(method);
        WB.markMethodProfiled(method);
        WB.clearMethodState(method);
        for (int r = 0; r < 2000; r++) {
            for (int kind = 0; kind < training.length; kind++) {
                Object element = kind == 3 ? "training" : ((r & 1) == 0 ? value : sub);
                testStore(training[kind], element, 64);
            }
        }
        Asserts.assertFalse(WB.isMethodCompiled(method), "training remains interpreted");
        Set<Path> before = storeDumps(method);
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "fresh enqueue " + label);
        Asserts.assertTrue(WB.isMethodCompiled(method), "fresh ordinary target " + label);
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, "ordinary nmethod " + label);
        Set<Path> created = storeDumps(method);
        created.removeAll(before);
        Asserts.assertEquals(created.size(), 1, "one new testStore IR dump for " + label);
        Path dump = created.iterator().next();
        InstalledStore installed = new InstalledStore(method, code.compile_id, code.entry_point, dump);
        System.out.println("INVARIANT_STORE_CASE_INSTALLED case=" + label + " compile_id="
                + installed.compileId() + " entry=" + installed.entry() + " dump=" + dump);
        return installed;
    }

    private static void assertCurrent(InstalledStore installed) {
        NMethod current = NMethod.get(installed.method(), false);
        Asserts.assertNotNull(current, "case target remains installed before invocation");
        Asserts.assertEquals(current.compile_id, installed.compileId(), "case compile identity");
        Asserts.assertEquals(current.entry_point, installed.entry(), "case entry identity");
    }

    private static void storeFailure(InstalledStore installed, String label,
                                     Object[] array, Object value, int count,
                                     Class<? extends RuntimeException> exception,
                                     int prefix, Object untouched) {
        assertCurrent(installed);
        int traps = WB.getMethodTrapCount(installed.method());
        int arrays = WB.getMethodTrapCount(installed.method(), "array_check");
        int ranges = WB.getMethodTrapCount(installed.method(), "range_check");
        try {
            testStore(array, value, count);
            throw new AssertionError("missing " + exception.getName());
        } catch (RuntimeException actual) {
            Asserts.assertEquals(actual.getClass(), exception, "testStore exception precedence " + label);
        }
        Asserts.assertTrue(WB.getMethodTrapCount(installed.method()) > traps,
                "testStore entered a compiled deoptimization path " + label);
        if (exception == ArrayStoreException.class) {
            Asserts.assertTrue(WB.getMethodTrapCount(installed.method(), "array_check") > arrays,
                    "moved subtype predicate failure executed");
        } else if (exception == ArrayIndexOutOfBoundsException.class) {
            Asserts.assertTrue(WB.getMethodTrapCount(installed.method(), "range_check") > ranges,
                    "compiled checked fallback executed");
        }
        if (array != null) {
            for (int i = 0; i < array.length; i++) {
                Asserts.assertTrue(array[i] == (i < prefix ? value : untouched),
                        "testStore failure prefix and untouched suffix " + label + " at " + i);
            }
        }
        System.out.println("INVARIANT_STORE_CASE_FAILED case=" + label + " compile_id="
                + installed.compileId() + " dump=" + installed.dump() + " exception=" + exception.getSimpleName()
                + " traps=" + traps + "->" + WB.getMethodTrapCount(installed.method())
                + " array_check=" + arrays + "->" + WB.getMethodTrapCount(installed.method(), "array_check")
                + " range_check=" + ranges + "->" + WB.getMethodTrapCount(installed.method(), "range_check")
                + " prefix=" + prefix);
    }

    private static void assertContents(Object[] array, Object value, int count, String target) {
        for (int i = 0; i < array.length; i++) {
            Asserts.assertTrue(array[i] == (i < count ? value : null), target + " prefix/tail at " + i);
        }
    }

    // The @run flags select SerialGC without strip mining for this final-IR shape.
    // Find actual cyclic reference-store regions with only their latch branch.
    // Counting the whole method would include the required checked fallback.
    private static void assertUncheckedStoreLoop(Path dump) throws Exception {
        String ir = Files.readString(dump);
        Matcher definition = Pattern.compile("(?m)^define .*\\.root[^\\n]*\\n").matcher(ir);
        Asserts.assertTrue(definition.find(), "ordinary optimized root in " + dump);
        Asserts.assertFalse(definition.group().contains("__jeandle_osr"), "ordinary dump " + dump);
        String root = ir.substring(definition.end(), ir.indexOf("\n}", definition.end()));
        Pattern label = Pattern.compile("^([a-zA-Z0-9_.$-]+):");
        Pattern edge = Pattern.compile("label %([a-zA-Z0-9_.$-]+)");
        Map<String, List<String>> blocks = new HashMap<>();
        Map<String, List<String>> edges = new HashMap<>();
        String current = null;
        String entry = null;
        for (String line : root.split("\n")) {
            Matcher match = label.matcher(line);
            if (match.find()) {
                current = match.group(1);
                if (entry == null) entry = current;
                blocks.put(current, new ArrayList<>());
                edges.put(current, new ArrayList<>());
            } else if (current != null) {
                blocks.get(current).add(line.trim());
                Matcher successor = edge.matcher(line);
                while (successor.find()) edges.get(current).add(successor.group(1));
            }
        }
        Set<String> live = reachable(entry, edges);
        int mainLoops = 0;
        for (String block : live) {
            if (blocks.get(block).stream().noneMatch(line -> line.startsWith("store atomic ptr addrspace("))) continue;
            Set<String> forward = reachable(block, edges);
            Set<String> cycle = new HashSet<>();
            for (String other : forward) {
                if (reachable(other, edges).contains(block)) cycle.add(other);
            }
            boolean cyclic = edges.get(block).stream().anyMatch(next -> reachable(next, edges).contains(block));
            // A zero strip-mining interval retains the poll in a long store
            // loop. Its request edge can enter the handler on every iteration.
            boolean otherCall = cycle.stream().flatMap(b -> blocks.get(b).stream())
                    .anyMatch(line -> line.contains("@llvm.experimental.gc.statepoint")
                            && !line.contains("@safepoint_handler,"));
            long branches = cycle.stream().filter(b ->
                    blocks.get(b).stream().anyMatch(line -> line.startsWith("br i1 "))
                    && !(blocks.get(b).stream().anyMatch(line -> line.contains("load volatile i64, ptr addrspace(2)"))
                            && edges.get(b).stream().anyMatch(succ -> blocks.get(succ).stream()
                                    .anyMatch(line -> line.contains("@llvm.experimental.gc.statepoint")
                                            && line.contains("@safepoint_handler,"))))).count();
            if (cyclic && !otherCall) {
                Asserts.assertEquals(branches, 1L, "main store loop must have only its latch and poll: " + block);
                mainLoops++;
            }
        }
        Asserts.assertTrue(mainLoops > 0, "reachable reference-store main loop containing only its latch and polling test");
    }

    private static void checkExactStore() throws Exception {
        Method method = TestInvariantArrayStoreChecks.class.getMethod(
                "testExact", String[].class, String.class, int.class);
        String[] array = {"before"};
        Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4));
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code);
        Asserts.assertTrue("jeandle".equalsIgnoreCase(code.compiler));
        FileCheck ir = new FileCheck(System.getProperty("user.dir"), method, true);
        ir.selectFunction("define .*TestInvariantArrayStoreChecks_testExact\\(");
        ir.checkPatternAnywhere("store atomic ptr addrspace");
        ir.checkNot("element_klass");
        ir.checkNot("check_subtype");
        ir.checkNot("array_store_check_fail");
        testExact(array, "after", 0);
        Asserts.assertEquals(array[0], "after");
        testExact(array, null, 0);
        Asserts.assertNull(array[0]);
        Asserts.assertEquals(NMethod.get(method, false).compile_id, code.compile_id);
        try {
            testExact(array, "invalid", 1);
            throw new AssertionError("missing bounds exception");
        } catch (ArrayIndexOutOfBoundsException expected) {
            Asserts.assertNull(array[0]);
        }
        try {
            testExact(null, null, 1);
            throw new AssertionError("missing null exception");
        } catch (NullPointerException expected) {
            // Receiver null check precedes the index check.
        }
    }

    private static void checkSiblings(Object[][] arrays, Object sub) throws Exception {
        Method method = TestInvariantArrayStoreChecks.class.getMethod(
                "testSiblings", Object[].class, Object.class, int.class);
        WB.markMethodProfiled(method);
        WB.clearMethodState(method);
        for (int r = 0; r < 2000; r++) {
            for (int k = 0; k < arrays.length; k++) {
                testSiblings(arrays[k], k == 3 ? "train" : sub, 64);
            }
        }
        WB.deoptimizeMethod(method);
        Set<Path> before = storeDumps(method);
        install("testSiblings");
        Set<Path> created = storeDumps(method);
        created.removeAll(before);
        Asserts.assertEquals(created.size(), 1);
        assertUncheckedStoreLoop(created.iterator().next());
        NMethod code = NMethod.get(method, false);
        Asserts.assertTrue("jeandle".equalsIgnoreCase(code.compiler));
        effects = 0;
        Value[] dst = new Value[65];
        testSiblings(null, null, 0);
        testSiblings(dst, sub, 64);
        assertContents(dst, sub, 64, "testSiblings");
        Asserts.assertEquals(effects, 65 * 64 / 2);
        Asserts.assertEquals(NMethod.get(method, false).compile_id, code.compile_id);
        effects = 0;
        try {
            testSiblings(new String[1], sub, 2);
            throw new AssertionError("missing array store exception");
        } catch (ArrayStoreException expected) {
            Asserts.assertEquals(effects, 0);
        }
    }

    public static void main(String[] args) throws Exception {
        Value value = new Value();
        Value sub = new SubValue();
        Object[][] arrays = {new Object[4096], new Value[4096], new Marker[4096], new String[4096]};
        checkExactStore();
        checkSiblings(arrays, sub);
        for (String name : new String[] {"testStore", "testEffects"}) {
            WB.markMethodProfiled(TestInvariantArrayStoreChecks.class.getMethod(
                    name, Object[].class, Object.class, int.class));
        }
        for (int r = 0; r < 6000; r++) {
            for (int kind = 0; kind < arrays.length; kind++) {
                Object element = kind == 3 ? "value" : ((r & 1) == 0 ? value : sub);
                testStore(arrays[kind], element, 64);
                testEffects(arrays[kind], element, 64);
            }
        }
        InstalledStore valid = freshStore("valid", arrays, value, sub);
        Method store = valid.method();
        Method effect = install("testEffects");
        for (int n : new int[] {0, 1, 8, 64, 4096}) {
            for (int kind = 0; kind < arrays.length; kind++) {
                Object element = kind == 3 ? "after" : sub;
                Arrays.fill(arrays[kind], null);
                assertCurrent(valid);
                testStore(arrays[kind], element, n);
                assertCurrent(valid);
                assertContents(arrays[kind], element, n, "testStore");
                Arrays.fill(arrays[kind], null);
                effects = completed = 0;
                testEffects(arrays[kind], element, n);
                Asserts.assertEquals(effects, n);
                Asserts.assertEquals(completed, n);
                assertContents(arrays[kind], element, n, "testEffects");
            }
        }
        Asserts.assertTrue(WB.isMethodCompiled(store), "valid store remains installed");
        Asserts.assertTrue(WB.isMethodCompiled(effect), "valid effects remain installed");
        System.out.println("INVARIANT_STORE_VALID_EXECUTED zero/short/long/interface/subclass");
        assertUncheckedStoreLoop(valid.dump());
        assertCurrent(valid);
        for (int n : new int[] {0, -1, Integer.MIN_VALUE}) {
            testStore(null, value, n);
            effects = completed = 0;
            testEffects(null, value, n);
            Asserts.assertEquals(effects, 0);
            Asserts.assertEquals(completed, 0);
        }
        InstalledStore nullCase = freshStore("null", arrays, value, sub);
        assertUncheckedStoreLoop(nullCase.dump());
        storeFailure(nullCase, "null", null, value, 1, NullPointerException.class, 0, null);

        InstalledStore empty = freshStore("empty-before-type", arrays, value, sub);
        assertUncheckedStoreLoop(empty.dump());
        storeFailure(empty, "empty-before-type", new String[0], value, 1,
                ArrayIndexOutOfBoundsException.class, 0, null);

        InstalledStore incompatible = freshStore("incompatible", arrays, value, sub);
        assertUncheckedStoreLoop(incompatible.dump());
        String[] unchanged = new String[8];
        Arrays.fill(unchanged, "before");
        storeFailure(incompatible, "incompatible", unchanged, value, 1,
                ArrayStoreException.class, 0, "before");

        InstalledStore prefixCase = freshStore("prefix", arrays, value, sub);
        assertUncheckedStoreLoop(prefixCase.dump());
        Value[] prefix = new Value[8];
        storeFailure(prefixCase, "prefix", prefix, sub, 9,
                ArrayIndexOutOfBoundsException.class, 8, null);

        InstalledStore emptyNull = freshStore("empty-null-value", arrays, value, sub);
        assertUncheckedStoreLoop(emptyNull.dump());
        storeFailure(emptyNull, "empty-null-value", new String[0], null, 1,
                ArrayIndexOutOfBoundsException.class, 0, null);

        InstalledStore nullableCase = freshStore("null-value", arrays, value, sub);
        assertUncheckedStoreLoop(nullableCase.dump());
        assertCurrent(nullableCase);
        String[] nullable = {"before"};
        testStore(nullable, null, 1);
        Asserts.assertNull(nullable[0], "compiled null-value store");
        assertCurrent(nullableCase);
        System.out.println("INVARIANT_STORE_CASE_VALID case=null-value compile_id=" + nullableCase.compileId());

        effectFailure(null, value, 1, NullPointerException.class, 1, 0);
        effectFailure(new String[0], value, 1, ArrayIndexOutOfBoundsException.class, 1, 0);
        effectFailure(new String[1], value, 1, ArrayStoreException.class, 1, 0);
        Value[] effectPrefix = new Value[8];
        effectFailure(effectPrefix, sub, 9, ArrayIndexOutOfBoundsException.class, 9, 8);
        for (Object element : effectPrefix) Asserts.assertTrue(element == sub, "testEffects prefix");
        effectFailure(new String[0], null, 1, ArrayIndexOutOfBoundsException.class, 1, 0);
        System.out.println("INVARIANT_STORE_FAILURE_EXECUTED null/bounds/type/order/effects/prefix PASS");
    }
}
