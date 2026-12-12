/*
 * Copyright (c) 2026, the Jeandle-JDK Authors. All Rights Reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 */
package org.openjdk.bench.jeandle.shortosr;

import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.*;
import java.util.jar.JarFile;
import jdk.test.whitebox.WhiteBox;
import jdk.vm.ci.meta.ProfilingInfo;
import jdk.vm.ci.meta.ResolvedJavaMethod;
import jdk.vm.ci.runtime.JVMCI;

public final class ShortOSRSupport {
    private static final WhiteBox WB = WhiteBox.getWhiteBox();
    private static final String[] BENCH = {"readInt", "readLong", "writeInt", "writeLong",
            "twoReadInt", "twoReadLong", "twoWriteInt", "twoWriteLong"};
    private static final String[] TARGET = {"testReadInt", "testReadLong", "testWriteInt", "testWriteLong",
            "testTwoReadInt", "testTwoReadLong", "testTwoWriteInt", "testTwoWriteLong"};
    private static final int[] ENTRY = {4,5,2,2,5,5,2,2};
    private static final int[] HEAD = {6,8,4,4,8,8,4,4};
    private static final int[] BACK = {18,21,17,19,26,26,18,20};
    private static final int LIMIT = 500_000_000;
    private final String benchmark;
    private final String compiler;
    private final int k, totalN;
    private final Method method;
    private final ResolvedJavaMethod resolved;
    private final Method benchmarkMethod, harnessMethod;
    private final Path evidence;
    private final long pid = ProcessHandle.current().pid();
    private final long epoch = ProcessHandle.current().info().startInstant().orElseThrow().toEpochMilli();
    private final Map<String,Object> initialArtifacts;
    private final String artifactSnapshot;
    private Map<String,Object> installed, beforeIdentity;
    private byte[] initialCode;
    private Map<String,Object> beforeCallers;
    private int[] beforeCounts;
    private int traps;
    private int warmupOrdinal, measurementOrdinal, ordinal;
    private String phase;
    private long expectedRead;

