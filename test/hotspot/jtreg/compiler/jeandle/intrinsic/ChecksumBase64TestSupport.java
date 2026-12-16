/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 */

package compiler.jeandle.intrinsic;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import jdk.test.lib.Asserts;
import jdk.test.lib.Platform;
import jdk.test.lib.process.OutputAnalyzer;
import jdk.test.lib.process.ProcessTools;
import jdk.test.whitebox.WhiteBox;
import jdk.test.whitebox.code.NMethod;

final class ChecksumBase64TestSupport {
    record Entry(String id, String flag, String owner, String method,
                 String irOwner, String irPattern) { }

    static void run(Class<?> worker, List<Entry> entries, String... compileOnly) throws Exception {
        OutputAnalyzer reference = child(worker, null, List.of("-Xint"), compileOnly);
        String result = result(reference);
        check(worker, entries, compileOnly, "enabled", List.of(), Set.of(), result);
        check(worker, entries, compileOnly, "uncompressed-oops",
                List.of("-XX:-UseCompressedOops"), Set.of(), result);
        // UseAVX=0 retires the Adler32 stub while keeping the CLMUL/SSE4.2 CRC
        // stubs; UseAVX=2 selects the AVX2 CRC32C/Adler32 kernels and the AVX2
        // Base64 kernel instead of the AVX-512 one. Combining UseAVX=2 with
        // uncompressed oops runs that AVX2 kernel with element-0 pointers
        // whose width changes with oops compression; the plain
        // uncompressed-oops mode covers the AVX-512 kernel the same way.
        if (Platform.isX64()) {
            for (int avx : new int[]{0, 2}) {
                check(worker, entries, compileOnly, "avx" + avx,
                        List.of("-XX:UseAVX=" + avx), Set.of(), result);
            }
            check(worker, entries, compileOnly, "avx2-uncompressed-oops",
                    List.of("-XX:UseAVX=2", "-XX:-UseCompressedOops"), Set.of(), result);
        }
        List<String> families = entries.stream().map(Entry::flag).distinct().toList();
        if (families.size() > 1) {
            for (String flag : families) {
                Set<String> ids = entries.stream().filter(e -> e.flag().equals(flag))
                        .map(Entry::id).collect(java.util.stream.Collectors.toSet());
                check(worker, entries, compileOnly, flag, List.of("-XX:-" + flag), ids, result);
            }
        }
        List<String> disabledFlags = entries.stream().map(Entry::flag).distinct()
                .map(flag -> "-XX:-" + flag).toList();
        check(worker, entries, compileOnly, "flags-disabled", disabledFlags,
                entries.stream().map(Entry::id).collect(java.util.stream.Collectors.toSet()), result);
        for (Entry entry : entries) {
            check(worker, entries, compileOnly, entry.id(),
                    List.of("-XX:DisableIntrinsic=" + entry.id()), Set.of(entry.id()), result);
        }
        Entry first = entries.get(0);
        check(worker, entries, compileOnly, "directive",
                List.of("-XX:CompileCommand=option," + first.owner() + "::*,ccstrlist,DisableIntrinsic,"
                        + first.id()), Set.of(first.id()), result);
    }

    private static OutputAnalyzer child(Class<?> worker, Path dump, List<String> extra,
                                        String[] compileOnly) throws Exception {
        List<String> args = new ArrayList<>(List.of(
                "-XX:+UnlockDiagnosticVMOptions", "-XX:+WhiteBoxAPI", "-Xbootclasspath/a:.",
                "-XX:+UseJeandleCompiler", "-XX:-TieredCompilation", "-Xbatch", "-Xmx256m",
                "-XX:CompileThreshold=1000000"));
        if (dump != null) {
            args.addAll(List.of("-Xlog:jeandle=debug", "-XX:+JeandleDumpIR",
                    "-XX:JeandleDumpDirectory=" + dump));
            for (String target : compileOnly) {
                args.add("-XX:CompileCommand=compileonly," + target);
            }
        }
        args.addAll(extra);
        args.add(worker.getName());
        args.add(dump == null ? "reference" : "compiled");
        OutputAnalyzer output = ProcessTools.executeCommand(
                ProcessTools.createLimitedTestJavaProcessBuilder(args));
        output.shouldHaveExitValue(0).shouldContain("RESULT ");
        return output;
    }

