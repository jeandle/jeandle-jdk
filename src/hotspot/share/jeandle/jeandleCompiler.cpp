/*
 * Copyright (c) 2025, the Jeandle-JDK Authors. All Rights Reserved.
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
#include "llvm/Bitcode/BitcodeWriter.h"
#include "llvm/IRReader/IRReader.h"
#include "llvm/MC/TargetRegistry.h"
#include "llvm/Support/ErrorHandling.h"
#include "llvm/Support/SmallVectorMemoryBuffer.h"
#include "llvm/Support/SourceMgr.h"
#include "llvm/TargetParser/Host.h"

#include "jeandle/jeandleCompilation.hpp"
#include "jeandle/jeandleCompiler.hpp"
#include "jeandle/jeandleRuntimeRoutine.hpp"
#include "jeandle/jeandleType.hpp"
#include "jeandle/jeandleUtils.hpp"
#include "jeandle/jeandle_globals.hpp"
#include "jeandle/jeandleVMCallback.hpp"
#include "jeandle/templatemodule/jeandleRuntimeDefinedJavaOps.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciMethod.hpp"
#include "ci/ciUtilities.inline.hpp"
#include "runtime/arguments.hpp"
#include "runtime/globals_extension.hpp"
#include "runtime/handles.inline.hpp"

void compiler_stubs_init(bool in_compiler_thread);

namespace {

void jeandle_llvm_fatal_error_handler(void* user_data, const char* reason, bool gen_crash_diag) {
  (void)user_data;
  (void)gen_crash_diag;
  const char* message = (reason != nullptr) ? reason : "unknown LLVM fatal error";
  fatal("LLVM fatal error: %s", message);
}

void install_jeandle_llvm_fatal_error_handler() {
  static bool installed = false;
  if (!installed) {
    llvm::install_fatal_error_handler(jeandle_llvm_fatal_error_handler, nullptr);
    installed = true;
  }
}

} // anonymous namespace

THREAD_LOCAL llvm::TargetMachine* JeandleCompiler::_target_machine = nullptr;

bool JeandleCompiler::initialize_target_machine() {
  llvm::Triple target_triple = llvm::Triple(llvm::sys::getProcessTriple());

  std::string err_msg;
  const llvm::Target* target = llvm::TargetRegistry::lookupTarget(target_triple, err_msg);
  if (!target) {
    fatal("Cannot create LLVM target machine: %s", err_msg.c_str());
  }
  if (!target->hasJIT()) {
    fatal("Target has no JIT support");
  }

  llvm::TargetOptions options;
  llvm::SubtargetFeatures features;
  options.EmitStackSizeSection = true;

  std::string cpu = llvm::sys::getHostCPUName().str();
  if (cpu.empty()) {
    cpu = "generic";
  }

  llvm::StringMap<bool> host_features = llvm::sys::getHostCPUFeatures();
  for (const auto& feature : host_features) {
    if (feature.second) {
      features.AddFeature(feature.first());
    }
  }

  apply_vm_flag_feature_overrides(features);

  _target_machine = target->createTargetMachine(target_triple, cpu, features.getString(), options,
                                                llvm::Reloc::Model::PIC_, llvm::CodeModel::Model::Small,
                                                llvm::CodeGenOptLevel::Aggressive, true/* JIT */);
  return _target_machine != nullptr;
}

void JeandleCompiler::initialize() {
  // Per compiler thread initialization:
  if (!initialize_target_machine()) {
    set_state(failed);
    return;
  }

  // Per JeandleCompiler initialization:
  if (should_perform_init()) {
    llvm::DataLayout target_data_layout = _target_machine->createDataLayout();
    std::string data_layout_string = target_data_layout.getStringRepresentation();
    if (UseCompressedOops) {
      data_layout_string += "-p3:32:32:32"; // for narrow oop
    }
    _data_layout = llvm::DataLayout(data_layout_string);

    initialize_dump_ir_filter();
    install_jeandle_llvm_fatal_error_handler();

    if (!initialize_commandline_options()) {
      set_state(failed);
      return;
    }
    // Jeandle can be the only compiler in a VM configured with delayed
    // compiler-stub generation. Generate the platform StubRoutines before
    // registering direct runtime entries (including SHA compression stubs).
    compiler_stubs_init(true /* in_compiler_thread */);
    if (!JeandleRuntimeRoutine::generate(target_machine(), data_layout())) {
      set_state(failed);
      return;
    }
    if (!initialize_template_buffer()) {
      set_state(failed);
      return;
    }
    if (!initialize_dynamic_library()) {
      set_state(failed);
      return;
    }
#ifdef ASSERT
    for (auto& routine_entry : JeandleRuntimeRoutine::routine_entry()) {
      assert(DynamicLibrary::SearchForAddressOfSymbol(routine_entry.first().data()) == nullptr, "overlapping symbol");
    }
#endif
    JeandleVMCallback::register_callbacks();
    set_state(initialized);
  }
}

void JeandleCompiler::compile_method(ciEnv* env, ciMethod* target, int entry_bci, bool install_code, DirectiveSet* directive) {
  ResourceMark rm;
  JeandleCompilation compilation(target_machine(), data_layout(), env, target, entry_bci, install_code, directive, _template_buffer.get());
}

