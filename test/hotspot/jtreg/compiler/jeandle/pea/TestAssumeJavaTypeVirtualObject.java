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
 * @summary A type narrowing marker on a fresh receiver keeps the object
 *          virtual; the eliminated object deoptimizes back into a real one
 * @library /test/lib /
 * @build jdk.test.lib.Asserts jdk.test.whitebox.WhiteBox compiler.jeandle.pea.PEATestUtils
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:-UseCompressedOops
 *      compiler.jeandle.pea.TestAssumeJavaTypeVirtualObject
 * @run main/othervm -XX:-UseJeandleCompiler -Xmx256m -XX:+UseCompressedOops
 *      -XX:+UseCompressedClassPointers compiler.jeandle.pea.TestAssumeJavaTypeVirtualObject
 */

package compiler.jeandle.pea;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;

public class TestAssumeJavaTypeVirtualObject {
    private static final String WRAPPER =
            "compiler.jeandle.pea.TestAssumeJavaTypeVirtualObject$TestWrapper";
    private static final String ASSUME = "@jeandle.assume_java_type";
    private static final Pattern MARKED_VALUE = Pattern.compile(
            "@jeandle\\.assume_java_type\\(ptr addrspace\\(\\d+\\) (?:nonnull )?(%[-a-zA-Z$._0-9]+)\\)");

    public static void main(String[] args) throws Exception {
        Method size = TestWrapper.class.getMethod("sizeViaHandle", int.class);
        Method scalar = TestWrapper.class.getMethod("scalar", int.class);
        Method publish = TestWrapper.class.getMethod("publish", int.class);
        Method requestDeopt = TestWrapper.class.getDeclaredMethod("requestDeopt");
        // The receiver check of an interface-typed handle is longer than
        // MaxInlineSize because of its failure message; a call site hot enough
        // for FreqInlineSize inlines it. This one ran once before the compile,
        // so the inlining is forced. Without it the marker sits on the result
        // of the call and the receiver is materialized in front of the call.
        Method checkReceiver = Class.forName("java.lang.invoke.DirectMethodHandle$Interface")
                .getDeclaredMethod("checkReceiver", Object.class);
        // A child VM inherits neither this VM's heap size nor its compressed
        // reference layout; the layout under test is passed to it explicitly.
        String[] layout = {
                "-Xmx256m",
                PEATestUtils.useCompressedOops() ? "-XX:+UseCompressedOops" : "-XX:-UseCompressedOops",
                PEATestUtils.useCompressedClassPointers()
                        ? "-XX:+UseCompressedClassPointers" : "-XX:-UseCompressedClassPointers"};

        PEATestUtils.behaviorRun(WRAPPER, size, scalar, publish).dontinline(requestDeopt).inline(checkReceiver)
                .extraFlags(layout).runPEAOnOffEquivalent();

        try (PEATestUtils.RunResult run = PEATestUtils.shapeRun(WRAPPER, size, scalar, publish)
                .dontinline(requestDeopt).inline(checkReceiver).extraFlags(layout).run()) {
            for (Method target : new Method[] {scalar, publish}) {
                var entry = run.report(target);
                assertMarkerOnReceiver(entry.round0Before());
                int expected = target == publish ? 1 : 0;
                Asserts.assertEquals(entry.finalAfter().peaAllocCount(), expected, target.toString());
                Asserts.assertEquals(run.finalIR(target).loweredAllocCount(), expected, target.toString());
            }
            PEATestUtils.PEAReport report = run.report(size);
            PEATestUtils.PEARound first = report.round(0);
            PEATestUtils.IRBody before = report.round0Before();
            before.assertLineCount(ASSUME, 1);
            assertMarkerOnReceiver(before);
            // The receiver and the argument array of the receiver check's
            // failure message; the exceptions of that path are deopt stubs in
            // this compile.
            Asserts.assertEquals(before.peaAllocCount(), 2, "source allocations");
            // The marker's result is the receiver of the devirtualized call,
            // and the size is read through that result: a wrong replacement
            // shows in the behaviour run.
            Asserts.assertEquals(first.effectCount("ReplaceCall", ASSUME), 1L,
                    "PEA elides the marker with one effect");
            Asserts.assertEquals(first.neverEscapes(), 1, "the receiver is NeverEscape");
            Asserts.assertEquals(first.partiallyEscapes(), 0, "nothing is materialized");

            PEATestUtils.IRBody after = report.finalAfter();
            after.assertAbsent(ASSUME);
            after.assertAbsent("@jeandle.new_instance");
            after.assertAbsent("@jeandle.new_array");
            Asserts.assertEquals(after.peaAllocCount(), 0, "the receiver stays virtual");
            // The receiver is live at the deoptimizing call and virtual there,
            // so the deoptimization rebuilds it from its fields.
            PEATestUtils.DeoptBundle bundle = after.deoptBundleAtCall(
                    PEATestUtils.MethodId.of(requestDeopt).llvmFunctionName(), 0);
            bundle.assertVirtualObjectIds(0);
            Asserts.assertEquals(bundle.rootScope().locals().get(1).kind(),
                    PEATestUtils.DeoptValueKind.VO_REF, "the receiver is a virtual object");
            Asserts.assertEquals(bundle.rootScope().locals().get(1).virtualObjectId(), 0);
            Asserts.assertEquals(bundle.rootScope().locals().get(2).virtualObjectId(), 0);
            Asserts.assertEquals(bundle.virtualObject(0).kind(),
                    PEATestUtils.DescriptorKind.INSTANCE);
            Asserts.assertEquals(bundle.virtualObject(0).fields().size(), 2,
                    "receiver fields");
            // The final dump is lowered code and names no JavaOp; only the
            // allocation can be told apart there.
            Asserts.assertEquals(run.finalIR(size).loweredAllocCount(), 0,
                    "final dump allocation");
        }
    }

