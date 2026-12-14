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
 * @summary Repetitive substring searches preserve the first match when learning an internal filter
 * @library /test/lib /
 * @compile --patch-module java.base=${test.src} java/lang/JeandleStringIntrinsicCaller.java
 * @run main/othervm/timeout=180 compiler.jeandle.intrinsic.TestStringSearchRefinement
 */
package compiler.jeandle.intrinsic;

import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.regex.Pattern;

import jdk.test.lib.process.ProcessTools;

public class TestStringSearchRefinement {
    private static final String CALLER = "java.lang.JeandleStringIntrinsicCaller";
    private static final int[] LENGTHS = {2, 3, 7, 16, 31, 64, 65, 129};

    public static void main(String[] args) throws Exception {
        if (hasLinearFallback("declare i32 @JeandleRuntime_string_indexof_linear()", "indexOfIL")) {
            throw new AssertionError("A declaration does not prove a fallback call");
        }
        if (args.length != 0) {
            exercise();
            System.out.println("String search refinement PASSED");
            return;
        }
        for (String width : new String[] {"default", "32"}) {
            Path dumps = Files.createTempDirectory("jeandle-search-refinement");
            Path log = dumps.resolve("compilation.xml");
            System.out.println("SEARCH_REFINEMENT_DUMPS=" + dumps);
            var command = new java.util.ArrayList<String>();
            command.addAll(Arrays.asList(
                    "--patch-module=java.base=" + System.getProperty("test.class.path"),
                    "-Xcomp", "-Xbatch", "-XX:-TieredCompilation", "-XX:+UseJeandleCompiler",
                    "-XX:+UnlockDiagnosticVMOptions", "-XX:+LogCompilation", "-XX:LogFile=" + log,
                    "-XX:+JeandleDumpIR", "-XX:JeandleDumpDirectory=" + dumps,
                    "-XX:CompileCommand=compileonly," + CALLER + "::indexOfI*"));
            if (!width.equals("default")) {
                command.add("-XX:MaxVectorSize=" + width);
                command.add("-XX:JeandleLoopStripMiningIter=32");
            }
            command.add(TestStringSearchRefinement.class.getName());
            command.add("child");
            ProcessTools.executeTestJava(command.toArray(String[]::new))
                    .shouldHaveExitValue(0).shouldContain("String search refinement PASSED");
            System.out.println("SEARCH_REFINEMENT_SEMANTICS=" + width + " PASS");
            String xml = Files.readString(log);
            for (String method : new String[] {"indexOfIL", "indexOfIU", "indexOfIUL"}) {
                if (!xml.lines().anyMatch(line -> line.contains("<nmethod")
                        && line.contains("compiler='jeandle'")
                        && line.contains(CALLER + " " + method + " "))) {
                    throw new AssertionError("Missing executed Jeandle search: " + method);
                }
                try (var files = Files.list(dumps)) {
                    Path irFile = files.filter(path -> path.getFileName().toString()
                            .startsWith("java_lang_JeandleStringIntrinsicCaller_" + method + "_")
                            && path.toString().endsWith("_optimized.ll")).findFirst()
                            .orElseThrow(() -> new AssertionError("Missing search IR: " + method));
                    String ir = Files.readString(irFile);
                    if (method.equals("indexOfIL") && ir.contains("icmp eq <64 x i8>")
                            && !Pattern.compile("(?m)^latin64\\.load[\\w.]*:[^\\n]*\\n +%[\\w.]+ = phi i(?:32|64) ")
                                    .matcher(ir).find()) {
                        throw new AssertionError("Empty Latin1 windows repeat the width dispatch");
                    }
                    if (!hasLinearFallback(ir, method)) {
                        throw new AssertionError("Missing bounded search fallback: " + method);
                    }
                    // The delayed learning budget survives across vector
                    // windows; a fixed third-character probe has no budget.
                    if (!Pattern.compile("phi i32 [^\\n]*\\[ -4, ").matcher(ir).find()) {
                        throw new AssertionError("Missing delayed filter-learning state: " + method);
                    }
                    // A nonempty learned mask contributes a new budget to
                    // the candidate entry; empty masks retain the filter.
                    if (!Pattern.compile("%refinement\\.initial[^=\\n]* = phi i32 [^\\n]*\\[ -4, ")
                            .matcher(ir).find()) {
                        throw new AssertionError("Missing filter-learning budget refresh: " + method);
                    }
                }
            }
        }
    }

    private static boolean hasLinearFallback(String ir, String method) {
        var root = Pattern.compile("(?ms)^define[^\n]*@\"java_lang_JeandleStringIntrinsicCaller_"
                + Pattern.quote(method) + "\\([^\n]*\n(.*?)^\\}").matcher(ir);
        if (!root.find()) return false;
        String body = root.group(1);
        // The fallback is reached through the runtime-defined address global
        // (see template.ll), so the optimized IR carries a call to a folded
        // absolute address instead of a named routine symbol. The budget and
        // refinement patterns below tie the call to the fallback path.
        return Pattern.compile("(?m)^\\s+%[\\w.]+ = (?:tail )?call i32 "
                + "inttoptr \\(i64 \\d+ to ptr\\)\\(").matcher(body).find()
                && Pattern.compile("icmp eq i32 %failures\\.next[\\w.]*, 64")
                        .matcher(body).find()
                && Pattern.compile("%refinement\\.initial[^=\\n]* = phi i32 [^\\n]*\\[ -4, ")
                        .matcher(body).find();
    }