    private static void check(Class<?> worker, List<Entry> entries, String[] compileOnly,
                              String mode, List<String> extra, Set<String> disabled,
                              String reference) throws Exception {
        Path dump = Files.createTempDirectory("jeandle_" + worker.getSimpleName() + "_" + mode);
        OutputAnalyzer output = child(worker, dump, extra, compileOnly);
        Asserts.assertEQ(result(output), reference, "interpreter comparison in " + mode);
        output.shouldContain("EXECUTED compiled callers");
        for (Entry entry : entries) {
            boolean enabled = !disabled.contains(entry.id())
                    && output.getOutput().contains("FLAG " + entry.flag() + " true");
            Pattern log = Pattern.compile("Method `[^\\n]*" + Pattern.quote(entry.owner() + "."
                    + entry.method() + "(") + "[^\\n]* is parsed as intrinsic");
            String stdout = output.getStdout().replace("\r\n", "\n");
            String marker = "EXECUTED " + entry.irOwner() + " ";
            String id = stdout.lines().filter(line -> line.startsWith(marker))
                    .findFirst().orElseThrow().substring(marker.length());
            String compilation = compilationLog(stdout, entry.irOwner(), id);
            Asserts.assertEQ(log.matcher(compilation).find(), enabled,
                    entry.id() + " intrinsic recognition in " + mode + " compile_id=" + id);
            Path file = dump.resolve(id + ".ll");
            String ir = Files.readString(file);
            Asserts.assertTrue(Pattern.compile("(?m)^define [^\\n]*@\"" + Pattern.quote(entry.irOwner())
                    + "\\.[0-9]+\\.root\"\\(").matcher(ir).find(), "ordinary root for " + file);
            // Lowering can consume invariant.load and split a heap offset into two GEPs.
            String input = Files.readString(dump.resolve(id + "-input.ll"));
            boolean byteCrc = entry.id().equals("_updateCRC32");
            if (byteCrc) {
                Asserts.assertEQ(Pattern.compile(entry.irPattern()).matcher(input).find(), enabled,
                        "byte CRC invariant table load in " + mode);
            }
            Asserts.assertEQ(byteCrc ? ir.contains("%crc32.byte.value = load i32")
                    : Pattern.compile(entry.irPattern()).matcher(ir).find(), enabled,
                    entry.id() + " emitted implementation in " + mode + " at " + file);
            if (enabled && !byteCrc) {
                checkStubAbi(ir, input, entry.id(), mode);
                Asserts.assertTrue(callHasMemoryEffects(ir, entry.id()),
                        entry.id() + " argmem-only stub memory effects in " + mode + " at " + file);
            }
            System.out.println("PATH " + mode + " " + entry.id() + " " + enabled + " compile_id=" + id);
        }
        // Keep the dump only when a check above failed.
        deleteRecursively(dump);
    }

