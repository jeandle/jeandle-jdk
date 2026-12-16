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
 * @summary Avoid exact class speculation when a declared type already proves a type check
 * @library /test/lib /
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:CompileThreshold=500
 *      -XX:+UseJeandleCompiler -XX:+JeandleUseProfile -XX:+JeandleDumpIR
 *      -XX:CompileCommand=compileonly,TestStaticTypeProfile::test*
 *      TestStaticTypeProfile
 */

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.reflect.Method;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestStaticTypeProfile {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    interface Common {}
    interface OnlyA {}
    static class Base implements Common {}
    static class A extends Base implements OnlyA {}
    static final class B extends Base {}

    static Base field;

    static boolean testKnown(Base value) {
        return value instanceof Base;
    }

    static boolean testNullableField() {
        return field instanceof Common;
    }

    static Common testCast(Base value) {
        return (Common) (Object) value;
    }

    static OnlyA testIncompatible(B value) {
        return (OnlyA) (Object) value;
    }

    static boolean testUnverified(Common value) {
        return value instanceof Common;
    }

    static boolean testUnknown(Base value) {
        return value instanceof OnlyA;
    }

    private static int compileId(Method method) {
        Asserts.assertTrue(WB.isMethodCompiled(method), "Expected compiled method " + method);
        return (int) WB.getNMethod(method, false)[3];
    }

    public static void main(String[] args) throws Exception {
        // Load both subclasses before compiling any checks.
        Base a = new A();
        B b = new B();
        for (int i = 0; i < 10000; i++) {
            field = (i & 1) == 0 ? a : null;
            Asserts.assertTrue(testKnown(a));
            Asserts.assertEQ(testNullableField(), field != null);
            Asserts.assertSame(testCast(a), a);
            Asserts.assertNull(testIncompatible(null));
            Asserts.assertTrue(testUnverified(a));
            Asserts.assertTrue(testUnknown(a));
        }

        Method known = TestStaticTypeProfile.class.getDeclaredMethod("testKnown", Base.class);
        Method nullable = TestStaticTypeProfile.class.getDeclaredMethod("testNullableField");
        Method cast = TestStaticTypeProfile.class.getDeclaredMethod("testCast", Base.class);
        int knownId = compileId(known);
        int nullableId = compileId(nullable);
        int castId = compileId(cast);
        field = b;
        Asserts.assertTrue(testKnown(b));
        Asserts.assertTrue(testNullableField());
        Asserts.assertSame(testCast(b), b);
        field = null;
        Asserts.assertFalse(testNullableField());
        for (Method method : new Method[] {known, nullable, cast}) {
            Asserts.assertEQ(WB.getMethodTrapCount(method, "class_check"), 0, method.toString());
        }
        Asserts.assertEQ(compileId(known), knownId);
        Asserts.assertEQ(compileId(nullable), nullableId);
        Asserts.assertEQ(compileId(cast), castId);

        // The null profile is independent of the exact class profile.
        Asserts.assertFalse(testKnown(null));
        Asserts.assertGT(WB.getMethodTrapCount(known, "null_check"), 0);
        Asserts.assertEQ(WB.getMethodTrapCount(nullable, "null_check"), 0);

        // A cast to a known supertype is the identity even on its first null.
        int nullTraps = WB.getMethodTrapCount(cast, "null_check");
        Asserts.assertNull(testCast(null));
        Asserts.assertSame(testCast(b), b);
        Asserts.assertEQ(WB.getMethodTrapCount(cast, "null_check"), nullTraps);
        Asserts.assertEQ(compileId(cast), castId);
        FileCheck ir = new FileCheck(System.getProperty("user.dir"), cast, true);
        ir.check("; jeandle compile_id=" + castId + " entry_bci=-1 pid=" + ProcessHandle.current().pid());
        ir.selectFunction("^define .*@\"TestStaticTypeProfile_testCast\\(");
        ir.checkNot("@__llvm_deoptimize");

        // An incompatible non-null type still needs a check, but null is legal.
        compileId(TestStaticTypeProfile.class.getDeclaredMethod("testIncompatible", B.class));
        Asserts.assertNull(testIncompatible(null));
        try {
            testIncompatible(b);
            throw new AssertionError("incompatible cast succeeded");
        } catch (ClassCastException expected) { }

        // An interface parameter alone does not prove the check.
        Method unverified = TestStaticTypeProfile.class.getDeclaredMethod("testUnverified", Common.class);
        compileId(unverified);
        Asserts.assertTrue(testUnverified(b));
        Asserts.assertGT(WB.getMethodTrapCount(unverified, "class_check"), 0);

        Method unknown = TestStaticTypeProfile.class.getDeclaredMethod("testUnknown", Base.class);
        int originalId = compileId(unknown);
        Asserts.assertFalse(testUnknown(b));
        Asserts.assertGT(WB.getMethodTrapCount(unknown, "class_check"), 0);
        for (int i = 0; i < 10000; i++) {
            Asserts.assertFalse(testUnknown(b));
            Asserts.assertTrue(testUnknown(a));
        }
        int replacementId = compileId(unknown);
        Asserts.assertNE(replacementId, originalId);
        int traps = WB.getMethodTrapCount(unknown, "class_check");
        Asserts.assertTrue(testUnknown(a));
        Asserts.assertFalse(testUnknown(b));
        Asserts.assertEQ(WB.getMethodTrapCount(unknown, "class_check"), traps);
        Asserts.assertEQ(compileId(unknown), replacementId);
    }
}