    private static void exercise() throws Exception {
        Class<?> caller = Class.forName(CALLER);
        for (int encoding : new int[] {0, 1, 3}) {
            boolean sourceWide = (encoding & 1) != 0;
            boolean targetWide = (encoding & 2) != 0;
            String name = encoding == 0 ? "indexOfIL" : encoding == 1 ? "indexOfIUL" : "indexOfIU";
            Method method = caller.getMethod(name, byte[].class, int.class,
                    byte[].class, int.class, int.class);
            char base = targetWide ? '\u1261' : 'a';
            for (int length : LENGTHS) {
                for (int period : new int[] {1, 2, 3, 7}) {
                    for (int difference : new int[] {0, 1, 2, length / 2, length - 2}) {
                        if (difference >= length) continue;
                        char[] needle = periodic(length, period, base);
                        needle[difference] = (char) (base + period + 5);
                        for (int hit : new int[] {-1, 17, 73}) {
                            char[] source = periodic(length + 96, period, base);
                            if (hit >= 0) {
                                System.arraycopy(needle, 0, source, hit, needle.length);
                            }
                            for (int from : new int[] {0, 1, 3, 72, 97}) {
                                check(method, source, needle, from, sourceWide, targetWide);
                            }
                        }
                    }
                }
            }
            if (!sourceWide) {
                checkEmptyWindows(method);
            }
            // Each source period rejects a different candidate position.
            // This defeats a single learned filter even for a uniform needle.
            for (int size : new int[] {32, 128, 257, 8192}) {
                char[] reverseSource = new char[size * 8];
                char[] reverseNeedle = new char[size];
                Arrays.fill(reverseSource, base);
                Arrays.fill(reverseNeedle, base);
                for (int i = size / 2 - 1; i < reverseSource.length; i += size / 2) {
                    reverseSource[i] = (char) (base + 1);
                }
                for (int hit : new int[] {-1, size * 6}) {
                    if (hit >= 0) System.arraycopy(reverseNeedle, 0, reverseSource, hit, size);
                    for (int from : new int[] {0, 1, size, size * 6, size * 6 + 1}) {
                        check(method, reverseSource, reverseNeedle, from, sourceWide, targetWide);
                    }
                }
                // A match crossing the boundary of two candidate windows.
                if (size == 257) {
                    System.arraycopy(reverseNeedle, 0, reverseSource, 1024, size);
                    check(method, reverseSource, reverseNeedle, 1, sourceWide, targetWide);
                }
            }
            if (sourceWide == targetWide) {
                // Place the mismatch on either side of a vector-aligned offset.
                int offset = targetWide ? 512 : 1024;
                for (int at : new int[] {offset - 1, offset, offset + 1, 2 * offset}) {
                    char[] pattern = new char[2 * offset + 3];
                    char[] text = new char[pattern.length + 63];
                    Arrays.fill(text, base);
                    Arrays.fill(pattern, base);
                    pattern[at] = (char) (base + 1);
                    check(method, text, pattern, 0, sourceWide, targetWide, -1);
                    System.arraycopy(pattern, 0, text, 1, pattern.length);
                    check(method, text, pattern, 0, sourceWide, targetWide, 1);
                }
                // Long needles with few possible starts stress the last
                // candidate and the transition to the linear fallback.
                int threshold = targetWide ? 32768 : 65536;
                int tail = 64;
                for (int size : new int[] {threshold - 1, threshold, threshold + 1}) {
                    char[] pattern = new char[size];
                    Arrays.fill(pattern, base);
                    for (int candidates : new int[] {1, 2, 5, 6, 7, 17, 20, 34, 35, tail - 1, tail, tail + 1, tail + 2, tail + 3}) {
                        char[] text = new char[size + candidates - 1];
                        Arrays.fill(text, base);
                        pattern[size - 2] = (char) (base + 1);
                        check(method, text, pattern, 0, sourceWide, targetWide, -1);
                        // The unique marker fixes the only possible match.
                        int hit = candidates == 20 ? 1 : candidates - 1;
                        System.arraycopy(pattern, 0, text, hit, size);
                        check(method, text, pattern, 0, sourceWide, targetWide, hit);
                        // A marker in the text moves relative to each start.
                        // A learned filter cannot reject all these candidates.
                        Arrays.fill(text, base);
                        Arrays.fill(pattern, base);
                        text[size - 1] = (char) (base + 1);
                        check(method, text, pattern, 0, sourceWide, targetWide, -1);
                    }
                }
            }
            // Few candidate starts can still require a long preprocessing
            // pass. Cover both an early mismatch and a late first match.
            for (int size : new int[] {1023, 1024, 1025, 32768}) {
                char[] text = new char[size + 512];
                char[] pattern = new char[size];
                Arrays.fill(text, base);
                Arrays.fill(pattern, base);
                for (int i = 255; i < text.length; i += 256) {
                    text[i] = (char) (base + 1);
                }
                check(method, text, pattern, 3, sourceWide, targetWide);
                System.arraycopy(pattern, 0, text, 512, size);
                check(method, text, pattern, 3, sourceWide, targetWide);
            }
            // Learning a late internal position must not extend a partial
            // final vector window past the validated source payload.
            char[] source = new char[120];
            char[] needle = new char[65];
            Arrays.fill(source, base);
            Arrays.fill(needle, base);
            needle[63] = (char) (base + 1);
            for (int from : new int[] {0, 1, 31, 32, 47, 48, 55, 56}) {
                check(method, source, needle, from, sourceWide, targetWide);
            }
            // Several complete matches in the suffix must still return the
            // earliest candidate after many rejected periodic candidates.
            source = new char[384];
            needle = new char[33];
            Arrays.fill(source, base);
            Arrays.fill(needle, base);
            needle[13] = (char) (base + 1);
            for (int hit : new int[] {97, 161, 257}) {
                System.arraycopy(needle, 0, source, hit, needle.length);
            }
            for (int from : new int[] {0, 1, 96, 97, 98, 160, 162, 258}) {
                check(method, source, needle, from, sourceWide, targetWide);
            }
            // An irregular prefix can select a position that ceases to
            // reject candidates in the regular suffix. Refreshing that
            // position must preserve both bounds and earliest-match order.
            for (int period : new int[] {1, 2, 3}) {
                source = periodic(2048, period, base);
                needle = periodic(129, period, base);
                for (int i : new int[] {2, 5, 8, 11, 14, 17, 20, 23}) {
                    source[i] = (char) (base + 4);
                }
                needle[64] = (char) (base + 5);
                for (int hit : new int[] {-1, 97, 385, 1919}) {
                    char[] input = source.clone();
                    if (hit >= 0) {
                        System.arraycopy(needle, 0, input, hit, needle.length);
                    }
                    for (int from : new int[] {0, 1, 22, 23, 24, 31, 32, 96, 98, 384, 386, 1918, 1920}) {
                        check(method, input, needle, from, sourceWide, targetWide);
                    }
                }
            }
        }
    }

