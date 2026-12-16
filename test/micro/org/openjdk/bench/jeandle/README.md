# Jeandle microbenchmarks

`JeandleBitShuffle`, `JeandleMathMisc`, and `JeandlePow` require JMH's Java
blackhole mode. Jeandle does not implement compiler blackholes, so JMH's
automatic selection of that mode can allow the measured computation to be
removed. The benchmark setup rejects compiler blackholes before measurement.
Use the same Java blackhole mode for the Jeandle and C2 runs.

Set the mode on the **JMH harness JVM**, before `-jar`:

```bash
"$JDK/bin/java" -Djmh.blackhole.mode=FULL_DONTINLINE \
    -jar "$BENCHMARKS_JAR" 'org.openjdk.bench.jeandle.Jeandle(BitShuffle|MathMisc|Pow).*' \
    -jvmArgsAppend '-XX:+UseJeandleCompiler -XX:-TieredCompilation'
"$JDK/bin/java" -Djmh.blackhole.mode=FULL_DONTINLINE \
    -jar "$BENCHMARKS_JAR" 'org.openjdk.bench.jeandle.Jeandle(BitShuffle|MathMisc|Pow).*' \
    -jvmArgsAppend '-XX:-UseJeandleCompiler -XX:-TieredCompilation'
```

Through the JDK build, use `JAVA_OPTIONS` so the option reaches the harness:

```bash
make test CONF=release TEST='micro:org.openjdk.bench.jeandle.JeandleBitShuffle' \
    MICRO='JAVA_OPTIONS=-Djmh.blackhole.mode=FULL_DONTINLINE;VM_OPTIONS=-XX:+UseJeandleCompiler -XX:-TieredCompilation'
```

`VM_OPTIONS` or `-jvmArgsAppend` alone only configure the benchmark forks;
they do not change the harness's blackhole selection. Check the JMH header
for `Blackhole mode: full + dont-inline`, and check the compiled hot path
to confirm that the measured operations remain present. Scores include Java
blackhole consumption and should not be compared with compiler-blackhole scores.

## Short OSR checks

`JeandleShortOSRChecks` requires a Jeandle JDK with JVMCI and the matching
`whitebox.jar` from its micro image. For direct runs, start in the directory
containing both jars. Keep the single-threaded average-time mode so the
profile counters and generated caller identify one workload. Use `-foe true`
so setup and measurement failures produce a failing exit status.

```bash
"$JDK/bin/java" -Djmh.blackhole.mode=FULL_DONTINLINE -jar benchmarks.jar \
    'JeandleShortOSRChecks.readInt' -foe true -p totalN=2,9,4097 \
    -jvmArgsAppend "-XX:+UseJeandleCompiler -Dshortosr.evidence=$PWD/evidence"
```

Use `-XX:-UseJeandleCompiler` for C2. Make supplies the Java Blackhole and
fail-on-error defaults for tests selected by the Jeandle package or class name.
The optional `-Dshortosr.compiler=jeandle` or `-Dshortosr.compiler=c2` asserts
the expected compiler. Each fork records the installed OSR kernel and both
ordinary callers in `fork-<pid>.jsonl` under the evidence directory. Use at
least two warmup iterations. The first lets the generated JMH stub observe
its loop exit before compilation. The second lets compiled calls resolve
before measurement starts.

For older VMs whose WhiteBox records omit the compiler name, append
`-XX:+LogCompilation` to the fork arguments. Use the default log name or a
distinct `-XX:LogFile=...%p.log` for each fork. The trial verifies the compiler
against each installed method's compile ID in that process's log at teardown.