    public ShortOSRSupport(String benchmark, int totalN) throws Exception {
        this.benchmark = benchmark; this.totalN = totalN;
        compiler = Boolean.TRUE.equals(WB.getBooleanVMFlag("UseJeandleCompiler")) ? "jeandle" : "c2";
        require(compiler.equals(System.getProperty("shortosr.compiler", compiler)),
                "shortosr.compiler must match the selected VM compiler " + compiler);
        String selected = benchmark.substring(benchmark.lastIndexOf('.') + 1);
        k = Arrays.asList(BENCH).indexOf(selected);
        require(k >= 0 && Set.of(1,2,3,9,4097).contains(totalN), "fixed40 input");
        Class<?> array = (k & 1) == 0 ? int[].class : long[].class;
        method = k < 4 ? ShortOSRKernels.class.getDeclaredMethod(TARGET[k], array, int.class)
                : ShortOSRKernels.class.getDeclaredMethod(TARGET[k], array, array, int.class);
        WB.testSetDontInlineMethod(method, true);
        benchmarkMethod = JeandleShortOSRChecks.class.getDeclaredMethod(BENCH[k], org.openjdk.jmh.infra.Blackhole.class);
        Class<?> harness = Class.forName("org.openjdk.bench.jeandle.shortosr.jmh_generated.JeandleShortOSRChecks_" + BENCH[k] + "_jmhTest");
        harnessMethod = Arrays.stream(harness.getDeclaredMethods())
                .filter(m -> m.getName().equals(BENCH[k] + "_avgt_jmhStub")).findFirst().orElseThrow();
        WB.testSetDontInlineMethod(benchmarkMethod, true);
        WB.testSetDontInlineMethod(harnessMethod, true);
        // Profile both outcomes of InfraControl.isDone in the interpreter before
        // compiling the ordinary stub. Only the kernel should enter through OSR.
        WB.makeMethodNotCompilable(harnessMethod, -1, true);
        resolved = JVMCI.getRuntime().getHostJVMCIBackend().getMetaAccess().lookupJavaMethod(method);
        verifyBytecodes();
        String directory = System.getProperty("shortosr.evidence");
        Path evidenceDir = directory == null ? Files.createTempDirectory("short-osr-")
                : Files.createDirectories(Path.of(directory));
        evidence = evidenceDir.resolve("fork-" + pid + ".jsonl");
        initialArtifacts = artifacts();
        artifactSnapshot = hex(MessageDigest.getInstance("SHA-256").digest(json(initialArtifacts).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        require(!Files.exists(evidence), "fresh evidence path");
        Map<String,Object> event = event("trial-start");
        event.put("artifacts", initialArtifacts);
        event.put("jvm_arguments", ManagementFactory.getRuntimeMXBean().getInputArguments());
        Map<String,Object> directives = new TreeMap<>();
        for (String argument:ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-XX:CompileCommandFile=")) {
                Path path = Path.of(argument.substring(argument.indexOf('=')+1));
                directives.put(path.toString(),Files.readString(path));
            }
        }
        event.put("compiler_directives",directives);
        event.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch") + " " + System.getProperty("os.version"));
        Path processStatus = Path.of("/proc/self/status");
        if (Files.isReadable(processStatus)) {
            Files.readAllLines(processStatus).stream().filter(line -> line.startsWith("Cpus_allowed_list:"))
                    .findFirst().ifPresent(line -> event.put("cpu_status", line));
        }
        event.put("bytecode_verified", true);
        event.put("bytecode_hex", hex(resolved.getCode()));
        write(event);
        System.out.println("SHORT_OSR_TRIAL " + pid + " " + epoch + " " + benchmark + " " + totalN);
    }

    private void verifyBytecodes() throws Exception {
        Properties expected = new Properties();
        try (InputStream in = ShortOSRSupport.class.getResourceAsStream("short-osr-bytecodes.properties")) {
            require(in != null, "frozen bytecode resource"); expected.load(in);
        }
        byte[] code = resolved.getCode();
        require(hex(code).equals(expected.getProperty(TARGET[k])), "complete source-specific bytecode mismatch");
        require((code[HEAD[k]] & 255) == 162 && (code[BACK[k]] & 255) == 167,
                "header conditional and backward goto opcodes");
        int offset = (short)(((code[BACK[k]+1] & 255) << 8) | (code[BACK[k]+2] & 255));
        require(offset < 0 && BACK[k] + offset == ENTRY[k], "exact backward goto target");
        int exit = HEAD[k] + (short)(((code[HEAD[k]+1] & 255) << 8) | (code[HEAD[k]+2] & 255));
        require(exit == BACK[k] + 3 && exit < code.length, "exact header exit target");
    }

    public void install() throws Exception {
        require(Boolean.TRUE.equals(WB.getBooleanVMFlag("UseCompiler")), "normally initialized compiler");
        require(!WB.isMethodCompiled(method) && !WB.isMethodCompiled(method,true)
                && !WB.isMethodQueuedForCompilation(method), "fresh target");
        WB.setBooleanVMFlag("UseCompiler",false);
        require(Boolean.FALSE.equals(WB.getBooleanVMFlag("UseCompiler")), "compiler disabled readback");
        int[] a = new int[8192], c = new int[8192];
        long[] b = new long[8192], d = new long[8192];
        initialize(a,b,c,d);
        long checksum = 0;
        for (int i=0; i<20000; i++) checksum += call(a,b,c,d,2);
        ProfilingInfo trained = resolved.getProfilingInfo(true,true);
        Map<String,Object> diagnostic = event("training-diagnostic");
        diagnostic.put("header",trained.getExecutionCount(HEAD[k]));
        diagnostic.put("goto",trained.getExecutionCount(BACK[k]));
        diagnostic.put("mature",trained.isMature());
        diagnostic.put("mdo",WB.getMethodData(method));
        diagnostic.put("queue",WB.getCompileQueueSize(4));
        diagnostic.put("ordinary",codeDiagnostic(false));
        diagnostic.put("osr",codeDiagnostic(true));
        Map<String,Object> flags = new TreeMap<>();
        for (String name:List.of("UseCompiler","ProfileInterpreter","TieredCompilation",
                "CompileThreshold","Tier0BackedgeNotifyFreqLog","Tier0ProfilingStartPercentage",
                "Tier0Delay","ProfileMaturityPercentage","CICompilerCount","BackgroundCompilation")) {
            flags.put(name,WB.getVMFlag(name));
        }
        diagnostic.put("flags",flags); write(diagnostic);
        require(!WB.isMethodCompiled(method) && !WB.isMethodCompiled(method,true)
                && !WB.isMethodQueuedForCompilation(method), "genuine interpreted training");
        int[] training = counts();
        WB.setBooleanVMFlag("UseCompiler",true);
        require(Boolean.TRUE.equals(WB.getBooleanVMFlag("UseCompiler")), "compiler restored readback");
        require(WB.enqueueMethodForCompilation(method,4,ENTRY[k]), "enqueue exact OSR");
        long deadline = System.nanoTime() + 60_000_000_000L;
        while ((!WB.isMethodCompiled(method,true) || WB.isMethodQueuedForCompilation(method)) && System.nanoTime()<deadline) {
            Thread.sleep(10);
        }
        installed = identity();
        WB.makeMethodNotCompilable(method,-1,false);
        require(!WB.isMethodCompilable(method,1,false) && !WB.isMethodCompilable(method,4,false)
                && !WB.isMethodCompilable(method,4,true), "post-install all-level refusal");
        require(installed.equals(identity()), "installed code retained after refusal");
        // The first OSR transfer can disarm the nmethod entry barrier. Capture
        // the code hash used by the timed iterations after that VM patch.
        int[] beforeEntry = counts();
        int initialTraps = WB.getMethodTrapCount(method);
        call(a, b, c, d, 2);
        int[] afterEntry = counts();
        Map<String,Object> entered = identity();
        require(sameNMethod(installed, entered) && afterEntry[0] - beforeEntry[0] == 1
                && afterEntry[1] - beforeEntry[1] == 1 && initialTraps == WB.getMethodTrapCount(method),
                "first transfer entered the installed OSR nmethod");
        installed = entered;
        Object[] nm = WB.getNMethod(method,true);
        initialCode=(byte[])nm[2];
        Files.write(evidence.resolveSibling("code-" + pid + ".bin"),initialCode);
        traps = WB.getMethodTrapCount(method);
        Map<String,Object> event = event("installed");
        event.put("training_calls",20000); event.put("training_n",2);
        event.put("training_header",training[0]); event.put("training_goto",training[1]);
        event.put("training_checksum",checksum); event.put("identity",installed);
        event.put("traps",traps); write(event);
    }

    private long call(int[] a,long[] b,int[] c,long[] d,int n) {
        return switch(k) {
            case 0 -> ShortOSRKernels.testReadInt(a,n);
            case 1 -> ShortOSRKernels.testReadLong(b,n);
            case 2 -> { ShortOSRKernels.testWriteInt(a,n); yield 0; }
            case 3 -> { ShortOSRKernels.testWriteLong(b,n); yield 0; }
            case 4 -> ShortOSRKernels.testTwoReadInt(a,c,n);
            case 5 -> ShortOSRKernels.testTwoReadLong(b,d,n);
            case 6 -> { ShortOSRKernels.testTwoWriteInt(a,c,n); yield 0; }
            case 7 -> { ShortOSRKernels.testTwoWriteLong(b,d,n); yield 0; }
            default -> throw new AssertionError();
        };
    }

    private static void initialize(int[] a,long[] b,int[] c,long[] d) {
        for (int i=0; i<a.length; i++) {
            a[i] = Integer.MAX_VALUE - i*17; c[i] = i*7 + 11;
            b[i] = Long.MAX_VALUE - i*31L; d[i] = 0x1234567800000000L + i*3L;
        }
    }

    public void begin(JeandleShortOSRChecks state,String phase) throws Exception {
        this.phase = phase;
        require(phase.equals("WARMUP") || phase.equals("MEASUREMENT"), "actual JMH iteration type");
        ordinal = phase.equals("WARMUP") ? ++warmupOrdinal : ++measurementOrdinal;
        initialize(state.a,state.b,state.c,state.d);
        if (k==2) Arrays.fill(state.a,0x5a5a5a5a);
        if (k==3) Arrays.fill(state.b,0x5a5a5a5a5a5a5a5aL);
        if (k==6) Arrays.fill(state.c,0x5a5a5a5a);
        if (k==7) Arrays.fill(state.d,0x5a5a5a5a5a5a5a5aL);
        expectedRead = expected(state);
        state.calls = 0; state.checksum = 0;
        beforeIdentity = identity(); beforeCounts = counts();
        // Each first-backedge transfer adds one to both counters. Even if every
        // call falls back to the interpreter, keep JVMCI's unsigned 32-bit
        // counters from wrapping and concealing a mismatch at teardown.
        long high = Math.max(beforeCounts[0], beforeCounts[1]);
        state.callLimit = Math.min(LIMIT - 1L - high, (0xffff_ffffL - high) / (totalN + 1L));
        beforeCallers = callers(phase.equals("MEASUREMENT"));
        require(beforeIdentity.equals(installed) && WB.getMethodTrapCount(method)==traps,
                "stable before iteration");
        Map<String,Object> event = event("iteration-start");
        event.put("phase",phase); event.put("ordinal",ordinal);
        event.put("identity",beforeIdentity); event.put("header",beforeCounts[0]); event.put("goto",beforeCounts[1]);
        event.put("callers",beforeCallers);
        event.put("call_limit",state.callLimit);
        write(event);
    }

    public void end(JeandleShortOSRChecks state) throws Exception {
        int[] after = counts(); Map<String,Object> afterIdentity = identity();
        int afterTraps = WB.getMethodTrapCount(method);
        Map<String,Object> afterCallers = callers(phase.equals("MEASUREMENT"));
        boolean semantics = state.checksum == expectedRead*state.calls && verifyStores(state);
        Map<String,Object> event = event("iteration-end");
        event.put("phase",phase); event.put("ordinal",ordinal); event.put("calls",state.calls);
        event.put("call_limit",state.callLimit);
        event.put("header_before",beforeCounts[0]); event.put("header_after",after[0]);
        event.put("goto_before",beforeCounts[1]); event.put("goto_after",after[1]);
        event.put("ordinary",WB.isMethodCompiled(method)); event.put("queued",WB.isMethodQueuedForCompilation(method));
        event.put("traps_before",traps); event.put("traps_after",afterTraps);
        event.put("identity_before",beforeIdentity); event.put("identity_after",afterIdentity);
        event.put("bytecode_verified",true); event.put("semantics_verified",semantics);
        event.put("checksum",state.checksum); event.put("expected_per_call",expectedRead);
        event.put("callers_before",beforeCallers); event.put("callers_after",afterCallers);
        if (!beforeIdentity.equals(afterIdentity)) {
            Files.write(evidence.resolveSibling("code-"+pid+"-"+phase+"-"+ordinal+".bin"),
                    (byte[])WB.getNMethod(method,true)[2]);
            if (phase.equals("WARMUP") && ordinal==1 && sameNMethod(beforeIdentity,afterIdentity)) {
                int guard=entryGuardPatch(initialCode,(byte[])WB.getNMethod(method,true)[2],compiler);
                if (guard>=0) {
                    event.put("entry_guard_patch",guard);
                    installed=afterIdentity;
                }
            }
        }
        write(event);
        require(state.calls>0 && state.calls<LIMIT && (long)after[0]-beforeCounts[0]==state.calls
                && (long)after[1]-beforeCounts[1]==state.calls,"every call transfers at first backedge");
        require(installed.equals(afterIdentity) && afterTraps==traps && semantics,"stable path and exact semantics");
        if (phase.equals("MEASUREMENT")) require(beforeCallers.equals(afterCallers), "quiet stable ordinary caller chain");
        // A real warmup supplies the caller profiles before explicit ordinary installation.
        // The same preparation runs in diagnostic and formal forks.
        if (phase.equals("WARMUP") && ordinal==1) {
            for (Method caller:List.of(benchmarkMethod,harnessMethod)) {
                require(WB.enqueueMethodForCompilation(caller,4), "ordinary caller enqueue");
                long deadline=System.nanoTime()+60_000_000_000L;
                while ((!WB.isMethodCompiled(caller) || WB.isMethodQueuedForCompilation(caller)) && System.nanoTime()<deadline) Thread.sleep(10);
            }
            callers(true);
        }
    }

    // Five-field WhiteBox records lack the compiler name. Match the installed
    // code to this fork's compilation log before accepting a legacy trial.
    private final Map<Integer, Method> legacyMethods = new HashMap<>();

    private String compilerName(Object[] nm, Method target) {
        if (nm.length == 6) return (String) nm[5];
        require(nm.length == 5 && Boolean.TRUE.equals(WB.getBooleanVMFlag("LogCompilation")),
                "Compiler unverified. Legacy WhiteBox requires -XX:+LogCompilation");
        legacyMethods.put((Integer) nm[3], target);
        return null;
    }

    private void verifyLegacyCompilers() throws Exception {
        if (legacyMethods.isEmpty()) return;
        String name = WB.getStringVMFlag("LogFile");
        Path path = Path.of((name == null ? "hotspot_%p.log" : name).replace("%p", "pid" + pid));
        try (var lines = Files.lines(path)) {
            var records = lines.iterator();
            boolean ownLog = false;
            while (records.hasNext() && !legacyMethods.isEmpty()) {
                String line = records.next();
                if (line.startsWith("<hotspot_log ")) ownLog = line.contains(" process='" + pid + "'");
                if (!ownLog || !line.startsWith("<nmethod ")) continue;
                legacyMethods.entrySet().removeIf(entry -> {
                    Method target = entry.getValue();
                    return line.contains(" compile_id='" + entry.getKey() + "'")
                            && line.contains(" compiler='" + compiler + "'")
                            && line.contains(" compile_kind='osr'") == target.equals(method)
                            && line.contains(" method='" + target.getDeclaringClass().getName()
                                    + " " + target.getName() + " ");
                });
            }
        }
        require(legacyMethods.isEmpty(), "Compiler unverified for " + legacyMethods + " in " + path);
        write(event("legacy-compilers-verified"));
    }

    private Map<String,Object> callers(boolean required) throws Exception {
        Map<String,Object> result=new TreeMap<>();
        for (Method caller:List.of(benchmarkMethod,harnessMethod)) {
            Object[] nm=WB.getNMethod(caller,false);
            if (nm==null) { require(!required,"ordinary caller installed before measurement"); result.put(caller.getName(),null); continue; }
            String actual = compilerName(nm, caller);
            require(!required || ((Integer)nm[1]==4 && (nm.length == 5 || compiler.equals(actual)) && WB.isMethodCompiled(caller)
                    && !WB.isMethodCompiled(caller,true) && !WB.isMethodQueuedForCompilation(caller)),
                    "quiet ordinary " + compiler + " caller " + caller.getName());
            result.put(caller.getName(),map("id",nm[3],"level",nm[1],"compiler",actual,
                    "traps",WB.getMethodTrapCount(caller),"class",caller.getDeclaringClass().getName(),
                    "method",caller.getName(),"code_sha256",hex(MessageDigest.getInstance("SHA-256").digest((byte[])nm[2]))));
        }
        return result;
    }

    private long expected(JeandleShortOSRChecks state) {
        int si=0; long sl=0;
        for(int i=0;i<totalN;i++) {
            if(k==0) si+=state.a[i]; if(k==1) sl+=state.b[i];
            if(k==4) si+=state.a[i]+state.c[i]; if(k==5) sl+=state.b[i]+state.d[i];
        }
        return k==0 || k==4 ? si : sl;
    }

    private boolean verifyStores(JeandleShortOSRChecks state) {
        for(int i=0;i<state.a.length;i++) {
            if(k==2 && state.a[i]!=(i<totalN ? i+17 : 0x5a5a5a5a)) return false;
            if(k==3 && state.b[i]!=(i<totalN ? (long)i+0x1234567800000000L : 0x5a5a5a5a5a5a5a5aL)) return false;
            if(k==6 && state.c[i]!=(i<totalN ? state.a[i]+3 : 0x5a5a5a5a)) return false;
            if(k==7 && state.d[i]!=(i<totalN ? state.b[i]+3L : 0x5a5a5a5a5a5a5a5aL)) return false;
        }
        return true;
    }

    private int[] counts() {
        ProfilingInfo p = resolved.getProfilingInfo(true,true);
        int h=p.getExecutionCount(HEAD[k]), b=p.getExecutionCount(BACK[k]);
        require(p.isMature() && h>=0 && b>=0 && h<LIMIT && b<LIMIT,
                "naturally mature bounded MDO counts mature=" + p.isMature() + " header=" + h + " goto=" + b);
        return new int[]{h,b};
    }

    private static boolean sameNMethod(Map<String,Object> a,Map<String,Object> b) {
        Map<String,Object> x=new TreeMap<>(a), y=new TreeMap<>(b);
        x.remove("code_sha256"); y.remove("code_sha256");
        return x.equals(y);
    }

    private static int word(byte[] bytes,int offset) {
        return java.nio.ByteBuffer.wrap(bytes,offset,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static int entryGuardPatch(byte[] before,byte[] after,String compiler) {
        boolean c2="c2".equals(compiler);
        if (!c2 && !"jeandle".equals(compiler)) return -1;
        int entry=c2 ? 36 : 20;
        if (before.length!=after.length || before.length<entry+16 || before.length%4!=0) return -1;
        if (word(before,0)!=0xd4200000) return -1;
        for (int i=4;i<20;i+=4) if (word(before,i)!=0xd503201f) return -1;
        if (c2) {
            // C2 places its stack check and aligned small frame before the barrier.
            int allocation=word(before,28), frame=(allocation>>>10)&0xfff;
            if (word(before,20)!=0xd14053e9 || word(before,24)!=0xf900013f
                    || (allocation&0xffc003ff)!=0xd10003ff || frame<16 || frame>512 || frame%16!=0
                    || word(before,32)!=(0xa9007bfd|(((frame-16)/8)<<15))) return -1;
        }
        int load=word(before,entry), branch=word(before,entry+12);
        if ((load&0xff00001f)!=0x18000008 || word(before,entry+4)!=0xb9402389
                || word(before,entry+8)!=0xeb09011f || (branch&0xff00001f)!=0x54000001) return -1;
        int displacement=(load<<8)>>13;
        int guard=entry+displacement*4, stubSize=c2 ? 20 : 28, stub=guard-stubSize;
        if (stub<entry+16 || guard+4>before.length || entry+12+((branch<<8)>>13)*4!=stub) return -1;
        int address=stub+(c2 ? 0 : 4);
        if ((!c2 && (word(before,stub)!=0xf81f0ffe || word(before,guard-8)!=0xf84107fe))
                || (word(before,address)&0xffe0001f)!=0xd2800008
                || (word(before,address+4)&0xffe0001f)!=0xf2a00008
                || (word(before,address+8)&0xffe0001f)!=0xf2c00008
                || word(before,address+12)!=0xd63f0100) return -1;
        int continuation=word(before,guard-4);
        if ((continuation&0xfc000000)!=0x14000000
                || guard-4+((continuation<<6)>>6)*4!=entry+16
                || word(before,guard)!=0 || word(after,guard)!=1) return -1;
        for (int i=0;i<before.length;i++) if ((i<guard || i>=guard+4) && before[i]!=after[i]) return -1;
        return guard;
    }

    private Map<String,Object> codeDiagnostic(boolean osr) throws Exception {
        Object[] nm=WB.getNMethod(method,osr);
        return map("compiled",WB.isMethodCompiled(method,osr),"queued",WB.isMethodQueuedForCompilation(method),
                "id",nm==null ? null : nm[3],"entry",nm==null ? null : nm[4],
                "code_sha256",nm==null ? null : hex(MessageDigest.getInstance("SHA-256").digest((byte[])nm[2])));
    }

    private Map<String,Object> identity() throws Exception {
        Object[] nm=WB.getNMethod(method,true);
        require(nm != null, "missing OSR entry");
        String actual = compilerName(nm, method);
        require(WB.isMethodCompiled(method,true) && (Integer)nm[1]==4 && (nm.length == 5 || compiler.equals(actual))
                && WB.getMethodEntryBci(method)==ENTRY[k] && !WB.isMethodCompiled(method)
                && !WB.isMethodQueuedForCompilation(method),compiler + " OSR identity without ordinary contamination");
        return map("id",nm[3],"level",nm[1],"compiler",actual,"bci",ENTRY[k],"entry",nm[4],
                "code_sha256",hex(MessageDigest.getInstance("SHA-256").digest((byte[])nm[2])));
    }

    public void finish() throws Exception {
        verifyLegacyCompilers();
        Map<String,Object> end=artifacts();
        Map<String,Object> event=event("trial-end"); event.put("artifacts",end); write(event);
        require(initialArtifacts.equals(end) && installed.equals(identity()) && WB.getMethodTrapCount(method)==traps,
                "stable complete trial identity");
    }

    private Map<String,Object> artifacts() throws Exception {
        // A standalone benchmarks.jar needs no external source or dependency manifest.
        if (System.getProperty("shortosr.workload") == null) {
            return map("java_home", System.getProperty("java.home"),
                    "workload", ShortOSRSupport.class.getProtectionDomain().getCodeSource().getLocation().toString());
        }
        String maps=Files.readString(Path.of("/proc/self/maps"));
        Set<String> llvm=new TreeSet<>(), jvm=new TreeSet<>();
        for(String line:maps.split("\n")) {
            int index=line.indexOf('/'); if(index<0) continue;
            String path=line.substring(index);
            if(path.contains("libLLVM.so")) llvm.add(Path.of(path).toRealPath().toString());
            if(path.endsWith("/libjvm.so")) jvm.add(Path.of(path).toRealPath().toString());
        }
        require(llvm.size()==1 && jvm.size()==1,"single actual loaded LLVM/libjvm");
        require(Path.of(llvm.iterator().next()).equals(Path.of(System.getProperty("shortosr.llvm")).toRealPath()),
                "actual loaded LLVM matches frozen expected override");
        Map<String,Object> sources=new TreeMap<>(), classes=new TreeMap<>(), dependencies=new TreeMap<>();
        for(String path:System.getProperty("shortosr.sources").split(java.io.File.pathSeparator)) sources.put(Path.of(path).toRealPath().toString(),digest(Path.of(path)));
        for(String path:System.getProperty("shortosr.dependencies").split(java.io.File.pathSeparator)) dependencies.put(Path.of(path).toRealPath().toString(),digest(Path.of(path)));
        for(String path:List.of(System.getProperty("shortosr.workload"),System.getProperty("shortosr.whitebox"))) {
            try(JarFile jar=new JarFile(path)) {
                for(var entry:Collections.list(jar.entries())) if(entry.getName().endsWith(".class")) {
                    try(InputStream in=ClassLoader.getSystemResourceAsStream(entry.getName())) {
                        require(in!=null,"actual class resource " + entry.getName());
                        classes.put(entry.getName(),hex(MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())));
                    }
                }
            }
        }
        Files.writeString(evidence.resolveSibling("maps-"+pid+".txt"),maps);
        return map("java",file(Path.of("/proc/self/exe").toRealPath()),"libjvm",file(Path.of(jvm.iterator().next())),
                "llvm",file(Path.of(llvm.iterator().next())),"workload",file(Path.of(System.getProperty("shortosr.workload"))),
                "helpers",map("sources",sources,"classes",classes,"dependencies",dependencies));
    }

    private Map<String,Object> event(String type) {
        return map("type",type,"pid",pid,"epoch_ms",epoch,"time_ns",System.nanoTime(),
                "vm_uptime_ms",ManagementFactory.getRuntimeMXBean().getUptime(),
                "benchmark",benchmark,"total_n",totalN,"remaining",totalN-1,"method",method.getName(),
                "artifact_snapshot",artifactSnapshot,"compiler",compiler);
    }
    private void write(Map<String,Object> event) throws Exception {
        Files.writeString(evidence,json(event)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }
    private static Map<String,Object> file(Path path) throws Exception {
        return map("path",path.toRealPath().toString(),"sha256",digest(path));
    }
    private static String digest(Path path) throws Exception {
        MessageDigest md=MessageDigest.getInstance("SHA-256");
        try(InputStream in=Files.newInputStream(path)) {
            byte[] buffer=new byte[1024*1024]; int n;
            while((n=in.read(buffer))>=0) md.update(buffer,0,n);
        }
        return hex(md.digest());
    }
    private static String hex(byte[] bytes) { return HexFormat.of().formatHex(bytes); }
    private static Map<String,Object> map(Object... values) {
        Map<String,Object> result=new TreeMap<>();
        for(int i=0;i<values.length;i+=2) result.put((String)values[i],values[i+1]);
        return result;
    }
    private static String json(Object value) {
        if(value==null) return "null";
        if(value instanceof String s) return "\""+s.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n").replace("\r","\\r").replace("\t","\\t")+"\"";
        if(value instanceof Map<?,?> m) {
            List<String> entries=new ArrayList<>();
            m.forEach((k,v)->entries.add(json(k.toString())+":"+json(v)));
            return "{"+String.join(",",entries)+"}";
        }
        if(value instanceof Collection<?> c) return "["+String.join(",",c.stream().map(ShortOSRSupport::json).toList())+"]";
        return value.toString();
    }
    private static void require(boolean value,String reason) { if(!value) throw new AssertionError(reason); }
}
