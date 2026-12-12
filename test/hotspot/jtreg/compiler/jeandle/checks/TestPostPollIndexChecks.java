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
 * @summary Post-poll invariant indices preserve range failures and partial exception state
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:JeandleLoopStripMiningIter=8192 -XX:-UseOnStackReplacement
 *      -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestPostPollIndexChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestPostPollIndexChecks::mutate
 *      compiler.jeandle.checks.TestPostPollIndexChecks
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:JeandleLoopStripMiningIter=8192 -XX:-UseOnStackReplacement
 *      -XX:-JeandleDoPEA -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestPostPollIndexChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestPostPollIndexChecks::mutate
 *      compiler.jeandle.checks.TestPostPollIndexChecks
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import jdk.test.whitebox.WhiteBox;

public class TestPostPollIndexChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    static class Holder { int offset; }
    static int calls;
    static int partial;

    public static int testOffset(int[] array, Holder holder, int count) {
        int n = Math.min(4096, Math.min(count, array.length));
        int sum = 0;
        for (int i = 0; i < n; ++i) sum += array[i + holder.offset];
        return sum;
    }

    public static int testMutating(int[] array, Holder holder, int count, int trigger, int next) {
        int n = Math.min(4096, Math.min(count, array.length));
        int sum = 0;
        for (int i = 0; i < n; ++i) {
            mutate(holder, i, trigger, next);
            sum += array[i + holder.offset];
            partial = sum;
        }
        return sum;
    }

    static void mutate(Holder holder, int i, int trigger, int next) {
        ++calls;
        if (i == trigger) holder.offset = next;
    }

    static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    static Method compile(String name, Class<?>... types) throws Exception {
        Method method = TestPostPollIndexChecks.class.getDeclaredMethod(name, types);
        if (!WB.isMethodCompiled(method)) {
            check(WB.enqueueMethodForCompilation(method, 4), "enqueue " + name);
        }
        check(WB.isMethodCompiled(method), "installed " + name);
        check(WB.getMethodCompilationLevel(method) == 4, "level " + name);
        return method;
    }

    public static void main(String[] args) throws Exception {
        int[] array = new int[4096];
        for (int i = 0; i < array.length; ++i) array[i] = i + 1;
        Holder holder = new Holder();
        for (int i = 0; i < 20000; ++i) {
            check(testOffset(array, holder, 64) == 2080, "stable training");
            check(testMutating(array, holder, 64, -1, 0) == 2080, "callback training");
        }
        compile("testOffset", int[].class, Holder.class, int.class);
        compile("testMutating", int[].class, Holder.class, int.class, int.class, int.class);
        for (int n : new int[] {0, 1, 7, 8, 9, 64, 4096}) {
            holder.offset = 0;
            check(testOffset(array, holder, n) == n * (n + 1) / 2, "stable n=" + n);
        }
        CheckLoopShape.assertVersioned(compile("testOffset", int[].class, Holder.class, int.class));
        holder.offset = 1;
        check(testOffset(array, holder, 64) == 2144, "changed invariant");
        holder.offset = 0;
        calls = partial = 0;
        check(testMutating(array, holder, 64, 3, 1) == 2141, "callback nonfailure");
        check(calls == 64 && partial == 2141 && holder.offset == 1, "callback state");
        for (int next : new int[] {-4, 4096, Integer.MAX_VALUE}) {
            holder.offset = calls = partial = 0;
            compile("testMutating", int[].class, Holder.class, int.class, int.class, int.class);
            try {
                testMutating(array, holder, 64, 3, next);
                throw new AssertionError("missing range failure");
            } catch (ArrayIndexOutOfBoundsException expected) {
                check(calls == 4 && partial == 6 && holder.offset == next, "partial failure state");
            }
        }
        for (int offset : new int[] {1, -1, 4096, Integer.MAX_VALUE}) {
            holder.offset = offset;
            int count = offset == 1 ? 4096 : 64;
            int index = offset == 1 ? 4096 : offset;
            compile("testOffset", int[].class, Holder.class, int.class);
            Method method = TestPostPollIndexChecks.class.getDeclaredMethod(
                    "testOffset", int[].class, Holder.class, int.class);
            Object[] code = WB.getNMethod(method, false);
            check(code != null, "installed before failure");
            System.out.println("OFFSET_EXPECT_FAILURE compile_id=" + code[3] + " entry=" + code[4]
                    + " offset=" + offset + " count=" + count + " index=" + index);
            try {
                testOffset(array, holder, count);
                throw new AssertionError("missing stable-offset range failure");
            } catch (ArrayIndexOutOfBoundsException expected) {
                check(expected.getMessage().startsWith("Index " + index + " out of bounds"),
                        "exact failed index: " + expected);
            }
        }
        holder.offset = 0;
        check(testOffset(array, null, 0) == 0, "unused holder");
        try {
            testOffset(null, holder, 0);
            throw new AssertionError("missing initial length null failure");
        } catch (NullPointerException expected) { }
        System.out.println("POST_POLL_INDEX_EXECUTED stable=0,1,7,8,9,64,4096 changed=1 callback=stable,negative,overflow,large partial=6 calls=4");
    }
}
