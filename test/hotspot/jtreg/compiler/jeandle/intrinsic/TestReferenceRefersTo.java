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

/*
 * @test
 * @summary Verify Reference.refersTo() and PhantomReference.refersTo() intrinsics
 *          emit correct memory ordering: Unordered atomic load + CPUOrder fence,
 *          no G1 SATB barrier (AS_NO_KEEPALIVE semantics).
 *          Also test refersTo(null) after reference is cleared.
 * @requires vm.gc.G1
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck
 * @run main/othervm -Xcomp -XX:-TieredCompilation
 *      -XX:+UseJeandleCompiler -XX:+JeandleDoPEA -XX:+UseG1GC
 *      -XX:CompileCommand=inline,java.lang.ref.Reference::refersTo*
 *      -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,*TestReferenceRefersTo*::test*
 *      compiler.jeandle.intrinsic.TestReferenceRefersTo
 */

package compiler.jeandle.intrinsic;

import jdk.test.lib.Asserts;
import java.lang.ref.PhantomReference;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import compiler.jeandle.fileCheck.FileCheck;

public class TestReferenceRefersTo {

    private static boolean testWeakRefersTo(WeakReference<Object> ref, Object obj) {
        // This call will be intrinsified to jeandle.reference_refers_to
        return ref.refersTo(obj);
    }

    private static boolean testFresh(WeakReference<Object> ref) {
        return ref.refersTo(new Object());
    }

    private static void testUnused(WeakReference<Object> ref, Object obj) {
        ref.refersTo(obj);
    }

    private static boolean testPhantomRefersTo(PhantomReference<Object> ref, Object obj) {
        // This call will be intrinsified to jeandle.reference_refers_to
        return ref.refersTo(obj);
    }

    public static void main(String[] args) throws Exception {
        // Runtime correctness: verify refersTo() returns expected values
        Object obj = new Object();
        WeakReference<Object> weakRef = new WeakReference<>(obj);
        Asserts.assertTrue(testWeakRefersTo(weakRef, obj),
                "WeakReference.refersTo(referent) should return true");
        Asserts.assertFalse(testWeakRefersTo(weakRef, new Object()),
                "WeakReference.refersTo(other) should return false");
        Asserts.assertFalse(testWeakRefersTo(weakRef, null),
                "WeakReference.refersTo(null) should return false when referent is non-null");

        Asserts.assertFalse(testFresh(weakRef));
        testUnused(weakRef, obj);
        try {
            testUnused(null, obj);
            throw new AssertionError("null Reference receiver with unused result");
        } catch (NullPointerException expected) {
        }
        try {
            testFresh(null);
            throw new AssertionError("null Reference receiver");
        } catch (NullPointerException expected) {
        }

        ReferenceQueue<Object> queue = new ReferenceQueue<>();
        PhantomReference<Object> phantomRef = new PhantomReference<>(obj, queue);
        Asserts.assertTrue(testPhantomRefersTo(phantomRef, obj),
                "PhantomReference.refersTo(referent) should return true");
        Asserts.assertFalse(testPhantomRefersTo(phantomRef, new Object()),
                "PhantomReference.refersTo(other) should return false");

        Reference.reachabilityFence(obj);

        // Test refersTo(null) after reference is cleared — cleared reference refers to null
        Object obj2 = new Object();
        WeakReference<Object> weakRef2 = new WeakReference<>(obj2);
        Asserts.assertFalse(testWeakRefersTo(weakRef2, null),
                "WeakReference.refersTo(null) should return false when referent is non-null");
        Reference.reachabilityFence(obj2);
        weakRef2.clear();
        Asserts.assertTrue(testWeakRefersTo(weakRef2, null),
                "WeakReference.refersTo(null) should return true after clear() (referent is now null)");

        FileCheck template = new FileCheck(System.getProperty("user.dir"),
                TestReferenceRefersTo.class.getDeclaredMethod("testWeakRefersTo",
                        WeakReference.class, Object.class), false);
        template.selectFunction("^define .*@jeandle\\.reference_refers_to\\(");
        template.check("@java_lang_ref_Reference.referent_offset");
        checkComparison(template, "call hotspotcc void @jeandle.membar_cpuorder()");

        checkDynamic("testWeakRefersTo", WeakReference.class);
        checkDynamic("testPhantomRefersTo", PhantomReference.class);

        FileCheck fresh = optimizedRoot("testFresh", WeakReference.class);
        fresh.checkNotPattern("(?:call|invoke).*@(?:jeandle\\.)?new_instance\\b");
        fresh.checkNot("fence syncscope(\"singlethread\") seq_cst");
        fresh.check("ret i32 0");

        FileCheck unused = optimizedRoot("testUnused", WeakReference.class, Object.class);
        unused.checkNotPattern("load atomic ptr addrspace\\([13]\\)");
        unused.checkNot("fence syncscope(\"singlethread\") seq_cst");
        unused.check("ret void");
    }

    private static FileCheck optimizedRoot(String name, Class<?>... parameters) throws Exception {
        FileCheck root = new FileCheck(System.getProperty("user.dir"),
                TestReferenceRefersTo.class.getDeclaredMethod(name, parameters), true);
        root.selectFunction("^define .*_TestReferenceRefersTo_" + name + "\\(.*\\.root\"\\(");
        // The G1 pre-barrier may already have been expanded into a queue
        // update and a slow call through a VM address.
        root.checkNotPattern("g1_pre_barrier|satb|write_ref_field_pre_entry|store atomic ptr addrspace");
        return root;
    }

    private static void checkDynamic(String name, Class<?> receiver) throws Exception {
        checkComparison(optimizedRoot(name, receiver, Object.class), "fence syncscope(\"singlethread\") seq_cst");
    }

    private static void checkComparison(FileCheck root, String barrier) {
        root.checkPattern("load atomic ptr addrspace\\([13]\\), ptr addrspace\\(1\\) %\\S+ unordered");
        root.check(barrier);
        root.checkPattern("icmp eq ptr addrspace\\(1\\) %[^,]+, %");
        root.checkPattern("zext i1 %\\S+ to i32");
        root.check("ret i32 %");
    }
}