void JeandleCompiler::print_timers() {
  JeandleCompilation::print_timers();
}

void JeandleCompiler::initialize_dump_ir_filter() {
  if (JeandleDumpIRFilter == nullptr || *JeandleDumpIRFilter == '\0') {
    return;
  }
  // BasicMatcher canonicalizes the pattern in place. Keep the JVM flag intact.
  std::string pattern(JeandleDumpIRFilter);
  const char* error_msg = nullptr;
  _dump_ir_filter.reset(BasicMatcher::parse_method_pattern(pattern.data(), error_msg,
                                                           false /* expect_trailing_chars */));
  if (error_msg != nullptr) {
    _invalid_dump_ir_filter = true;
    warning("Invalid JeandleDumpIRFilter: %s; Java method IR dumps disabled", error_msg);
  }
}

bool JeandleCompiler::matches_dump_ir_filter(ciMethod* root) const {
  if (_dump_ir_filter == nullptr) {
    return !_invalid_dump_ir_filter;
  }
  VM_ENTRY_MARK;
  return _dump_ir_filter->match(methodHandle(THREAD, root->get_Method()));
}

bool JeandleCompiler::initialize_template_buffer() {
  llvm::LLVMContext tmp_context;
  llvm::SMDiagnostic error;

  std::unique_ptr<llvm::Module> template_module = llvm::parseIRFile(Arguments::get_jeandle_template_path(), error, tmp_context);
#ifdef ASSERT
  if (template_module == nullptr) {
    tty->print_cr("Error parsing template module from file '%s':", Arguments::get_jeandle_template_path());
    tty->print_cr("  Line: %d, Column: %d", error.getLineNo(), error.getColumnNo());
    tty->print_cr("  Filename: %s", error.getFilename().str().c_str());
    tty->print_cr("  Message: %s", error.getMessage().str().c_str());
    tty->print_cr("  Line contents: %s", error.getLineContents().str().c_str());
    fatal("cannot create template module from file '%s'", Arguments::get_jeandle_template_path());
  }
#endif

  if (template_module == nullptr) {
    return false;
  }

  bool failed = RuntimeDefinedJavaOps::define_all(*template_module);
  assert(!failed, "cannot define runtime defined JavaOps: %s", RuntimeDefinedJavaOps::error_msg());
  if (failed) {
    return false;
  }

  if (UseVectorizedHashCodeIntrinsic) {
    JeandleRuntimeRoutine::declare_hashcode_stubs(*template_module);
  }

  llvm::SmallVector<char, 0> bitcode_buffer;
  llvm::raw_svector_ostream bitcode_stream(bitcode_buffer);
  llvm::WriteBitcodeToFile(*template_module, bitcode_stream);

  _template_buffer = std::make_unique<llvm::SmallVectorMemoryBuffer>(std::move(bitcode_buffer), "template module", false);
  assert(_template_buffer != nullptr, "cannot initialize template module buffer");
  return _template_buffer != nullptr;
}

bool JeandleCompiler::initialize_commandline_options() {
    std::vector<std::string> argv_string = {
      "placeholder",
      ImplicitNullChecks ? "-enable-implicit-null-checks=true" : "-enable-implicit-null-checks=false",
      "-imp-null-check-page-size=" + std::to_string(os::vm_page_size()),
      // Drive both short-loop poll elimination and strip mining from the
      // Jeandle-specific iteration budget.
      "-jeandle-loop-strip-mining-iter=" + std::to_string(JeandleLoopStripMiningIter)
    };

    // Forward the relevant JVM flags to Jeandle-LLVM cl::opts. Their values
    // are fixed for the lifetime of the VM, so they are passed once here
    // rather than per compilation. An option repeated in JeandleLLVMOptions
    // overrides the forwarded value (llvm::cl takes the last occurrence).
    argv_string.push_back(JeandleDoPEA ? "-jeandle-pea=true" : "-jeandle-pea=false");
    argv_string.push_back(JeandleEliminateLocks ? "-jeandle-pea-eliminate-locks=true"
                                                : "-jeandle-pea-eliminate-locks=false");
    if (Inline) {
      argv_string.push_back("-jeandle-inline=default");
    } else if (InlineAccessors) {
      argv_string.push_back("-jeandle-inline=accessors-only");
    } else {
      argv_string.push_back("-jeandle-inline=off");
    }

    if (JeandleLLVMOptions != nullptr) {
      // Tokenize the user-provided LLVM options string.
      const char* p = JeandleLLVMOptions;
      while (*p != '\0') {
        while (*p == ' ') p++;
        if (*p == '\0') break;
        const char* start = p;
        while (*p != ' ' && *p != '\0') p++;
        argv_string.emplace_back(start, p);
      }
    }

    std::vector<const char*> argv;
    for (const auto& s : argv_string) {
        argv.push_back(s.c_str());
    }

    return llvm::cl::ParseCommandLineOptions(argv.size(), argv.data());
}

bool JeandleCompiler::initialize_dynamic_library() {
  return !DynamicLibrary::LoadLibraryPermanently(LibmName);
}
