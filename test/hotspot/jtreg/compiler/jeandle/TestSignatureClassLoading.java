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
 * accompanied this file).
 */

/*
 * @test
 * @summary Load reference signature classes before requesting Jeandle compilation
 * @library /test/lib
 * @build jdk.test.whitebox.WhiteBox
 * @run driver jdk.test.lib.helpers.ClassFileInstaller jdk.test.whitebox.WhiteBox
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -XX:CompileThreshold=100
 *      -XX:CompileCommand=compileonly,TestSignatureClassLoading::signatureOnly
 *      TestSignatureClassLoading
 * @run main/othervm -Xbootclasspath/a:. -XX:+UnlockDiagnosticVMOptions -XX:+WhiteBoxAPI
 *      -XX:+UseJeandleCompiler -XX:-TieredCompilation -Xbatch -XX:CompileThreshold=100
 *      -XX:CompileCommand=compileonly,TestSignatureClassLoading::signatureOnly
 *      TestSignatureClassLoading failingLoader
 */

import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;

import jdk.test.lib.Asserts;
import jdk.test.whitebox.WhiteBox;

public class TestSignatureClassLoading {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();

    public static void main(String[] args) throws Throwable {
        if (args.length > 0 && args[0].equals("failingLoader")) {
            failingLoader();
            return;
        }
        Asserts.assertFalse(WB.isClassAlive("SignatureArgument"));
        Asserts.assertFalse(WB.isClassAlive("SignatureResult"));
        for (int i = 0; i < 20_000; i++) {
            signatureOnly(null);
        }
        // Looking up the method reflectively before this check would itself
        // load its signature classes, hiding missing compilation preparation.
        Asserts.assertTrue(WB.isClassAlive("SignatureArgument"), "argument class loaded");
        Asserts.assertTrue(WB.isClassAlive("SignatureResult"), "return class loaded");
        Asserts.assertEQ(System.getProperty("SignatureArgument.initialized"), null);
        Asserts.assertEQ(System.getProperty("SignatureResult.initialized"), null);
        Method target = TestSignatureClassLoading.class.getDeclaredMethod(
                "signatureOnly", SignatureArgument.class);
        Asserts.assertTrue(WB.isMethodCompiled(target), "target was compiled");
        Asserts.assertEQ(WB.getMethodCompilationLevel(target), 4);
        Asserts.assertEQ(signatureOnly(null), null);
        Asserts.assertTrue(WB.isMethodCompiled(target), "target remained compiled");
        System.out.println("SIGNATURE_CLASSES loaded without initialization; compiled target executed");
    }

    // Signature classes only decide which callees may be inlined; Jeandle also
    // compiles a method whose signature class stays unloaded. A loader that
    // fails with a non-Linkage exception must therefore neither prevent the
    // compilation nor be asked again once the method has code.
    private static void failingLoader() throws Throwable {
        FailingLoader loader = new FailingLoader();
        Class<?> target = loader.loadClass("TestSignatureClassLoading");
        // Reflective method lookup would resolve every signature class of the
        // class; a method handle links only run(I)I.
        MethodHandle run = MethodHandles.publicLookup().findVirtual(
                target, "run", MethodType.methodType(int.class, int.class));
        Object driver = target.getConstructor().newInstance();
        run.invoke(driver, 20_000);
        Asserts.assertFalse(loader.loaded("SignatureArgument"), "signature class loaded by compilation");
        Asserts.assertEQ(loader.attempts, 1, "signature class loads requested by compilation");
        loader.stopFailing();
        Method method = target.getDeclaredMethod("signatureOnly", loader.loadClass("SignatureArgument"));
        Asserts.assertTrue(WB.isMethodCompiled(method), "target was compiled despite the failing loader");
        Asserts.assertEQ(WB.getMethodCompilationLevel(method), 4);
        Asserts.assertEQ((int) run.invoke(driver, 1), 1, "compiled target executed");
        Asserts.assertTrue(WB.isMethodCompiled(method), "target remained compiled");
        Asserts.assertEQ(System.getProperty("SignatureArgument.initialized"), null);
        System.out.println("SIGNATURE_CLASSES failing loader; compiled target executed");
    }

    public int run(int calls) {
        int results = 0;
        for (int i = 0; i < calls; i++) {
            results += signatureOnly(null) == null ? 1 : 0;
        }
        return results;
    }

    private static SignatureResult signatureOnly(SignatureArgument argument) {
        return null;
    }
}

// Defines the driver and its signature classes itself so that compilation of
// signatureOnly resolves SignatureArgument through this loader.
class FailingLoader extends ClassLoader {
    int attempts;
    private boolean failSignatureArgument = true;

    FailingLoader() {
        super(ClassLoader.getSystemClassLoader());
    }

    boolean loaded(String name) {
        return findLoadedClass(name) != null;
    }

    void stopFailing() {
        failSignatureArgument = false;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        if (name.equals("SignatureArgument") || name.equals("SignatureResult")) {
            synchronized (getClassLoadingLock(name)) {
                Class<?> klass = findLoadedClass(name);
                if (klass == null) {
                    if (name.equals("SignatureArgument")) {
                        attempts++;
                        if (failSignatureArgument) {
                            throw new RuntimeException("loader failure #" + attempts);
                        }
                    }
                    klass = define(name);
                }
                if (resolve) {
                    resolveClass(klass);
                }
                return klass;
            }
        }
        if (name.equals("TestSignatureClassLoading")) {
            return define(name);
        }
        return super.loadClass(name, resolve);
    }

    private Class<?> define(String name) throws ClassNotFoundException {
        String file = name.replace('.', '/') + ".class";
        try (InputStream in = ClassLoader.getSystemResourceAsStream(file)) {
            if (in == null) {
                throw new ClassNotFoundException(name);
            }
            byte[] bytes = in.readAllBytes();
            return defineClass(name, bytes, 0, bytes.length);
        } catch (java.io.IOException e) {
            throw new ClassNotFoundException(name, e);
        }
    }
}

class SignatureArgument {
    static {
        System.setProperty("SignatureArgument.initialized", "true");
    }
}

class SignatureResult {
    static {
        System.setProperty("SignatureResult.initialized", "true");
    }
}
