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
 * @summary Verify counted loop safepoint coverage before and after unrolling
 * @requires vm.gc.G1
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseG1GC
 *      -XX:JeandleLoopStripMiningIter=0 -XX:JeandleLLVMOptions=--jeandle-verify-safepoint-coverage=fatal
 *      -XX:CompileCommand=compileonly,compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage::probe*
 *      compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage 0
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseG1GC
 *      -XX:JeandleLoopStripMiningIter=2 -XX:JeandleLLVMOptions=--jeandle-verify-safepoint-coverage=fatal
 *      -XX:CompileCommand=compileonly,compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage::probe*
 *      compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage 2
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xcomp -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+UseG1GC
 *      -XX:JeandleLoopStripMiningIter=1000 -XX:JeandleLLVMOptions=--jeandle-verify-safepoint-coverage=fatal
 *      -XX:CompileCommand=compileonly,compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage::probe*
 *      compiler.jeandle.bytecodeTranslate.safepoint.TestCountedPollCoverage 1000
 */

package compiler.jeandle.bytecodeTranslate.safepoint;

import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.code.NMethod;

public class TestCountedPollCoverage {
    static int probeUp(int x, int stride) {
        for (int i = 0; i < 10000; i += (stride & 7) + 1) {
            x = x * 31 ^ i;
        }
        return x;
    }

    static int probeDown(int x, int stride) {
        for (int i = 9999; i >= 0; i -= (stride & 7) + 1) {
            x = x * 31 ^ i;
        }
        return x;
    }

    static int probeMixed(int x, int n) {
        for (int i = 0; i < n; i++) {
            for (long j = 0; j < (long)n; j++) {
                x = x * 31 ^ i ^ (int)j;
            }
        }
        return x;
    }

    static int probeReverse(int x, int n) {
        for (int i = n; i >= 0; i--) {
            x = x * 31 ^ i;
        }
        return x;
    }

    static long probeLong(int x, long n) {
        for (long i = 0; i != n; i++) {
            x = x * 31 ^ (int)i;
        }
        return x;
    }

    static int probeTail(int x) {
        for (int i = 0; i < 1001; i++) {
            x = x * 31 ^ i;
        }
        return x;
    }

    private static void check(int interval, int n) {
        int x = n + 31;
        int up = x;
        int down = x;
        int mixed = x;
        int reverse = x;
        int forward = x;
        switch (interval) {
            case 0 -> {
                for (int i = 0; i < 10000; i += (n & 7) + 1) {
                    up = up * 31 ^ i;
                    down = down * 31 ^ (9999 - i);
                }
                for (int i = 0; i < n; i++) {
                    for (int j = 0; j < n; j++) {
                        mixed = mixed * 31 ^ i ^ j;
                    }
                }
                for (int i = 0; i <= n; i++) {
                    reverse = reverse * 31 ^ (n - i);
                }
                Asserts.assertEQ(probeUp(x, n), up);
                Asserts.assertEQ(probeDown(x, n), down);
                Asserts.assertEQ(probeMixed(x, n), mixed);
                Asserts.assertEQ(probeReverse(x, n), reverse);
            }
            case 2 -> {
                for (int i = 0; i < n; i++) {
                    forward = forward * 31 ^ i;
                }
                Asserts.assertEQ(probeLong(x, n), (long)forward);
            }
            case 1000 -> {
                for (int i = 0; i < 1001; i++) {
                    forward = forward * 31 ^ i;
                }
                Asserts.assertEQ(probeTail(x), forward);
            }
            default -> throw new AssertionError("Unexpected interval " + interval);
        }
    }

    private static int compileId(Method method) {
        NMethod code = NMethod.get(method, false);
        if (code == null || !"jeandle".equalsIgnoreCase(code.compiler)) {
            throw new AssertionError("Missing Jeandle nmethod for " + method);
        }
        return code.compile_id;
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        int interval = Integer.parseInt(args[0]);
        Class<?> c = TestCountedPollCoverage.class;
        Method[] methods = switch (interval) {
            case 0 -> new Method[] {
                c.getDeclaredMethod("probeUp", int.class, int.class),
                c.getDeclaredMethod("probeDown", int.class, int.class),
                c.getDeclaredMethod("probeMixed", int.class, int.class),
                c.getDeclaredMethod("probeReverse", int.class, int.class)
            };
            case 2 -> new Method[] {c.getDeclaredMethod("probeLong", int.class, long.class)};
            case 1000 -> new Method[] {c.getDeclaredMethod("probeTail", int.class)};
            default -> throw new AssertionError("Unexpected interval " + interval);
        };
        check(interval, 50);
        int[] ids = new int[methods.length];
        for (int i = 0; i < methods.length; i++) {
            ids[i] = compileId(methods[i]);
        }
        for (int n = 0; n <= 17; n++) {
            check(interval, n);
        }
        for (int n : new int[] {999, 1000, 1001}) {
            check(interval, n);
        }
        for (int i = 0; i < methods.length; i++) {
            Asserts.assertEQ(compileId(methods[i]), ids[i], methods[i].toString());
        }
    }
}