    /** The marker is applied to the allocation itself, not to a derived value. */
    private static void assertMarkerOnReceiver(PEATestUtils.IRBody before) {
        Matcher marker = MARKED_VALUE.matcher(String.join("\n", before.lines()));
        Asserts.assertTrue(marker.find(), "a marker on a reference: " + before.methodId());
        String allocation = marker.group(1) + " = ";
        boolean found = before.lines().stream().anyMatch(line ->
                (line.startsWith(allocation + "invoke hotspotcc ")
                        || line.startsWith(allocation + "call hotspotcc "))
                        && line.contains("@jeandle.new_instance"));
        Asserts.assertTrue(found, "the marked value is the allocation: " + allocation);
    }

    public static class TestWrapper {
        public interface Shape {
            int size();
        }

        public static final class Sized implements Shape {
            final int x;
            final int tag;

            Sized(int x) {
                this.x = x;
                this.tag = ~x;
            }

            public int size() {
                return x;
            }
        }

        // A constant handle whose declared receiver type is the interface, so
        // devirtualizing the call narrows the receiver to the only
        // implementation.
        static final MethodHandle SIZE;
        static {
            try {
                SIZE = MethodHandles.lookup().findVirtual(Shape.class, "size",
                        MethodType.methodType(int.class));
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
        }

        private static boolean deoptRequested;
        private static volatile Shape published;

        public static void main(String[] args) throws Throwable {
            // One call links the handle's call site; an unlinked site compiles
            // to a deoptimization stub.
            scalar(1);
            publish(1);
            sizeViaHandle(1);
            PEATestUtils.compileConfiguredTargetsAtLevel4();

            long digest = 0x13198A2E03707344L;
            for (int i = 0; i < 512; ++i) {
                Asserts.assertEquals(scalar(i), i);
                Shape previous = published;
                Asserts.assertEquals(publish(i), i);
                Asserts.assertTrue(previous != published, "fresh receiver");
                Asserts.assertEquals(published.size(), i);
                int size = sizeViaHandle(i);
                Asserts.assertEquals(size, i, "size through the handle");
                digest = 31 * digest + size;
            }
            deoptRequested = true;
            int afterDeopt = sizeViaHandle(7);
            Asserts.assertEquals(afterDeopt, 7, "size after a deoptimization");
            digest = 31 * digest + afterDeopt;
            Asserts.assertEquals(sizeViaHandle(-3), -3, "size after a deoptimization");
            System.out.println("PEA-RESULT:" + Long.toUnsignedString(digest, 16));
        }

        public static int scalar(int x) throws Throwable {
            Shape shape = new Sized(x);
            return (int) SIZE.invokeExact(shape);
        }

        public static int publish(int x) throws Throwable {
            Shape shape = new Sized(x);
            int result = (int) SIZE.invokeExact(shape);
            published = shape;
            return result;
        }

        public static int sizeViaHandle(int x) throws Throwable {
            Shape shape = new Sized(x);
            Shape alias = shape;
            if (deoptRequested) {
                requestDeopt();
                if (shape != alias) {
                    throw new AssertionError("deoptimization lost receiver identity");
                }
            }
            return (int) SIZE.invokeExact(shape);
        }

        private static void requestDeopt() throws Exception {
            Method target = TestWrapper.class.getMethod("sizeViaHandle", int.class);
            PEATestUtils.ActiveFrameDeoptEvidence evidence =
                    PEATestUtils.deoptimizeActiveFrame(target, 2);
            Asserts.assertTrue(evidence.frameDeoptimized(), "the caller frame deoptimizes");
            deoptRequested = false;
        }
    }
}