    private static void deleteRecursively(Path root) throws Exception {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    // Callee symbols of a stub intrinsic. Decoding prefers Jeandle's own
    // kernel, which replaces the shared stub on every x64 CPU with AVX2.
    private static List<String> stubs(String id) {
        boolean base64 = id.startsWith("_base64_");
        String stub = base64 ? id.substring(1)
                : id.contains("CRC32C") ? "updateBytesCRC32C"
                : id.contains("Adler32") ? "updateBytesAdler32" : "updateBytesCRC32";
        if (id.contains("ByteBuffer")) {
            stub += "_direct";
        }
        return id.equals("_base64_decodeBlock")
                ? List.of("base64_decode_stub", "StubRoutines_" + stub) : List.of("StubRoutines_" + stub);
    }

    private static void checkStubAbi(String ir, String input, String id, String mode) {
        boolean base64 = id.startsWith("_base64_");
        boolean direct = id.contains("ByteBuffer");
        String heap = "ptr addrspace(1)";
        String data = direct ? "ptr" : heap;
        String parameters = base64
                ? heap + ", i64, i64, " + heap + ", i64, i64"
                : "i32, " + data + ", i64";
        if (id.equals("_base64_decodeBlock")) {
            parameters += ", i64";
        }
        // x64 decoding always takes Jeandle's kernel: the AVX-512 VBMI one by
        // default, the AVX2 one when UseAVX=2 masks VBMI.
        String required = id.equals("_base64_decodeBlock") && Platform.isX64()
                ? "base64_decode_stub" : null;
        boolean declared = false;
        for (String stub : stubs(id)) {
            boolean found = Pattern.compile("declare (?:void|i32) "
                    + Pattern.quote("@" + stub + "(" + parameters + ")")).matcher(ir).find();
            Asserts.assertTrue(!stub.equals(required) || found,
                    "native-word stub ABI for " + id + " in " + mode);
            declared |= found;
        }
        Asserts.assertTrue(declared, "native-word stub ABI for " + id);
        if (!base64 && !direct) {
            // The Java offset must be extended before the array header is added.
            Pattern address = Pattern.compile("(%[a-zA-Z0-9_.]+) = sext i32 [^\\n]+ to i64\\n"
                    + "\\s*(%[a-zA-Z0-9_.]+) = add i64 [0-9]+, \\1\\n"
                    + "\\s*%[a-zA-Z0-9_.]+ = getelementptr inbounds i8, ptr addrspace\\(1\\) "
                    + "%[a-zA-Z0-9_.]+, i64 \\2");
            Asserts.assertTrue(address.matcher(input).find(), "native-width array offset for " + id);
        }
    }

    // The stub call carries an attribute group whose memory effect must be
    // argmem-only (read for checksums, read/write for Base64) plus read-only
    // inaccessible memory for the VM-owned constant tables.
    private static boolean callHasMemoryEffects(String module, String id) {
        boolean base64 = id.startsWith("_base64_");
        String memory = base64 ? "memory(argmem: readwrite, inaccessiblemem: read)"
                : "memory(argmem: read, inaccessiblemem: read)";
        for (String stub : stubs(id)) {
            java.util.regex.Matcher call = Pattern.compile(
                    "call[^\\n]*@" + Pattern.quote(stub + "(") + "[^\\n]*?(#[0-9]+)[^\\n]*")
                    .matcher(module);
            while (call.find()) {
                if (Pattern.compile(Pattern.quote(call.group(1) + " = {") + "[^}]*" + Pattern.quote(memory))
                        .matcher(module).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String result(OutputAnalyzer output) {
        return output.getStdout().lines().filter(line -> line.startsWith("RESULT "))
                .findFirst().orElseThrow();
    }

    static String compilationLog(String stdout, String owner, String id) {
        int end = stdout.indexOf("COMPILED " + owner + " " + id + "\n");
        int start = stdout.lastIndexOf("ENQUEUE " + owner + "\n", end);
        Asserts.assertTrue(start >= 0, "missing compilation of " + owner + " " + id);
        String compilation = stdout.substring(start, end);
        Asserts.assertTrue(compilation.contains("Optimizing " + owner.substring(0, owner.indexOf('('))
                + " compile_id=" + id + " entry_bci=-1"), "missing ordinary compilation " + id);
        return compilation;
    }

    private static final Map<Method, Integer> installed = new HashMap<>();

    private static String signature(Method method) {
        return method.getDeclaringClass().getName().replace('.', '_') + "_" + method.getName()
                + MethodType.methodType(method.getReturnType(), method.getParameterTypes()).descriptorString();
    }

    private static int compileId(Method method) {
        NMethod code = NMethod.get(method, false);
        Asserts.assertNotNull(code, "ordinary entry for " + method);
        Asserts.assertEQ(code.compiler, "jeandle", "compiler for " + method);
        Asserts.assertEQ(code.comp_level, 4, "compiler level for " + method);
        return code.compile_id;
    }

    static void compile(List<Method> methods) {
        WhiteBox wb = WhiteBox.getWhiteBox();
        Path dump = Path.of(wb.getStringVMFlag("JeandleDumpDirectory"));
        for (Method method : methods) {
            String owner = signature(method);
            System.out.println("ENQUEUE " + owner);
            Asserts.assertTrue(wb.enqueueMethodForCompilation(method, 4), "enqueue " + method);
            int id = compileId(method);
            System.out.println("COMPILED " + owner + " " + id);
            // -Xbatch serializes the explicit enqueues. Claim the optimized
            // dump immediately, before any later deoptimization or retry.
            String stem = owner.substring(0, owner.indexOf('(')) + "_";
            try (var files = Files.list(dump)) {
                List<Path> created = files.filter(p -> p.getFileName().toString().startsWith(stem)
                        && p.toString().endsWith("_optimized.ll")).toList();
                Asserts.assertEQ(created.size(), 1, "one optimized dump for " + method);
                Path optimized = created.getFirst();
                Path input = dump.resolve(optimized.getFileName().toString().replace("_optimized.ll", ".ll"));
                Files.move(input, dump.resolve(id + "-input.ll"));
                Files.move(optimized, dump.resolve(id + ".ll"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            installed.put(method, id);
        }
    }

    static void executed(List<Method> methods) {
        for (Method method : methods) {
            int id = compileId(method);
            Asserts.assertEQ(installed.get(method), Integer.valueOf(id), "stable caller " + method);
            System.out.println("EXECUTED " + signature(method) + " " + id);
        }
        System.out.println("EXECUTED compiled callers");
    }

    static void flags(String... flags) {
        WhiteBox wb = WhiteBox.getWhiteBox();
        for (String flag : flags) {
            System.out.println("FLAG " + flag + " " + wb.getBooleanVMFlag(flag));
        }
    }

    static void throwsType(Class<? extends Throwable> type, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            if (type.isInstance(failure)) {
                return;
            }
            throw new AssertionError("Expected " + type + ", got " + failure, failure);
        }
        throw new AssertionError("Expected " + type);
    }
}
