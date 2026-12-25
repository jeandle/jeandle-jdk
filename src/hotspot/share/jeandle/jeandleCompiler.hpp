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

#ifndef SHARE_JEANDLE_COMPILER_HPP
#define SHARE_JEANDLE_COMPILER_HPP

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/Support/MemoryBuffer.h"
#include "llvm/Target/TargetMachine.h"

#include <memory>

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "compiler/abstractCompiler.hpp"
#include "compiler/compilerDirectives.hpp"
#include "compiler/methodMatcher.hpp"

class JeandleCompiler : public AbstractCompiler {
 public:
  // Creation.
  JeandleCompiler() : AbstractCompiler(compiler_jeandle),
                      _data_layout(),
                      _template_buffer(nullptr) {};

  // Name of this compiler.
  virtual const char* name() { return "Jeandle"; }

  // Initialization.
  virtual void initialize();

  // Compilation entry point for methods.
  virtual void compile_method(ciEnv* env, ciMethod* target, int entry_bci, bool install_code, DirectiveSet* directive);

  virtual void stopping_compiler_thread(CompilerThread* current) { 
    delete _target_machine;
    _target_machine = nullptr;
  }

  // Print compilation timers and statistics.
  virtual void print_timers();

  bool initialize_target_machine();
  bool matches_dump_ir_filter(ciMethod* root) const;

  static llvm::TargetMachine* target_machine() { 
    assert(_target_machine != nullptr, "target machine must not be null");
    return _target_machine; 
  }

  llvm::DataLayout* data_layout() { return &_data_layout; }

 private:
  // TargetMachine is not multi-thread safe, so make it thread local here.
  static THREAD_LOCAL llvm::TargetMachine* _target_machine;

  llvm::DataLayout _data_layout;

  // Read the template file into a global read-only memory buffer to ensure thread safety.
  std::unique_ptr<llvm::MemoryBuffer> _template_buffer;

  // Published with the initialized compiler state; never changed by compilations.
  std::unique_ptr<BasicMatcher> _dump_ir_filter;
  bool _invalid_dump_ir_filter = false;

  void initialize_dump_ir_filter();

  bool initialize_template_buffer();

  bool initialize_commandline_options();

  bool initialize_dynamic_library();
};

#endif // SHARE_JEANDLE_COMPILER_HPP
