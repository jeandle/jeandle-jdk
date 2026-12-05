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
 * version 2 for more details (a copy of the License is included with the LICENSE file that
 * accompanied this work).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify common-case Unsafe reference and ordered/volatile accesses
 *          use runtime guards plus direct intrinsics instead of unconditional
 *          Java fallback calls.
 * @requires vm.bits == "64"
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *      -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeCommonCaseGuards*::*
 *      -XX:CompileCommand=dontinline,*TestUnsafeCommonCaseGuards*::*
 *      compiler.jeandle.intrinsic.TestUnsafeCommonCaseGuards
 */

package compiler.jeandle.intrinsic;

import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class TestUnsafeCommonCaseGuards {

    private static final Unsafe U = Unsafe.getUnsafe();
    private static final int INT_VALUE = 0x12345678;
    private static final Object REFERENCE_VALUE = new Object();

    static class Payload {
        int value;
        Object reference;
    }

    static int volatileGetInt(Payload base, long offset) {
        return U.getIntVolatile(base, offset);
    }

    static void volatilePutInt(Payload base, long offset, int value) {
        U.putIntVolatile(base, offset, value);
    }

    static int acquireGetInt(Payload base, long offset) {
        return U.getIntAcquire(base, offset);
    }

    static void releasePutInt(Payload base, long offset, int value) {
        U.putIntRelease(base, offset, value);
    }

    static Object plainGetReference(Payload base, long offset) {
        return U.getReference(base, offset);
    }

    static void plainPutReference(Payload base, long offset, Object value) {
        U.putReference(base, offset, value);
    }

    public static void main(String[] args) throws Exception {
        Payload payload = new Payload();
        long intOffset = U.objectFieldOffset(Payload.class.getDeclaredField("value"));
        long referenceOffset = U.objectFieldOffset(Payload.class.getDeclaredField("reference"));

        volatilePutInt(payload, intOffset, INT_VALUE);
        Asserts.assertEquals(volatileGetInt(payload, intOffset), INT_VALUE,
                "volatile int round-trip");
        Asserts.assertEquals(acquireGetInt(payload, intOffset), INT_VALUE,
                "acquire int round-trip");
        releasePutInt(payload, intOffset, INT_VALUE + 1);
        Asserts.assertEquals(volatileGetInt(payload, intOffset), INT_VALUE + 1,
                "release int round-trip");

        plainPutReference(payload, referenceOffset, REFERENCE_VALUE);
        Asserts.assertSame(plainGetReference(payload, referenceOffset), REFERENCE_VALUE,
                "plain reference round-trip");

        checkIR();
        System.out.println("TestUnsafeCommonCaseGuards PASSED");
    }

    private static void checkIR() throws Exception {
        checkVolatileInt();
        checkOrderedInt();
        checkReference();
    }

    private static void checkVolatileInt() throws Exception {
        String load = dumpFor("volatileGetInt");
        assertGuard(load, "unsafe_alignment_guard_fail");
        assertFound(load, "load atomic i32, .*seq_cst.*align 4",
                "volatile int direct load");
        assertNoNativeFallback(load, "Unsafe_getIntVolatile");

        String store = dumpFor("volatilePutInt");
        assertGuard(store, "unsafe_alignment_guard_fail");
        assertFound(store, "store atomic i32 .*release.*align 4",
                "volatile int direct store");
        assertFound(store, "fence seq_cst",
                "volatile int store fence");
        assertNoNativeFallback(store, "Unsafe_putIntVolatile");
    }

    private static void checkOrderedInt() throws Exception {
        String load = dumpFor("acquireGetInt");
        assertGuard(load, "unsafe_alignment_guard_fail");
        assertFound(load, "load atomic i32, .*acquire.*align 4",
                "acquire int direct load");
        assertNoNativeFallback(load, "Unsafe_getIntAcquire");

        String store = dumpFor("releasePutInt");
        assertGuard(store, "unsafe_alignment_guard_fail");
        assertFound(store, "store atomic i32 .*release.*align 4",
                "release int direct store");
        assertNoNativeFallback(store, "Unsafe_putIntRelease");
    }

    private static void checkReference() throws Exception {
        String load = dumpFor("plainGetReference");
        assertGuard(load, "unsafe_reference_null_guard_fail");
        Asserts.assertTrue(
                Pattern.compile(
                        "load atomic (ptr addrspace\\(3\\)|ptr addrspace\\(1\\)), .*unordered")
                        .matcher(load).find(),
                "plain reference direct load");
        assertNoNativeFallback(load, "Unsafe_getReference");

        String store = dumpFor("plainPutReference");
        assertGuard(store, "unsafe_reference_null_guard_fail");
        Asserts.assertTrue(
                Pattern.compile(
                        "store atomic (ptr addrspace\\(3\\)|ptr addrspace\\(1\\)) .*unordered")
                        .matcher(store).find(),
                "plain reference direct store");
        assertNoNativeFallback(store, "Unsafe_putReference");
    }

    private static void assertGuard(String dump, String failBlock) {
        Asserts.assertTrue(dump.contains(failBlock),
                "missing runtime guard fail block " + failBlock);
        Asserts.assertTrue(dump.contains("llvm.experimental.deoptimize"),
                "missing uncommon trap for " + failBlock);
    }

    private static void assertNoNativeFallback(String dump, String callee) {
        Asserts.assertFalse(dump.contains(callee + "("),
                "unexpected native fallback call " + callee);
    }

    private static void assertFound(String dump, String regex, String what) {
        Asserts.assertTrue(Pattern.compile(regex).matcher(dump).find(),
                "missing " + what + "; pattern: " + regex);
    }

    private static String dumpFor(String method) throws Exception {
        String prefix = TestUnsafeCommonCaseGuards.class.getName().replace('.', '_') +
                        "_" + method;
        try (Stream<Path> files = Files.list(Paths.get(System.getProperty("user.dir")))) {
            List<Path> candidates = files.filter(Files::isRegularFile)
                    .filter(path -> {
                        String name = path.getFileName().toString();
                        return name.startsWith(prefix) && name.endsWith(".ll") &&
                                !name.endsWith("_optimized.ll");
                    })
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            Asserts.assertFalse(candidates.isEmpty(), "missing IR dump for " + method);
            return Files.readAllLines(candidates.get(candidates.size() - 1)).stream()
                    .map(line -> line.replaceAll("\\s+", " ").trim())
                    .filter(line -> !line.isEmpty())
                    .collect(Collectors.joining("\n"));
        }
    }
}
