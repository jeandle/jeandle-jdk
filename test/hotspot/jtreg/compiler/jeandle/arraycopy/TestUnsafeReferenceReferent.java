/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License, version 2, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * for more details.
 *
 * You should have received a copy of the GNU General Public License along
 * with this work; if not, write to the Free Software Foundation, Inc.,
 * 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Verify Unsafe reference getters preserve Reference.referent semantics.
 * @modules java.base/jdk.internal.misc
 * @library /test/lib /
 * @run main/othervm -Xcomp -Xbatch -XX:+UseJeandleCompiler
 *      -XX:-TieredCompilation -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestUnsafeReferenceReferent*::*
 *      compiler.jeandle.arraycopy.TestUnsafeReferenceReferent
 */

package compiler.jeandle.arraycopy;

import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import jdk.internal.misc.Unsafe;
import jdk.test.lib.Asserts;

public class TestUnsafeReferenceReferent {
    private static final Unsafe U = Unsafe.getUnsafe();

    private static final Object REFERENT = new Object();
    private static final WeakReference<Object> REF = new WeakReference<>(REFERENT);
    private static final long REFERENT_OFFSET;

    static {
        try {
            REFERENT_OFFSET = U.objectFieldOffset(
                    Reference.class.getDeclaredField("referent"));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static Object plainGet() {
        return U.getReference(REF, REFERENT_OFFSET);
    }

    public static Object volatileGet() {
        return U.getReferenceVolatile(REF, REFERENT_OFFSET);
    }

    public static Object acquireGet() {
        return U.getReferenceAcquire(REF, REFERENT_OFFSET);
    }

    public static Object opaqueGet() {
        return U.getReferenceOpaque(REF, REFERENT_OFFSET);
    }

    public static void main(String[] args) throws Exception {
        Asserts.assertSame(plainGet(), REFERENT, "plain referent get");
        Asserts.assertSame(volatileGet(), REFERENT, "volatile referent get");
        Asserts.assertSame(acquireGet(), REFERENT, "acquire referent get");
        Asserts.assertSame(opaqueGet(), REFERENT, "opaque referent get");

        System.out.println("TestUnsafeReferenceReferent PASSED");
    }
}
