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
 */

#include "precompiled.hpp"
#include "compiler/compileBroker.hpp"
#include "runtime/vm_version.hpp"
#include "unittest.hpp"

#ifdef JEANDLE
#include "jeandle/jeandleRuntimeRoutine.hpp"
#endif

#ifdef JEANDLE
// Jeandle's Base64 decode kernels are generated on the compiler thread once the
// Jeandle compiler is initialized, wherever they replace
// StubRoutines::base64_decodeBlock: the AVX-512 VBMI kernel by default and,
// with -XX:UseAVX=2, the AVX2 kernel:
//   GTEST="VM_OPTIONS=-XX:UseAVX=2"
// jeandleRuntimeRoutine.hpp pulls LLVM headers after precompiled.hpp, as
// compileBroker.cpp does with jeandleCompiler.hpp.
#if defined(AMD64) && !defined(_WIN64)

static bool jeandle_initialized() {
  AbstractCompiler* compiler = CompileBroker::compiler(CompLevel_full_optimization);
  if (compiler == nullptr || !compiler->is_jeandle()) {
    tty->print_cr("The Jeandle compiler is disabled; skipped.");
    return false;
  }
  // Compiler threads initialize the compiler asynchronously at startup.
  for (int i = 0; i < 3000 && !compiler->is_initialized() && !compiler->is_failed(); i++) {
    os::naked_short_sleep(10);
  }
  if (!compiler->is_initialized()) {
    tty->print_cr("The Jeandle compiler is %s; skipped.",
                  compiler->is_failed() ? "failed" : "still initializing");
  }
  return compiler->is_initialized();
}

TEST_VM(JeandleRuntimeRoutine, base64_decode_tail) {
  if (!jeandle_initialized()) {
    return;
  }
  if (!JeandleRuntimeRoutine::base64_decode_stub_selected()) {
    tty->print_cr("No Jeandle Base64 decode kernel replaces the shared stub on this CPU; skipped.");
    return;
  }
  address entry = JeandleRuntimeRoutine::find_routine_entry("base64_decode_stub");
  ASSERT_NE(entry, nullptr) << "Jeandle Base64 decode kernel is not registered";

  typedef int (*decode_fn)(address, size_t, size_t, address, size_t, size_t, size_t);
  decode_fn decode = CAST_TO_FN_PTR(decode_fn, entry);
  const bool vbmi = VM_Version::supports_avx512_vbmi() && VM_Version::supports_avx512bw()
      && VM_Version::supports_bmi2();
  unsigned char source[512];
  unsigned char dest[320];

  // Decodes source[sp, sl) into dest[sp, ...) and expects `expected` zero
  // bytes there and nothing written elsewhere.
  auto check = [&](size_t sp, size_t sl, size_t url, size_t mime,
                  size_t expected, const char* what) {
    memset(dest, 0x5a, sizeof(dest));
    int written = decode(source, sp, sl, dest, sp, url, mime);
    ASSERT_EQ((size_t)written, expected) << what << " written=" << written;
    for (size_t i = 0; i < sizeof(dest); i++) {
      bool decoded = i >= sp && i < sp + expected;
      ASSERT_EQ(dest[i], decoded ? 0 : 0x5a) << what << " index=" << i;
    }
  };

  // Each complete AAAA atom represents three zero bytes.
  for (size_t length = 4; length <= 160; length += 4) {
    for (size_t padding = 0; padding <= 2; padding++) {
      for (size_t offset = 0; offset <= 3; offset++) {
        for (size_t url = 0; url <= 1; url++) {
          memset(source, 'A', sizeof(source));
          memset(source + offset + length - padding, '=', padding);
          size_t capacity = length / 4 * 3 - padding;
          // A padding atom is left to the Java decoder unless the AVX-512
          // kernel reaches it in its final masked fragment; valid input never
          // has anything stored past the reported length.
          bool fragment_decodes_padding = vbmi && length >= 32 && length % 64 != 0;
          size_t expected = (padding == 0 || fragment_decodes_padding)
              ? capacity : capacity + padding - 3;
          check(offset, offset + length, url, 0, expected, "padding");
        }
      }
    }
  }
  // MIME: decoding stops at a line separator however long the input is, and
  // the separator is left to the Java decoder. Line lengths cover a vector
  // block with the separator inside it and one that ends exactly before it.
  for (size_t line : {4, 32, 40, 64, 72, 76, 128, 156}) {
    for (size_t offset = 0; offset <= 3; offset++) {
      memset(source, 'A', sizeof(source));
      source[offset + line] = '\r';
      source[offset + line + 1] = '\n';
      check(offset, offset + line + 2 + 16, 0, 1, line / 4 * 3, "mime line");
    }
  }
  // A line of whole vectors followed by a separator and one more vector of
  // characters: nothing overwrites bytes a wide store would add past the
  // decoded ones, and the MIME destination has no room for them.
  for (size_t line : {32, 64, 96, 128}) {
    for (size_t offset = 0; offset <= 3; offset++) {
      memset(source, 'A', sizeof(source));
      source[offset + line] = '\r';
      source[offset + line + 1] = '\n';
      check(offset, offset + line + 2 + 30, 0, 1, line / 4 * 3, "mime vector line");
    }
  }
  // Padding that leaves a fragment of 1 to 3 characters after the last
  // block cannot start an atom: nothing is decoded, and the AVX-512 kernel
  // must not strip padding from such a fragment to size its store mask.
  for (size_t tail : {1, 2, 3}) {
    for (size_t blocks : {1, 2, 4}) {
      for (size_t mime = 0; mime <= 1; mime++) {
        for (size_t offset = 0; offset <= 3; offset++) {
          memset(source, 'A', sizeof(source));
          memset(source + offset + 64 * blocks, '=', tail);
          // The AVX2 kernel leaves the atom holding the padding to Java.
          size_t expected = vbmi ? 48 * blocks : 48 * blocks - 3;
          check(offset, offset + 64 * blocks + tail, 0, mime, expected, "padding fragment");
        }
      }
    }
  }
}
#endif // AMD64 && !_WIN64
#endif // JEANDLE