    private static void checkEmptyWindows(Method method) throws Exception {
        // Start unaligned, skip two empty windows, then test both halves of
        // the next window and the transition to narrower tail loads.
        int from = 3;
        for (String pattern : new String[] {"request-id=", "level"}) {
            char[] needle = pattern.toCharArray();
            for (int count : new int[] {127, 128, 129, 191, 192, 193, 257}) {
                for (int lane : new int[] {-1, 128, 159, 160, 191, 192, count - 1}) {
                    if (lane >= count) continue;
                    char[] text = new char[from + count + needle.length - 1];
                    Arrays.fill(text, 'x');
                    if (lane >= 0) {
                        System.arraycopy(needle, 0, text, from + lane, needle.length);
                    }
                    check(method, text, needle, from, false, false);
                }
            }
        }
    }

    private static char[] periodic(int count, int period, char base) {
        char[] chars = new char[count];
        for (int i = 0; i < count; i++) {
            chars[i] = (char) (base + i % period);
        }
        return chars;
    }

    private static void check(Method method, char[] source, char[] needle, int from,
                              boolean sourceWide, boolean targetWide) throws Exception {
        int expected = -1;
        for (int i = from; i <= source.length - needle.length; i++) {
            int j = 0;
            while (j < needle.length && source[i + j] == needle[j]) j++;
            if (j == needle.length) {
                expected = i;
                break;
            }
        }
        check(method, source, needle, from, sourceWide, targetWide, expected);
    }

    private static void check(Method method, char[] source, char[] needle, int from,
                              boolean sourceWide, boolean targetWide, int expected) throws Exception {
        int actual = (int) method.invoke(null, encode(source, sourceWide), source.length,
                encode(needle, targetWide), needle.length, from);
        if (actual != expected) {
            throw new AssertionError(method.getName() + ": " + actual + " != " + expected
                    + ", source=" + source.length + ", needle=" + needle.length + ", from=" + from);
        }
    }

    private static byte[] encode(char[] chars, boolean wide) {
        byte[] bytes = new byte[chars.length * (wide ? 2 : 1)];
        boolean little = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
        for (int i = 0; i < chars.length; i++) {
            if (wide) {
                bytes[2 * i] = (byte) (little ? chars[i] : chars[i] >>> 8);
                bytes[2 * i + 1] = (byte) (little ? chars[i] >>> 8 : chars[i]);
            } else {
                bytes[i] = (byte) chars[i];
            }
        }
        return bytes;
    }
}
