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
 * @summary Check field-based array reductions and recovery at poll batch boundaries
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:CompileThreshold=100000000 -XX:-UseOnStackReplacement -XX:+UseG1GC
 *      -XX:JeandleLoopStripMiningIter=1000
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestBatchFieldLimits::test*
 *      compiler.jeandle.checks.TestBatchFieldLimits
 */

package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

public class TestBatchFieldLimits {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    private int n;
    private int[] values;

    public int testInt() {
        int sum = 0;
        for (int i = 0; i < n; ++i) sum += values[i];
        return sum;
    }

    public int testLong() {
        int sum = 0;
        for (long i = 0; i < n; ++i) sum += values[(int) i];
        return sum;
    }

    private static int installed(Method method) {
        NMethod code = NMethod.get(method, false);
        if (code == null || !"jeandle".equalsIgnoreCase(code.compiler)) {
            throw new AssertionError("Missing ordinary Jeandle compilation for " + method);
        }
        return code.compile_id;
    }

    private void check(int length) {
        n = length;
        int expected = 0;
        for (int i = 0; i < length; ++i) expected += values[i];
        if (testInt() != expected || testLong() != expected) {
            throw new AssertionError("Wrong sum for " + length);
        }
    }

    private void run() throws Exception {
        values = new int[3001];
        for (int i = 0; i < values.length; ++i) values[i] = i * 1_000_003 + 7;
        for (int i = 0; i < 4096; ++i) check(i % 2 == 0 ? 2001 : 0);
        Method[] methods = { getClass().getMethod("testInt"), getClass().getMethod("testLong") };
        int[] ids = new int[methods.length];
        for (int i = 0; i < methods.length; ++i) {
            Method method = methods[i];
            if (!WB.enqueueMethodForCompilation(method, 4)) throw new AssertionError(method);
            ids[i] = installed(method);
            FileCheck ir = new FileCheck(System.getProperty("user.dir"), method, true);
            ir.selectFunction("^define .*\\.root");
            // Batches of at most 1000 elements, polled once per batch from the
            // outer loop. The fast loop loads each element straight from an
            // inbounds address and no range check is left in the method: the
            // bounds check has become a single compare of the field limit with
            // the array length ahead of the loop. The long-index method keeps a
            // versioned slow path in addition.
            ir.checkPatternAnywhere("@llvm.umin.i(32|64|128)\\(.* 1000\\)");
            ir.checkPatternAnywhere("@safepoint_handler,");
            ir.checkPatternAnywhere("outer\\.poll:");
            ir.checkPattern("= getelementptr inbounds nuw i(8|32), ptr addrspace\\(1\\) %[\\w.$-]+, i64 %[\\w.$-]+");
            ir.checkNextPattern("= load atomic i32,");
            ir.checkPatternAnywhere("icmp (samesign )?u(l|g)t i(32|64) %[\\w.$-]+, %(affine\\.)?length[\\w.$-]*");
            ir.checkNotPattern("jeandle.range.check");
        }
        for (int length : new int[] {-1, 0, 1, 7, 999, 1000, 1001, 1999, 2000, 2001, 3001}) {
            check(length);
        }
        values = new int[2000];
        check(2000);
        for (int i = 0; i < methods.length; ++i) {
            if (ids[i] != installed(methods[i])) throw new AssertionError("Unexpected recompile");
        }
        n = 2001;
        try { testInt(); throw new AssertionError("Missing int bounds exception"); }
        catch (ArrayIndexOutOfBoundsException expected) { }
        try { testLong(); throw new AssertionError("Missing long bounds exception"); }
        catch (ArrayIndexOutOfBoundsException expected) { }
        values = null;
        check(0);
        n = 1;
        try { testInt(); throw new AssertionError("Missing int null exception"); }
        catch (NullPointerException expected) { }
        try { testLong(); throw new AssertionError("Missing long null exception"); }
        catch (NullPointerException expected) { }
    }

    public static void main(String[] args) throws Exception {
        new TestBatchFieldLimits().run();
    }
}
