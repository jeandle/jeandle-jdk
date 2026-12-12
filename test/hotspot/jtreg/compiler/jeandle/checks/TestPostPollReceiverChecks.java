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
 * @summary Revisited array checks preserve field mutation and partial exception state
 * @library /test/lib /
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:LoopStripMiningIter=0 -XX:-UseOnStackReplacement
 *      -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestPostPollReceiverChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestPostPollReceiverChecks::mutate
 *      compiler.jeandle.checks.TestPostPollReceiverChecks
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:+UseSerialGC -XX:LoopStripMiningIter=0 -XX:-UseOnStackReplacement
 *      -XX:-JeandleDoPEA -XX:-OmitStackTraceInFastThrow
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestPostPollReceiverChecks::test*
 *      -XX:CompileCommand=dontinline,compiler.jeandle.checks.TestPostPollReceiverChecks::mutate
 *      compiler.jeandle.checks.TestPostPollReceiverChecks
 */
package compiler.jeandle.checks;

import java.lang.reflect.Method;
import java.util.Arrays;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestPostPollReceiverChecks {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static int calls;
    private static int partial;
    private static int[] replacement;

    static final class Holder {
        int[] values;
        Holder(int[] values) { this.values = values; }
    }

    public static int testReverse(Holder holder) {
        int sum = 0;
        for (int i = holder.values.length - 1; i >= 0; i--) {
            sum += holder.values[i];
        }
        return sum;
    }

    private static void mutate(Holder holder, int index, int trigger) {
        calls++;
        if (index == trigger) holder.values = replacement;
    }

    public static int testMutating(Holder holder, int trigger) {
        int sum = 0;
        for (int i = holder.values.length - 1; i >= 0; i--) {
            mutate(holder, i, trigger);
            sum += holder.values[i];
            partial = sum;
        }
        return sum;
    }

    private static void compile(String name, Class<?>... parameters) throws Exception {
        Method method = TestPostPollReceiverChecks.class.getDeclaredMethod(name, parameters);
        if (!WB.isMethodCompiled(method)) {
            Asserts.assertTrue(WB.enqueueMethodForCompilation(method, 4), "enqueue " + name);
        }
        Asserts.assertTrue(WB.isMethodCompiled(method), "installed ordinary Jeandle " + name);
    }

    private static int[] ones(int size) {
        int[] array = new int[size];
        Arrays.fill(array, 1);
        return array;
    }

    private static void failure(int[] next, Class<? extends Throwable> expected) throws Exception {
        Holder holder = new Holder(ones(16));
        replacement = next;
        calls = partial = 0;
        compile("testMutating", Holder.class, int.class);
        try {
            testMutating(holder, 11);
            throw new AssertionError("missing " + expected.getName());
        } catch (RuntimeException caught) {
            Asserts.assertTrue(expected.isInstance(caught), caught.toString());
            Asserts.assertEquals(calls, 5, "callback runs before the failing access");
            Asserts.assertEquals(partial, 4, "only completed accesses contribute");
            Asserts.assertTrue(holder.values == next, "mutation survives exception recovery");
        }
    }

    public static void main(String[] args) throws Exception {
        Holder holder = new Holder(ones(16));
        for (int i = 0; i < 20000; i++) {
            Asserts.assertEquals(testReverse(holder), 16);
            Asserts.assertEquals(testMutating(holder, -1), 16);
        }
        compile("testReverse", Holder.class);
        compile("testMutating", Holder.class, int.class);
        for (int size : new int[] {0, 1, 7, 8, 9, 64, 4096}) {
            holder.values = ones(size);
            Asserts.assertEquals(testReverse(holder), size);
        }
        holder.values = ones(16);
        replacement = new int[16];
        Arrays.fill(replacement, 2);
        calls = partial = 0;
        Asserts.assertEquals(testMutating(holder, 11), 28, "each access sees the current field");
        Asserts.assertEquals(calls, 16);
        Asserts.assertEquals(partial, 28);
        holder.values = new int[0];
        calls = 0;
        Asserts.assertEquals(testMutating(holder, 0), 0);
        Asserts.assertEquals(calls, 0, "empty loop does not run the callback");
        failure(null, NullPointerException.class);
        failure(new int[0], ArrayIndexOutOfBoundsException.class);
        failure(new int[11], ArrayIndexOutOfBoundsException.class);
        compile("testReverse", Holder.class);
        holder.values = null;
        try {
            testReverse(holder);
            throw new AssertionError("missing initial null failure");
        } catch (NullPointerException expected) { }
        System.out.println("POST_POLL_RECEIVER_EXECUTED stable=0,1,7,8,9,64,4096 mutation=nonnull,null,empty,short");
    }
}
