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
 * FITNESS FOR A PARTICULAR PURPOSE. See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 */

/*
 * @test
 * @summary Hot static and virtual calls compete with branches for loop-entry anchors
 * @library /test/lib /
 * @modules java.base/jdk.internal.org.objectweb.asm
 * @build compiler.jeandle.fileCheck.FileCheck jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -Xbatch -XX:-TieredCompilation -XX:-UseOnStackReplacement -XX:CompileThreshold=1000
 *      -XX:+UseJeandleCompiler -XX:+JeandleUseProfile -XX:+JeandleDumpIR
 *      -Xlog:jeandle=debug:file=jeandle.log
 *      -XX:CompileCommand=compileonly,compiler.jeandle.checks.AnchorTarget::sum
 *      compiler.jeandle.checks.TestLoopAnchorRanking
 */
package compiler.jeandle.checks;

import compiler.jeandle.fileCheck.FileCheck;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.Label;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import static jdk.internal.org.objectweb.asm.Opcodes.*;
import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestLoopAnchorRanking {
    private static final String OWNER = TestLoopAnchorRanking.class.getName().replace('.', '/');

    static boolean below(int i, int limit) { return i < limit; }
    boolean belowVirtual(int i, int limit) { return i < limit; }

    // Emit a separate loop for each profile and remember its header and resume
    // BCIs. Each loop adds a[i] to the running sum in slot 2.
    private static String loop(MethodVisitor mv, int condition, int limit) {
        Label header = new Label();
        Label resume = new Label();
        Label exit = new Label();
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 3);
        mv.visitLabel(header);
        if (condition == INVOKEVIRTUAL) {
            mv.visitVarInsn(ALOAD, 0);
        }
        mv.visitVarInsn(ILOAD, 3);
        mv.visitIntInsn(BIPUSH, limit);
        mv.visitLabel(resume);
        if (condition == IF_ICMPGE) {
            mv.visitJumpInsn(IF_ICMPGE, exit);
        } else {
            String name = condition == INVOKESTATIC ? "below" : "belowVirtual";
            mv.visitMethodInsn(condition, OWNER, name, "(II)Z", false);
            mv.visitJumpInsn(IFEQ, exit);
        }
        mv.visitVarInsn(ILOAD, 2);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ILOAD, 3);
        mv.visitInsn(IALOAD);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, 2);
        mv.visitIincInsn(3, 1);
        mv.visitJumpInsn(GOTO, header);
        mv.visitLabel(exit);
        return "!{i1 true, i32 " + header.getOffset() + ", i32 " + resume.getOffset() + "}";
    }

    public static void main(String[] args) throws Throwable {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
        writer.visit(V17, ACC_PUBLIC, "compiler/jeandle/checks/AnchorTarget", null, "java/lang/Object", null);
        MethodVisitor mv = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "sum", "(L" + OWNER + ";[I)I", null, null);
        mv.visitCode();
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 2);
        for (int i = 0; i < 32; i++) {
            loop(mv, IF_ICMPGE, 2);
        }
        String virtualCall = loop(mv, INVOKEVIRTUAL, 8);
        String staticCall = loop(mv, INVOKESTATIC, 8);
        String coldCall = loop(mv, INVOKESTATIC, 1);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitInsn(IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        writer.visitEnd();

        Class<?> target = MethodHandles.lookup().defineClass(writer.toByteArray());
        Method method = target.getDeclaredMethod("sum", TestLoopAnchorRanking.class, int[].class);
        MethodHandle sum = MethodHandles.lookup().unreflect(method);
        var receiver = new TestLoopAnchorRanking();
        int[] a = {1, 2, 3, 4, 5, 6, 7, 8};
        for (int i = 0; i < 5000; i++) {
            Asserts.assertEQ((int) sum.invokeExact(receiver, a), 169);
        }
        WhiteBox wb = WhiteBox.getWhiteBox();
        Asserts.assertTrue(wb.isMethodCompiled(method));
        int id = (int) wb.getNMethod(method, false)[3];
        Asserts.assertEQ((int) sum.invokeExact(receiver, a), 169);
        Asserts.assertEQ((int) wb.getNMethod(method, false)[3], id);
        Asserts.assertTrue(Files.readString(Path.of("jeandle.log")).contains("loop anchor candidates=35 selected=32"));
        FileCheck input = new FileCheck(System.getProperty("user.dir"), method, false);
        input.check("; jeandle compile_id=" + id + " entry_bci=-1 pid=" + ProcessHandle.current().pid());
        input.checkPatternAnywhere("!jeandle.loop.anchor ");
        input.checkPatternAnywhere(Pattern.quote(virtualCall));
        input.checkPatternAnywhere(Pattern.quote(staticCall));
        input.checkNot(coldCall);
    }
}
