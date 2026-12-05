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
 *
 */

package compiler.jeandle.testVmResultGC;

/*
 * AArch64 is excluded pending a fix for the upstream LLVM no-Neon
 * vectorToScalarBitmask bug, which can corrupt String.indexOf results
 * during test startup.
 * See https://github.com/llvm/llvm-project/issues/238712.
 *
 * @test
 * @bug 8166188
 * @summary Test return of JNI weak global refs from native calls.
 * @requires os.arch != "aarch64"
 * @run main/othervm/native
 *    -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler
 *    -XX:CompileCommand=compileonly,compiler.jeandle.testVmResultGC.TestVmResultGC*::*
 *    compiler.jeandle.testVmResultGC.TestVmResultGC
 */

/* @test
 * @requires os.arch=="aarch64"
 * @summary Test return of JNI weak global refs from native calls with Neon disabled.
 * @run main/othervm/native
 *    -Xcomp -XX:-TieredCompilation -XX:+UseJeandleCompiler -XX:-UseNeon
 *    -XX:CompileCommand=compileonly,compiler.jeandle.testVmResultGC.TestVmResultGC*::*
 *    compiler.jeandle.testVmResultGC.TestVmResultGC
 */

public final class TestVmResultGC {

    static {
        System.loadLibrary("TestVmResultGC");
    }

    private static final class TestObject {
        public final int value;

        public TestObject(int value) {
            this.value = value;
        }
    }

    private static volatile TestObject testObject = null;

    private static native void registerObject(Object o);
    private static native void unregisterObject();
    private static native Object getObject();

    // Create the test object and record it both strongly and weakly.
    private static void remember(int value) {
        TestObject o = new TestObject(value);
        registerObject(o);
        testObject = o;
    }

    // Remove both strong and weak references to the current test object.
    private static void forget() {
        unregisterObject();
        testObject = null;
    }

    // Verify the weakly recorded object
    private static void checkValue(int value) throws Exception {
        Object o = getObject();
        if (o == null) {
            throw new RuntimeException("Weak reference unexpectedly null");
        }
        TestObject t = (TestObject)o;
        if (t.value != value) {
            throw new RuntimeException("Incorrect value");
        }
    }

    // Verify weak ref value survives across collection if strong ref exists.
    private static void testSurvival() throws Exception {
        System.out.println("running testSurvival");
        int value = 10;
        try {
            remember(value);
            checkValue(value);
            System.gc();
            // Verify weak ref still has expected value.
            checkValue(value);
        } finally {
            forget();
        }
    }

    // Verify weak ref cleared if no strong ref exists.
    private static void testClear() throws Exception {
        System.out.println("running testClear");
        int value = 15;
        try {
          remember(value);
          checkValue(value);
          // Verify still good.
          checkValue(value);
          // Drop reference.
          testObject = null;
          System.gc();
          // Verify weak ref cleared as expected.
          Object recorded = getObject();
          if (recorded != null) {
            throw new RuntimeException("expected clear");
          }
        } finally {
          forget();
        }
    }

    public static void main(String[] args) throws Exception {
        testSurvival();
        testClear();
    }
}
