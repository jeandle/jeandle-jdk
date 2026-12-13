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
 * @summary Preserve nullable arguments and limit field layout facts to ordinary instance types
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:+JeandleDumpIR
 *      -XX:-UseOnStackReplacement -XX:CompileThreshold=100
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.TestNullableFieldArguments::test*
 *      compiler.jeandle.checks.TestNullableFieldArguments
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestNullableFieldArguments {
    interface Marker { }

    static class Holder {
        int size;
        int[] first;
        int[] second;
    }

    final class Derived extends Holder implements Marker { }

    static int testPairs(Holder holder) {
        if (holder == null) return -1;
        int sum = 0;
        for (int i = 0; i < holder.size; i++) {
            sum += holder.first[i] + holder.second[i];
        }
        return sum;
    }

    int testTypes(Holder holder, Marker marker, Marker[][] nested,
                  int[] array, Object object, Class<?> mirror) {
        return holder == null ? -1 : holder.size;
    }

    private static FileCheck signature(String name, Class<?>... types) throws Exception {
        Method method = TestNullableFieldArguments.class.getDeclaredMethod(name, types);
        Asserts.assertTrue(WhiteBox.getWhiteBox().isMethodCompiled(method), name);
        FileCheck input = new FileCheck(System.getProperty("user.dir"), method, false);
        input.selectFunction("^define .*TestNullableFieldArguments_" + name + ".*root");
        return input;
    }

    public static void main(String[] args) throws Exception {
        TestNullableFieldArguments receiver = new TestNullableFieldArguments();
        Derived data = receiver.new Derived();
        data.size = 3;
        data.first = new int[] {1, 2, 3};
        data.second = new int[] {4, 5, 6};
        Marker[][] nested = new Marker[1][1];
        for (int i = 0; i < 2000; i++) {
            Holder arg = (i & 1) == 0 ? data : null;
            Asserts.assertEQ(testPairs(arg), arg == null ? -1 : 21);
            Asserts.assertEQ(receiver.testTypes(arg, data, nested, data.first, nested, Holder.class),
                             arg == null ? -1 : 3);
        }

        String layout = "ptr addrspace\\(1\\) noundef align [0-9]+ dereferenceable_or_null\\([1-9][0-9]*\\)";
        signature("testPairs", Holder.class).checkPattern("^define .*" + layout + " [^,]* %0\\)");
        FileCheck types = signature("testTypes", Holder.class, Marker.class, Marker[][].class,
                                    int[].class, Object.class, Class.class);
        types.checkPattern("^define .*nonnull align [0-9]+ dereferenceable\\([0-9]+\\).* %0, "
                           + layout + " [^,]* %1, ");
        types.checkNotPattern("^define .* %1, .*dereferenceable");
        types.checkNotPattern("^define .* %1, .*nonnull");

        Asserts.assertEQ(testPairs(null), -1);
        Asserts.assertEQ(receiver.testTypes(null, null, null, null, null, null), -1);
        data.size = 0;
        data.second = null;
        Asserts.assertEQ(testPairs(data), 0);
        data.size = 1;
        data.first = new int[0];
        try {
            testPairs(data);
            throw new AssertionError("first array bounds must fail before second array null");
        } catch (ArrayIndexOutOfBoundsException expected) { }
    }
}
