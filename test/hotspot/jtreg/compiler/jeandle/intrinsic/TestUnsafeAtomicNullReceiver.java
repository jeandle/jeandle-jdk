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
 * @summary Null Unsafe receivers throw before atomic memory access
 * @modules java.base/jdk.internal.misc
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch
 *      -XX:CompileCommand=compileonly,compiler.jeandle.intrinsic.TestUnsafeAtomicNullReceiver$Ops::*
 *      compiler.jeandle.intrinsic.TestUnsafeAtomicNullReceiver
 * @run main/othervm -Xint compiler.jeandle.intrinsic.TestUnsafeAtomicNullReceiver interpreted
 */

package compiler.jeandle.intrinsic;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestUnsafeAtomicNullReceiver {
    private static final Unsafe U = Unsafe.getUnsafe();

    public static class Ops {
        public static boolean casByte(Unsafe u, Object base, long offset) {
            return u.compareAndSetByte(base, offset, (byte) 7, (byte) 9);
        }
        public static boolean casShort(Unsafe u, Object base, long offset) {
            return u.compareAndSetShort(base, offset, (short) 7, (short) 9);
        }
        public static boolean casInt(Unsafe u, Object base, long offset) {
            return u.compareAndSetInt(base, offset, 7, 9);
        }
        public static boolean casLong(Unsafe u, Object base, long offset) {
            return u.compareAndSetLong(base, offset, 7, 9);
        }
        public static boolean weak(Unsafe u, Object base, long offset) {
            return u.weakCompareAndSetIntPlain(base, offset, 7, 9);
        }
        public static int exchange(Unsafe u, Object base, long offset) {
            return u.compareAndExchangeIntAcquire(base, offset, 7, 9);
        }
        public static int add(Unsafe u, Object base, long offset) {
            return u.getAndAddInt(base, offset, 2);
        }
        public static int set(Unsafe u, Object base, long offset) {
            return u.getAndSetInt(base, offset, 9);
        }
        public static Object reference(Unsafe u, Object base, long offset) {
            return u.compareAndExchangeReferenceRelease(base, offset, null, new Object());
        }
    }

    public static void main(String[] args) throws Exception {
        boolean compiled = args.length == 0;
        for (Method method : Ops.class.getDeclaredMethods()) {
            boolean reference = method.getName().equals("reference");
            Object array = reference ? new Object[1] : new byte[8];
            long offset = U.arrayBaseOffset(array.getClass());
            for (int i = 0; i < 4; i++) {
                method.invoke(null, U, array, offset);
            }
            if (compiled) {
                WhiteBox wb = WhiteBox.getWhiteBox();
                Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), method.toString());
                Asserts.assertTrue(wb.isMethodCompiled(method), method.toString());
                Asserts.assertEquals(wb.getMethodCompilationLevel(method), 4);
            }
            if (reference) {
                U.putReference(array, offset, null);
            } else {
                U.putLong(array, offset, 7L);
            }
            try {
                method.invoke(null, null, array, offset);
                throw new AssertionError("Missing NullPointerException: " + method);
            } catch (InvocationTargetException exception) {
                Asserts.assertTrue(exception.getCause() instanceof NullPointerException,
                        method + ": " + exception.getCause());
            }
            if (reference) {
                Asserts.assertNull(U.getReference(array, offset));
            } else {
                Asserts.assertEquals(U.getLong(array, offset), 7L);
            }
            System.out.println("NULL-UNSAFE-UNCHANGED:" + method.getName() + ":compiled=" + compiled);
        }
    }
}
