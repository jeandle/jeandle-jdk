/*
 * Copyright (c) 2025, 2026, the Jeandle-JDK Authors. All Rights Reserved.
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

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/IR/Jeandle/Attributes.h"
#include "llvm/IR/Jeandle/GCStrategy.h"
#include "llvm/TargetParser/SubtargetFeature.h"
#include <string>

#include "jeandle/jeandleUtils.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "runtime/arguments.hpp"
#include "runtime/globals_extension.hpp"
#include "runtime/vm_version.hpp"

bool jeandle_use_neon() {
  // UseNeon defaults to false for CRC32. Only an explicit -UseNeon
  // overrides the target's Advanced SIMD feature for Jeandle.
  return VM_Version::supports_asimd() && (!FLAG_IS_CMDLINE(UseNeon) || UseNeon);
}

void apply_vm_flag_feature_overrides(llvm::SubtargetFeatures& features) {
  if (!UseAES) {
    features.AddFeature("aes", false);
  }
  if (!UseSHA) {
    features.AddFeature("sha2", false);
    features.AddFeature("sha3", false);
  }
  if (!jeandle_use_neon()) {
    features.AddFeature("neon", false);
  }
  if (!UseCRC32) {
    features.AddFeature("crc", false);
  }
  if (!UseLSE) {
    features.AddFeature("lse", false);
  }
  // TODO: SVE is disabled as a workaround. When LLVM uses SVE registers, it
  // generates `addvl sp, sp, #-N` in the prologue to allocate variable-length
  // spill space. But HotSpot's frame_size is a compile-time constant and cannot
  // include the addvl portion, causing GC stack walks to miscalculate sender_sp
  // and crash (SIGSEGV or heap assertion failures).
  features.AddFeature("sve2", false);
  features.AddFeature("sve", false);
}

void JeandleFuncSig::setup_description(llvm::Function* func, ciMethod* method, bool is_stub) {
  func->setCallingConv(llvm::CallingConv::Hotspot_JIT);

  func->setGC(llvm::jeandle::JeandleGC);

  if (!is_stub) {
    assert(method != nullptr, "Java method function must have a ciMethod");
    func->addFnAttr(llvm::Attribute::get(func->getContext(),
                                         llvm::jeandle::Attribute::JavaMethod,
                                         std::to_string((uintptr_t)method)));
    if (method->is_accessor()) {
      func->addFnAttr(llvm::Attribute::get(func->getContext(),
                                           llvm::jeandle::Attribute::JavaAccessorMethod));
    }
    llvm::GlobalVariable* personality_func = func->getParent()->getGlobalVariable("jeandle.personality");
    assert(personality_func != nullptr, "no personality function");
    func->setPersonalityFn(personality_func);
  }

  if (UseCompressedOops) {
    func->addFnAttr(llvm::Attribute::get(func->getContext(), llvm::jeandle::Attribute::UseCompressedOops));
  }

  // HotSpot locates caller frames using a fixed stack-pointer adjustment.
  func->addFnAttr("no-realign-stack");

  // Always disable tail call for jeandle, to ensure the correct stack states.
  func->addFnAttr("disable-tail-calls", "true");
}
