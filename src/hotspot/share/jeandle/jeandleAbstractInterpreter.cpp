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

#include "classfile/vmIntrinsics.hpp"
#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/Analysis/ConstantFolding.h"
#include "llvm/Analysis/LoopInfo.h"
#include "llvm/IR/Attributes.h"
#include "llvm/IR/Dominators.h"
#include "llvm/IR/Intrinsics.h"
#include "llvm/IR/MDBuilder.h"
#include "llvm/IR/Jeandle/Attributes.h"
#include "llvm/IR/Jeandle/Deoptimization.h"
#include "llvm/IR/Jeandle/GCStrategy.h"
#include "llvm/IR/Jeandle/JavaType.h"
#include "llvm/IR/Jeandle/MemoryBarrier.h"
#include "llvm/IR/Jeandle/Metadata.h"
#include "llvm/IR/Jeandle/OopCast.h"
#include <string>

#include "jeandle/jeandleAbstractInterpreter.hpp"
#include "jeandle/jeandleCompiledCall.hpp"
#include "jeandle/jeandleCompiledCode.hpp"
#include "jeandle/jeandleIntrinsicLowering.hpp"
#include "jeandle/jeandleRuntimeRoutine.hpp"
#include "jeandle/jeandleType.hpp"
#include "jeandle/jeandleUtils.hpp"
#include "jeandle/jeandleVMCallback.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciInstance.hpp"
#include "ci/ciMethodBlocks.hpp"
#include "ci/ciMethodData.hpp"
#include "ci/ciObjArrayKlass.hpp"
#include "ci/ciSymbols.hpp"
#include "ci/ciTypeFlow.hpp"
#include "oops/arrayOop.hpp"
#include "oops/klass.hpp"
#include "classfile/javaClasses.hpp"
#include "code/oopRecorder.hpp"
#include "compiler/compilerDirectives.hpp"
#include "compiler/compileTask.hpp"
#include "gc/shared/gc_globals.hpp"
#include "interpreter/interpreter.hpp"
#include "logging/log.hpp"
#include "runtime/globals.hpp"
#include "runtime/sharedRuntime.hpp"
#include "runtime/stubRoutines.hpp"
#include "utilities/ostream.hpp"

using llvm::jeandle::DeoptValueEncoding;
using llvm::jeandle::HotspotBasicType;

JeandleVMState::JeandleVMState(int max_stack, int max_locals, llvm::LLVMContext *context) :
                               _stack(), _locals(max_locals), _locks(), _context(context) {
  _stack.reserve(max_stack);
}

JeandleVMState::JeandleVMState(JeandleVMState* copy_from, bool clear_stack) :
                               _stack(),
                               _locals(copy_from->_locals),
                               _locks(copy_from->_locks),
                               _context(copy_from->_context) {
  _stack.reserve(copy_from->_stack.capacity());
  if (!clear_stack) {
    _stack.append(copy_from->_stack);
  }
}

JeandleVMState* JeandleVMState::copy(bool clear_stack) {
  JeandleVMState* copied =  new JeandleVMState(this, clear_stack);
  return copied;
}

JeandleVMState* JeandleVMState::copy_for_exception_handler(llvm::Value* exception_oop) {
  JeandleVMState* copied = copy(true);
  copied->apush(exception_oop);
  return copied;
}

// Like C1's ValueStack::is_same.
bool JeandleVMState::match(JeandleVMState* to_match) {
  if (_locals.size() != to_match->_locals.size()) {
    return false;
  }

  if (_stack.size() != to_match->_stack.size()) {
    return false;
  }

  for (size_t i = 0; i < _stack.size(); i++) {
    if (_stack[i].is_null()) {
      if (!to_match->_stack[i].is_null()) {
        return false;
      }
      continue;
    }

    if (to_match->_stack[i].is_null()) {
      return false;
    }

    // For call instructions, getType() returns the return type.
    if (_stack[i].value()->getType() != to_match->_stack[i].value()->getType()) {
      return false;
    }
  }

  if (_locks.size() != to_match->_locks.size()) {
    return false;
  }

  for (size_t i = 0; i < _locks.size(); i++) {
    if (!_locks[i].equals(to_match->_locks[i])) {
      return false;
    }
  }

  return true;
}

bool JeandleVMState::update_phi_nodes(JeandleVMState* income_jvm, llvm::BasicBlock* income_block, bool is_osr) {
  if (!match(income_jvm)) {
    return false;
  }

  llvm::SmallVector<TypedValue>& income_locals = income_jvm->_locals;
  llvm::SmallVector<TypedValue>& income_stack = income_jvm->_stack;

  if (is_osr) {
    // For OSR compilation, monitor objects may originate from multiple incoming
    // control flow paths (e.g., the OSR entry and the outer loop).
    // We create PHI nodes to ensure monitor object consistency across these paths.
    for (size_t i = 0; i < income_jvm->locks_size(); i++) {
      assert(!income_jvm->lock_at(i).is_null(), "null lock");
      assert(!lock_at(i).is_null(), "null lock");
      assert(lock_at(i).lock() == income_jvm->lock_at(i).lock(), "unbalanced monitors");

      llvm::PHINode* phi_node = llvm::cast<llvm::PHINode>(lock_at(i).object().value());

      phi_node->addIncoming(income_jvm->lock_at(i).object().value(), income_block);
    }
  }

  // Create phi nodes for locals.
  for (size_t i = 0; i < _locals.size(); i++) {
    if (_locals[i].is_null()) {
      continue;
    }

    llvm::PHINode* phi_node = llvm::dyn_cast<llvm::PHINode>(_locals[i].value());
    JEANDLE_ERROR_ASSERT_AND_RET_ON_FAIL(phi_node != nullptr, "local state is not a PHI at VM merge", false);

    if (income_locals[i].is_null() || phi_node->getType() != income_locals[i].value()->getType()) {
      // A local can be dead on one incoming edge or have an incompatible
      // representation after bytecode slot reuse. The verifier guarantees that
      // a live local has a consistent type at a real merge, so this slot is
      // dead at the merge. If the PHI is already referenced by compiled code
      // or deopt metadata, replace those uses with a type-correct constant
      // before discarding the PHI.
      if (!phi_node->use_empty()) {
        phi_node->replaceAllUsesWith(llvm::Constant::getNullValue(phi_node->getType()));
      }
      phi_node->eraseFromParent();
      invalidate_local(i);
      continue;
    }

    phi_node->addIncoming(income_locals[i].value(), income_block);
  }

  // Create phi nodes for stack.
  for (size_t i = 0; i < _stack.size(); i++) {
    if (_stack[i].is_null()) {
      continue;
    }

    llvm::PHINode* phi_node = llvm::dyn_cast<llvm::PHINode>(_stack[i].value());
    JEANDLE_ERROR_ASSERT_AND_RET_ON_FAIL(phi_node != nullptr, "stack state is not a PHI at VM merge", false);

    phi_node->addIncoming(income_stack[i].value(), income_block);
  }

  return true;
}

void JeandleVMState::invalidate_debug_only_locals(MethodLivenessResult raw_liveness) {
  if (!raw_liveness.is_valid()) {
    return;
  }
  assert((size_t)raw_liveness.size() == _locals.size(), "liveness size must match locals");

  for (size_t i = 0; i < _locals.size(); ++i) {
    if (raw_liveness.at(i) || _locals[i].is_null()) {
      continue;
    }

    llvm::PHINode* phi_node = llvm::dyn_cast<llvm::PHINode>(_locals[i].value());
    JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(phi_node != nullptr, "debug-only local is not a PHI");
    JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(phi_node->use_empty(), "debug-only local has unexpected LLVM uses");
    phi_node->eraseFromParent();
    invalidate_local(i);
  }
}

// Stack operations:

void JeandleVMState::push(BasicType type, llvm::Value* value) {
  assert(value != nullptr, "null value to push");
  assert(value->getType() == JeandleType::java2llvm(type, *_context), "type must match");
  _stack.push_back(TypedValue(type, value));
  if (is_double_word_type(type)) {
    _stack.push_back(TypedValue::null_value());
  }
}

llvm::Value* JeandleVMState::pop(BasicType type) {
  if (is_double_word_type(type)) {
    assert(_stack.back().is_null(), "hi-word of doubleword value must be null");
    _stack.pop_back();
  }
  TypedValue v = _stack.back();
  assert(v.value() != nullptr, "null value to pop");
  assert(v.computational_type() == JeandleType::actual2computational(type), "type must match");
  _stack.pop_back();
  return v.value();
}

// Locals operations:

llvm::Value* JeandleVMState::load(BasicType type, int index) {
  assert(!is_double_word_type(type) || _locals[index + 1].is_null(), "hi-word of doubleword value must be null");
  TypedValue v = _locals[index];
  assert(v.value() != nullptr, "null value to load");
  assert(v.computational_type() == JeandleType::actual2computational(type), "type must match");
  return v.value();
}

void JeandleVMState::store(BasicType type, int index, llvm::Value* value) {
  assert(value != nullptr, "null value to store");
  assert(value->getType() == JeandleType::java2llvm(type, *_context), "type must match");
  if (index > 0) {
    // When overwriting local i, check if i - 1 was the start of a double word local and kill it.
    TypedValue prev = _locals[index - 1];
    if ((!prev.is_null()) && JeandleType::is_double_word_type(prev.value()->getType())) {
      _locals[index - 1] = TypedValue::null_value();
    }
  }
  _locals[index] = TypedValue(type, value);
  if (is_double_word_type(type)) {
    _locals[index + 1] = TypedValue::null_value();
  }
}


llvm::SmallVector<llvm::Value*> JeandleVMState::deopt_args(llvm::IRBuilder<>& builder,
                                                           MethodLivenessResult liveness,
                                                           const JeandleParseContext& parse_context,
                                                           int bci,
                                                           bool should_reexecute) {
#ifdef ASSERT
  if (log_is_enabled(Trace, jeandle)) {
    tty->print_cr("Build deopt bundle at bci %d :", bci);
  }
#endif

  llvm::SmallVector<llvm::Value*> args;
  // Total   deopt bundle: [Root deopt bundle] + [Inlined deopt bundle] + [Inlined deopt bundle] + ...
  // Root    deopt bundle:                |--- should_reexecute ---|--- bci ---|--- bci ---|--- locals ---|--- stack ---|--- monitor ---|--- orig_pc ---|
  // Inlined deopt bundle: |--- method ---|--- should_reexecute ---|--- bci ---|--- bci ---|--- locals ---|--- stack ---|--- monitor ---|--- orig_pc ---|
  // The duplicated BCI intentionally breaks the usual marker/value layout used
  // by other deopt values. After inlining, deopt bundles are appended scope by
  // scope: the root scope appears first, and the current method scope appears
  // last. A pure marker/value layout would force the backend to scan from the
  // front to find values, even though inline handling usually needs the last
  // scope first. Using bci+bci gives the backend a cheap postorder search key
  // for the current method scope. It also makes the IR easier to inspect by
  // eye: the BCI position and value are visible directly as a duplicated int32.
  // PEA scalar rewriting of these values is handled on the LLVM side.

  if (parse_context.is_inlinee()) {
    uint64_t encode = DeoptValueEncoding(0, DeoptValueEncoding::MethodType, llvm::jeandle::T_METADATA).encode();
#ifdef ASSERT
    if (log_is_enabled(Trace, jeandle)) {
      print_deopt_value(DeoptValueEncoding::decode(encode));
    }
#endif
    args.push_back(builder.getInt64(encode));
    args.push_back(builder.getInt64(uint64_t(parse_context.method())));
  }

  // should_reexecute is explicitly set by intrinsic lowering (e.g. addExact's
  // overflow trap) to force reexecution of the current bci on deopt, matching
  // C2's should_reexecute semantics for intrinsic-emitted uncommon traps.
  //
  // Pushed as i64 (not i32) so it can't be confused with the duplicated-BCI
  // marker below: the marker is identified by two adjacent i32 values, and
  // should_reexecute (0 or 1) can easily collide with a small bci value.
  args.push_back(builder.getInt64(should_reexecute ? 1 : 0));

  // Duplicate the BCI as a BCI marker for the LLVM backend.
  // Keep TestScopeValues.java in sync with this duplicated-BCI convention.
  args.push_back(builder.getInt32(bci));
  args.push_back(builder.getInt32(bci));
  for (size_t i = 0; i < _locals.size(); i++) {
    bool is_double_word = !_locals[i].is_null() &&
                          is_double_word_type(_locals[i].computational_type());
    // A local dead at this bci is encoded as T_ILLEGAL so it doesn't pin a value
    // live across the deopt point. A dead double-word local emits two T_ILLEGAL
    // slots (one per word) so the two-slot layout of later locals stays aligned.
    bool dead = !_locals[i].is_null() && liveness.is_valid() && !liveness.at(i);
    if (!_locals[i].is_null() && !dead) {
      uint64_t encode = DeoptValueEncoding(i, DeoptValueEncoding::LocalType,
          static_cast<HotspotBasicType>(_locals[i].computational_type())).encode();
#ifdef ASSERT
      if (log_is_enabled(Trace, jeandle)) {
        print_deopt_value(DeoptValueEncoding::decode(encode));
      }
#endif
      args.push_back(builder.getInt64(encode));
      args.push_back(_locals[i].value());
      if (is_double_word) {
        i++;
      }
    } else {
      // null local, or a local dead at this bci: replace with {T_ILLEGAL, 0}.
      // A dead double-word local takes two illegal slots, indexed i and i+1.
      int slots = (!_locals[i].is_null() && is_double_word) ? 2 : 1;
      for (int s = 0; s < slots; s++) {
        uint64_t encode = DeoptValueEncoding(i + s, DeoptValueEncoding::LocalType,
            llvm::jeandle::T_ILLEGAL).encode();
#ifdef ASSERT
        if (log_is_enabled(Trace, jeandle)) {
          print_deopt_value(DeoptValueEncoding::decode(encode));
        }
#endif
        args.push_back(builder.getInt64(encode));
        args.push_back(builder.getInt32(0));
      }
      if (!_locals[i].is_null() && is_double_word) {
        i++;
      }
    }
  }
  for (size_t i = 0; i < _stack.size(); i++) {
    if (!_stack[i].is_null()) {
      uint64_t encode = DeoptValueEncoding(i, DeoptValueEncoding::StackType,
          static_cast<HotspotBasicType>(stack_computational_type_at(i))).encode();
#ifdef ASSERT
      if (log_is_enabled(Trace, jeandle)) {
        print_deopt_value(DeoptValueEncoding::decode(encode));
      }
#endif
      args.push_back(builder.getInt64(encode));
      args.push_back(_stack[i].value());
      if (is_double_word_type(stack_computational_type_at(i))) {
        i++;
      }
    } else {
      // replace with {T_ILLEGAL, 0}
      uint64_t encode = DeoptValueEncoding(i, DeoptValueEncoding::StackType, llvm::jeandle::T_ILLEGAL).encode();
#ifdef ASSERT
      if (log_is_enabled(Trace, jeandle)) {
        print_deopt_value(DeoptValueEncoding::decode(encode));
      }
#endif
      args.push_back(builder.getInt64(encode));
      args.push_back(builder.getInt64(0));
    }
  }
  for (size_t i = 0; i < _locks.size(); i++) {
    assert(!_locks[i].is_null(), "sanity");
    TypedValue obj = _locks[i].object();
    assert(obj.computational_type() == T_OBJECT, "should be object type");
    llvm::Value* lock = _locks[i].lock();
    // The monitor encoding's Index field is a kind discriminant consumed by the
    // HotSpot parser (see DeoptValueEncoding::MonitorType in Deoptimization.h):
    // index=0 = REAL (non-eliminated) lock, owner = a live oop. The frontend
    // always emits real locks (PEA lock elision + deopt reconstruction is the
    // LLVM transform's job), so index is always 0 here. The lock's position in
    // the monitors array (i) is its identity; it is NOT carried in the encoding.
    uint64_t encode = DeoptValueEncoding(0, DeoptValueEncoding::MonitorType,
                                        static_cast<HotspotBasicType>(obj.computational_type())).encode();
#ifdef ASSERT
    if (log_is_enabled(Trace, jeandle)) {
      print_deopt_value(DeoptValueEncoding::decode(encode));
    }
#endif
    args.push_back(builder.getInt64(encode));
    args.push_back(obj.value());
    args.push_back(lock);
  }
  if (parse_context.is_root()) {
    llvm::Value* orig_pc_slot = JeandleCompilation::current()->compiled_code()->orig_pc_slot();
    assert(orig_pc_slot != nullptr, "sanity");
    uint64_t encode = DeoptValueEncoding(0, DeoptValueEncoding::OrigPcSlotType, llvm::jeandle::T_ADDRESS).encode();
#ifdef ASSERT
    if (log_is_enabled(Trace, jeandle)) {
      print_deopt_value(DeoptValueEncoding::decode(encode));
    }
#endif
    args.push_back(builder.getInt64(encode));
    args.push_back(orig_pc_slot);
  }
  // update interpreter frame size for deopt
  JeandleCompilation::current()->compiled_code()->update_interpreter_frame_size_in_bytes(interpreter_frame_size_in_bytes());
  return args;
}

int JeandleVMState::interpreter_frame_size_in_bytes() {
  // they will be used if we can inline methods
  int callee_locals = 0;
  int callee_parameters = 0;
  int frame_size = BytesPerWord * Interpreter::size_activation(max_stack(),
                                                               stack_size() + callee_parameters,
                                                               max_stack() - stack_size(),    // extra_size
                                                               locks_size(),
                                                               callee_parameters,
                                                               callee_locals,
                                                               true // is_top_frame
                                                              );
  callee_locals = (int)max_locals();
  return frame_size + Deoptimization::last_frame_adjust(0, callee_locals) * BytesPerWord;
}


JeandleBasicBlock::JeandleBasicBlock(int block_id,
                                     int start_bci,
                                     int limit_bci,
                                     llvm::BasicBlock* header_llvm_block,
                                     ciBlock* ci_block) :
                                     _block_id(block_id),
                                     _flags(no_flag),
                                     _start_bci(start_bci),
                                     _limit_bci(limit_bci),
                                     _reverse_post_order(-1),
                                     _jvm(nullptr),
                                     _merged_predecessor_count(0),
                                     _predecessors(),
                                     _successors(),
                                     _header_llvm_block(header_llvm_block),
                                     _tail_llvm_block(header_llvm_block),
                                     _ci_block(ci_block),
                                     _initial_jvm(nullptr),
                                     _jsr_scope(nullptr) {}

bool JeandleBasicBlock::ends_with_ret(ciMethod* method) const {
  assert(method != nullptr, "method must not be null");
  if (_ci_block == nullptr || _ci_block->control_bci() == ciBlock::fall_through_bci) {
    return false;
  }
  ciBytecodeStream codes(method);
  codes.reset_to_bci(_ci_block->control_bci());
  return codes.next() == Bytecodes::_ret;
}

void JeandleBasicBlock::clone_metadata_from(JeandleBasicBlock* block) {
  assert(block != nullptr, "block must not be null");
  if (block->is_set(is_loop_header)) {
    set(is_loop_header);
  }
  if (block->is_set(always_uncommon_trap)) {
    set(always_uncommon_trap);
  }
  if (block->is_set(is_jsr_continuation)) {
    set(is_jsr_continuation);
  }
  set_reverse_post_order(block->reverse_post_order());
}

bool JeandleBasicBlock::record_predecessor_merge(bool merged) {
  // Handler incoming states are generated per throwing bytecode rather than
  // per static CFG edge, and handler readiness is handled conservatively.
  if (merged && !is_exception_handler()) {
    assert(_merged_predecessor_count < _predecessors.size(),
           "more successful predecessor merges than CFG predecessor edges");
    ++_merged_predecessor_count;
  }
  return merged;
}

bool JeandleBasicBlock::merge_VM_state_from(JeandleVMState* vm_state, llvm::BasicBlock* incoming, ciMethod* method, bool is_osr) {
  if (_jvm == nullptr) {
    if (is_set(is_compiled)) {
      // A compiled block with null JeandleVMState.
      return false;
    }

    if (_predecessors.size() == 1 && !is_exception_handler() &&
        !is_set(is_loop_header) && !is_set(is_jsr_continuation)) {
      // Just one predecessor. Copy its JeandleVMState.
      _jvm = vm_state->copy();
    } else {
      // Handlers and jsr continuations can acquire incoming states during parsing.
      initialize_VM_state_from(vm_state, incoming, method->liveness_at_bci(_start_bci), is_osr);
    }

    return record_predecessor_merge(true);

  } else if (!is_set(is_compiled) && !is_set(is_loop_header)) {
    assert(_predecessors.size() > 1 || is_exception_handler(), "more than one predecessors are needed for phi nodes");
    return record_predecessor_merge(_jvm->update_phi_nodes(vm_state, incoming, is_osr));
  } else if (is_set(is_loop_header) || _initial_jvm != nullptr) {
    if (_initial_jvm == nullptr) {
      assert(is_set(is_loop_header), "only an uncompiled loop header can lack an initial VM state");
      return record_predecessor_merge(_jvm->update_phi_nodes(vm_state, incoming, is_osr));
    }
    // The block may already have been compiled before all of its predecessors
    // were visited. Update the PHIs in its saved entry state rather than the
    // VM state mutated while interpreting the block.
    return record_predecessor_merge(_initial_jvm->update_phi_nodes(vm_state, incoming, is_osr));
  }

  // Bad bytecodes.
  return false;
}

void JeandleBasicBlock::initialize_VM_state_from(JeandleVMState* incoming_state,
                                                 llvm::BasicBlock* incoming_block,
                                                 MethodLivenessResult liveness,
                                                 bool is_osr) {
  assert(_jvm == nullptr, "cannot initialize twice");

  llvm::IRBuilder<> ir_builder(_header_llvm_block);

  _jvm = new JeandleVMState(incoming_state->max_stack(), incoming_state->max_locals(), &ir_builder.getContext());

  for (size_t i = 0; i < incoming_state->locks_size(); i++) {
    LockValue lock = incoming_state->lock_at(i);
    assert(!lock.is_null(), "null lock");
    if (!is_osr) {
      _jvm->push_lock(lock);
    } else {
      llvm::PHINode* phi_node = ir_builder.CreatePHI(lock.object().value()->getType(), 2);
      phi_node->addIncoming(lock.object().value(), incoming_block);
      _jvm->push_lock(LockValue(T_OBJECT, phi_node, lock.lock()));
    }
  }

  for (size_t i = 0; i < incoming_state->locals_size(); i++) {
    if (incoming_state->locals_at(i) == nullptr) {
      continue;
    }

    // Use method liveness to invalidate dead locals.
    if (liveness.is_valid() && !liveness.at(i)) {
      continue;
    }

    llvm::PHINode* phi_node = ir_builder.CreatePHI(incoming_state->locals_at(i)->getType(), 2);
    phi_node->addIncoming(incoming_state->locals_at(i), incoming_block);
    _jvm->set_locals_at(i, TypedValue(incoming_state->locals_type_at(i), phi_node));
  }

  for (size_t i = 0; i < incoming_state->stack_size(); i++) {
    if (incoming_state->stack_at(i) == nullptr) {
      _jvm->raw_push(TypedValue::null_value());
      continue;
    }

    llvm::PHINode* phi_node = ir_builder.CreatePHI(incoming_state->stack_at(i)->getType(), 2);
    phi_node->addIncoming(incoming_state->stack_at(i), incoming_block);
    _jvm->raw_push(TypedValue(incoming_state->stack_type_at(i), phi_node));
  }
}

JsrScopeData::JsrScopeData(JsrScopeData* parent,
                           int jsr_entry_bci,
                           JeandleBasicBlock* jsr_continuation,
                           llvm::SmallVector<JeandleBasicBlock*>& bci2block,
                           ciMethod* method,
                           llvm::LLVMContext* context,
                           llvm::Function* llvm_func) :
                           _parent(parent),
                           _jsr_entry_bci(jsr_entry_bci),
                           _jsr_ret_addr_local(-1),
                           _jsr_continuation(jsr_continuation),
                           _bci2block(bci2block),
                           _original_to_clone(),
                           _created_blocks(),
                           _method(method),
                           _context(context),
                           _llvm_func(llvm_func) {}

JeandleBasicBlock* JsrScopeData::block_at(int bci) {
  assert(bci >= 0 && bci < (int)_bci2block.size(), "bci out of range");
  JeandleBasicBlock* block = _bci2block[bci];
  assert(block != nullptr, "missing block");

  if (block->jsr_scope() == this) {
    return block;
  }

  auto it = _original_to_clone.find(block);
  if (it != _original_to_clone.end()) {
    return it->second;
  }

  JeandleBasicBlock* clone = new JeandleBasicBlock(
      block->block_id(), block->start_bci(), block->limit_bci(),
      llvm::BasicBlock::Create(*_context,
                               "bci_" + std::to_string(block->start_bci()) +
                                   "_jsr_" + std::to_string(_jsr_entry_bci),
                               _llvm_func),
      block->ci_block());
  clone->set_jsr_scope(this);
  clone->clone_metadata_from(block);
  _original_to_clone[block] = clone;
  _created_blocks.push_back(clone);
  for (int cur_bci = clone->start_bci(); cur_bci < clone->limit_bci(); cur_bci++) {
    _bci2block[cur_bci] = clone;
  }

  if (!block->ends_with_ret(_method)) {
    for (JeandleBasicBlock* successor : block->successors()) {
      if (successor->is_exception_handler()) {
        continue;
      }
      JeandleBasicBlock* cloned_successor = block_at(successor->start_bci());
      BasicBlockBuilder::connect_block(cloned_successor, clone);
    }
  }
  return clone;
}

bool JsrScopeData::remove_dead_blocks() {
  for (JeandleBasicBlock* block : _created_blocks) {
    if (!block->is_set(JeandleBasicBlock::is_compiled)) {
      llvm::BasicBlock* llvm_block = block->header_llvm_block();
      if (llvm_block != nullptr && llvm_block->getParent() != nullptr) {
        JEANDLE_ERROR_ASSERT_AND_RET_ON_FAIL(llvm_block->use_empty(), "uncompiled jsr block still has LLVM uses", false);
        llvm_block->eraseFromParent();
      }
    }
  }
  return true;
}

BasicBlockBuilder::BasicBlockBuilder(ciMethod* method,
                                     int entry_bci,
                                     llvm::LLVMContext* context,
                                     llvm::Function* llvm_func) :
                                     _bci2block(method->code_size()),
                                     _method(method),
                                     _ci_blocks(_method->get_method_blocks()),
                                     _context(context),
                                     _llvm_func(llvm_func),
                                     _entry_block(new JeandleBasicBlock(-1, -1, -1, llvm::BasicBlock::Create(*_context, "entry", _llvm_func), nullptr)),
                                     _active(),
                                     _visited(),
                                     _next_block_order(-1),
                                     _entry_bci(entry_bci) {
  generate_blocks();
  setup_exception_handlers();
  _jsr_edges.emplace();
  setup_control_flow();
  mark_loops();
  _jsr_edges.reset(); // The compilation arena does not run the builder's destructor.
  mark_unloaded_catch_klass();
}

void BasicBlockBuilder::generate_blocks() {
  // Create all basic blocks according to ciMethodBlocks.
  ciBytecodeStream codes(_method);
  JeandleBasicBlock* current = nullptr;
  while (codes.next() != ciBytecodeStream::EOBC()) {
    int bci = codes.cur_bci();
    if (_ci_blocks->is_block_start(bci)) {
      // Current position starts a new basic block.
      ciBlock* block = _ci_blocks->block_containing(bci);
      assert(block != nullptr, "must be valid basic block");
      current = new JeandleBasicBlock(block->index(),
                                      bci,
                                      block->limit_bci(),
                                      llvm::BasicBlock::Create(*_context, "bci_" + std::to_string(bci), _llvm_func),
                                      block);
      _bci2block[bci] = current;
    } else {
      // Current position is a part of the previous basic block.
      assert(bci > 0, "bci 0 must be the start of a basic block");
      _bci2block[bci] = current;
    }
  }
#ifdef ASSERT
  // Do we have a basic block for each bci now?
  codes.reset_to_bci(0);
  while (codes.next() != ciBytecodeStream::EOBC()) {
    int bci = codes.cur_bci();
    assert(_bci2block[bci] != nullptr, "invalid basic block");
  }
#endif // ASSERT
}

void BasicBlockBuilder::setup_exception_handlers() {
  // Connect all basic blocks according to exception handling information.
  ciBytecodeStream codes(_method);
  while (codes.next() != ciBytecodeStream::EOBC()) {
    int bci = codes.cur_bci();
    JeandleBasicBlock* block = _bci2block[bci];
    if (block->is_exception_handler()) {
      int covered_bci = block->exception_range_start_bci();
      while (covered_bci < block->exception_range_limit_bci()) {
        JeandleBasicBlock* covered_block = _bci2block[covered_bci];

        // Connect each exception handler block only once.
        if (!llvm::is_contained(block->predecessors(), covered_block)) {
          assert(!llvm::is_contained(covered_block->successors(), block), "sanity");
          connect_block(block, covered_block);
        }

        covered_bci = _bci2block[covered_bci]->limit_bci(); // Jump to the next block.
      }
    }
  }
}

void BasicBlockBuilder::setup_control_flow() {
  // Connect all basic blocks according to control flow transfer instructions.
  ciBytecodeStream codes(_method);

  if (!is_osr()) {
    connect_block(_bci2block[0], entry_block());
  } else {
    connect_block(_bci2block[_entry_bci], entry_block());
  }

  JeandleBasicBlock* current = nullptr;
  int limit_bci = _method->code_size();

  while (codes.next() != ciBytecodeStream::EOBC()) {
    int cur_bci = codes.cur_bci();

    if (_ci_blocks->is_block_start(cur_bci)) {
      if (current != nullptr) {
        connect_block(_bci2block[cur_bci], current);
      }
      current = _bci2block[cur_bci];
    }

    assert(current != nullptr, "basic block can not be null");

    switch (codes.cur_bc()) {
      // Track bytecodes that affect the control flow.
      case Bytecodes::_athrow:  // fall through
      case Bytecodes::_ireturn: // fall through
      case Bytecodes::_lreturn: // fall through
      case Bytecodes::_freturn: // fall through
      case Bytecodes::_dreturn: // fall through
      case Bytecodes::_areturn: // fall through
      case Bytecodes::_return:
        current = nullptr;
        break;

      case Bytecodes::_ret:
        _jsr_edges->rets.insert(current);
        current = nullptr;
        break;

      case Bytecodes::_ifeq:      // fall through
      case Bytecodes::_ifne:      // fall through
      case Bytecodes::_iflt:      // fall through
      case Bytecodes::_ifge:      // fall through
      case Bytecodes::_ifgt:      // fall through
      case Bytecodes::_ifle:      // fall through
      case Bytecodes::_if_icmpeq: // fall through
      case Bytecodes::_if_icmpne: // fall through
      case Bytecodes::_if_icmplt: // fall through
      case Bytecodes::_if_icmpge: // fall through
      case Bytecodes::_if_icmpgt: // fall through
      case Bytecodes::_if_icmple: // fall through
      case Bytecodes::_if_acmpeq: // fall through
      case Bytecodes::_if_acmpne: // fall through
      case Bytecodes::_ifnull:    // fall through
      case Bytecodes::_ifnonnull:
        if (codes.next_bci() < limit_bci) {
          connect_block(_bci2block[codes.next_bci()], current);
        }
        connect_block(_bci2block[codes.get_dest()], current);
        current = nullptr;
        break;

      case Bytecodes::_goto:
        connect_block(_bci2block[codes.get_dest()], current);
        current = nullptr;
        break;

      case Bytecodes::_goto_w:
        connect_block(_bci2block[codes.get_far_dest()], current);
        current = nullptr;
        break;

      case Bytecodes::_jsr:
      case Bytecodes::_jsr_w: {
        if (codes.next_bci() < limit_bci) {
          JeandleBasicBlock* continuation = _bci2block[codes.next_bci()];
          continuation->set(JeandleBasicBlock::is_jsr_continuation);
          _jsr_edges->continuations.push_back(continuation);
        }
        int dest = codes.cur_bc() == Bytecodes::_jsr ? codes.get_dest() : codes.get_far_dest();
        connect_block(_bci2block[dest], current);
        current = nullptr;
        break;
      }

      case Bytecodes::_lookupswitch: {
        // Set block for each case.
        Bytecode_lookupswitch sw(&codes);
        int length = sw.number_of_pairs();
        for (int i = 0; i < length; i++) {
          connect_block(_bci2block[cur_bci + sw.pair_at(i).offset()], current);
        }
        connect_block(_bci2block[cur_bci + sw.default_offset()], current);
        current = nullptr;
        break;
      }

      case Bytecodes::_tableswitch: {
        // Set block for each case.
        Bytecode_tableswitch sw(&codes);
        int length = sw.length();
        for (int i = 0; i < length; i++) {
          connect_block(_bci2block[cur_bci + sw.dest_offset_at(i)], current);
        }
        connect_block(_bci2block[cur_bci + sw.default_offset()], current);
        current = nullptr;
        break;
      }

      default:
        break;
    }
  }
}

bool BasicBlockBuilder::remove_dead_blocks() {
  llvm::SmallPtrSet<JeandleBasicBlock*, 32> seen;
  for (size_t i = 0; i < _bci2block.size(); i++) {
    JeandleBasicBlock* block = _bci2block[i];
    if (block == nullptr) {
      continue;
    }
    if (!seen.insert(block).second) {
      continue;
    }

    // Remove blocks that are not compiled only after all LLVM users have been
    // removed. A live user means that scope routing or state construction
    // failed; turning that block into unreachable would change Java
    // semantics instead of declining the compilation.
    if (!block->is_set(JeandleBasicBlock::is_compiled)) {
      assert(block->VM_state() == nullptr, "VM state should be null");
      llvm::BasicBlock* llvm_block = block->header_llvm_block();
      if (llvm_block != nullptr && llvm_block->getParent() != nullptr) {
        JEANDLE_ERROR_ASSERT_AND_RET_ON_FAIL(llvm_block->use_empty(), "uncompiled bytecode block still has LLVM uses", false);
        for (int cur_bci = block->start_bci(); cur_bci < block->limit_bci(); cur_bci++) {
          if (_bci2block[cur_bci] == block) {
            _bci2block[cur_bci] = nullptr;
          }
        }
        llvm_block->eraseFromParent();
      }
    }
  }
  return true;
}

void BasicBlockBuilder::mark_loops() {
  ResourceMark rm;

  int num_blocks = _ci_blocks->num_blocks();

  _active.initialize(num_blocks);
  _visited.initialize(num_blocks);
  _next_block_order = num_blocks - 1;

  if(!is_osr()) {
    mark_loops(_bci2block[0]);
  } else {
    mark_loops(_bci2block[_entry_bci]);
  }

  // Remove dangling Resource pointers before the ResourceMark goes out-of-scope.
  _active.resize(0);
  _visited.resize(0);
}

void BasicBlockBuilder::mark_loops(JeandleBasicBlock* block) {
  int block_id = block->block_id();

  if (_visited.at(block_id)) {
    if (_active.at(block_id)) {
      // Reached block via backward branch.
      _has_loops = true;
      block->set(JeandleBasicBlock::is_loop_header);
    }
    return;
  }

  // Set active and visited bits before successors are processed.
  _visited.set_bit(block_id);
  _active.set_bit(block_id);

  for (JeandleBasicBlock* suc : block->successors()) {
    mark_loops(suc);
  }
  if (!_jsr_edges->continuations.empty() && _jsr_edges->rets.contains(block)) {
    for (JeandleBasicBlock* continuation : _jsr_edges->continuations) {
      if (continuation != block) {
        mark_loops(continuation);
      }
    }
  }

  // Clear active-bit after all successors are processed.
  _active.clear_bit(block_id);

  // Reverse-post-order numbering of all blocks.
  block->set_reverse_post_order(_next_block_order--);
}

void BasicBlockBuilder::mark_unloaded_catch_klass() {
  for (ciExceptionHandlerStream handlers(_method); !handlers.is_done(); handlers.next()) {
    ciExceptionHandler* handler = handlers.handler();
    if (handler->is_catch_all() || handler->is_rethrow()) {
      continue;
    }
    ciKlass* klass = handler->catch_klass();
    if (klass == nullptr || !klass->is_loaded()) {
      JeandleBasicBlock* handler_block = _bci2block[handler->handler_bci()];
      handler_block->set(JeandleBasicBlock::always_uncommon_trap);
    }
  }
}

JeandleAbstractInterpreter::JeandleAbstractInterpreter(const JeandleParseContext& parse_context,
                                                       int entry_bci,
                                                       llvm::Module& target_module,
                                                       JeandleCompiledCode& code,
                                                       uint* trap_hist) :
                                                       _parse_context(parse_context),
                                                       _method(parse_context.method()),
                                                       _profile(_method),
                                                       _llvm_func(JeandleFuncSig::create_llvm_func(_method, target_module, _parse_context.is_root(), entry_bci != InvocationEntryBci)),
                                                       _entry_bci(entry_bci),
                                                       _context(&target_module.getContext()),
                                                       _bytecodes(_method),
                                                       _module(target_module),
                                                       _compiled_code(code),
                                                       _block_builder(new BasicBlockBuilder(_method, entry_bci, _context, _llvm_func)),
                                                       _ir_builder(_block_builder->entry_block()->header_llvm_block()),
                                                       _block(nullptr),
                                                       _jvm(nullptr),
                                                       _jsr_scope_data(nullptr),
                                                       _pruned_successor(nullptr),
                                                       _work_list(),
                                                       _jsr_scopes(),
                                                       _skip_block_successors(false),
                                                       _sync_lock(LockValue()),
                                                       _trap_hist(trap_hist) {
  // Interpreter invocations count ordinary method entries, not OSR or inline
  // entries. LLVM uses the observation only for optimization profitability.
  if (_parse_context.is_root() && !is_osr()) {
    uint64_t count = _profile.entry_count();
    if (count != 0) {
      _llvm_func->setEntryCount(count);
    }
  }
  // Fill basic blocks with LLVM IR.
  interpret();
}

void JeandleAbstractInterpreter::initialize_VM_state() {
  JeandleVMState* initial_jvm = new JeandleVMState(_method->max_stack(), _method->max_locals(), _context);
  int locals_idx = 0; // next index in locals
  int arg_idx = 0;  // next index in arguments

  if (!is_osr()) {
    // Store the receiver into locals.
    if (!_method->is_static()) {
      initial_jvm->store(BasicType::T_OBJECT, 0, _llvm_func->getArg(0));
      if (_method->is_object_initializer()) {
        _constructor_receiver = _llvm_func->getArg(0);
      }
      locals_idx = 1;
      arg_idx = 1;
    }

    // Set up locals for incoming arguments.
    ciSignature* sig = _method->signature();
    for (int i = 0; i < sig->count(); ++i, ++arg_idx) {
      ciType* type = sig->type_at(i);
      initial_jvm->store(type->basic_type(), locals_idx, _llvm_func->getArg(arg_idx));
      locals_idx += type->size();
    }
  } else {
    llvm::BasicBlock* osr_migration = llvm::BasicBlock::Create(*_context, "osr_migration", _llvm_func);
    _ir_builder.CreateBr(osr_migration);
    _ir_builder.SetInsertPoint(osr_migration);
    _block_builder->entry_block()->set_tail_llvm_block(osr_migration);

    initialize_VM_state_from_osr_buffer(initial_jvm, _llvm_func->getArg(0));
  }

  _block_builder->entry_block()->set_VM_state(initial_jvm);
}

void JeandleAbstractInterpreter::initialize_VM_state_from_osr_buffer(JeandleVMState* initial_jvm, llvm::Value* osr_buffer) {
  assert(is_osr(), "sanity");

  // Do type flow analysis.
  assert(_method != nullptr, "only for Java method compilations");
  ciTypeFlow* flow = _method->get_osr_flow_analysis(_entry_bci);
  assert(!flow->failing() || _method->has_jsrs(), "type flow analysis failed for OSR compilation");
  if (flow->failing()) {
    JEANDLE_REPORT_ERROR_AND_RET_VOID("type flow analysis failed for OSR compilation");
  }

  int max_locals = initial_jvm->max_locals();
  ciTypeFlow::Block* osr_entry_block = flow->rpo_at(0);
  assert(osr_entry_block->start() == _entry_bci, "the first rpo block must be osr entry block");

  // OSR Compilation Bailouts:
  // In HotSpot, OSR is restricted to loop headers where the operand stack is empty.
  // This is because SharedRuntime::OSR_migration_begin is designed to migrate
  // only locals and monitors from the interpreter frame; it does not currently account for
  // copying operand stack slots into the OSR buffer.
  if (osr_entry_block->stack_size() != 0) {
    JEANDLE_REPORT_ERROR_AND_RET_VOID("OSR starts with non-empty stack");
  }

  // Commute monitors from interpreter frame to compiler frame.
  int monitor_count = osr_entry_block->monitor_count();
  if (monitor_count != 0) {
    JeandleCompilation::current()->set_has_monitors(true);

    int monitors_addr_offset = (max_locals + monitor_count * 2 - 1) * wordSize;
    llvm::IRBuilder entry_block_ir_builder(_block_builder->entry_block()->header_llvm_block()->getTerminator());
    llvm::SmallVector<llvm::Value*> locks(monitor_count);
    for (int index = 0; index < monitor_count; index++) {
      llvm::Value* lock_object_addr = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context),
                                                                    osr_buffer,
                                                                    _ir_builder.getInt64(monitors_addr_offset - (index * 2) * wordSize));
      llvm::Value* lock_object = load_from_address(
          lock_object_addr, T_OBJECT, llvm::AtomicOrdering::Unordered);
      llvm::Value* displaced_hdr_addr = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context),
                                                                      osr_buffer,
                                                                      _ir_builder.getInt64(monitors_addr_offset - (index * 2 + 1) * wordSize));
      llvm::Value* displaced_hdr = load_from_address(
          displaced_hdr_addr, T_ADDRESS, llvm::AtomicOrdering::Unordered);

      llvm::Value* lock = entry_block_ir_builder.CreateAlloca(_ir_builder.getIntPtrTy(_module.getDataLayout()),
                                                              llvm::jeandle::AddrSpace::CHeapAddrSpace,
                                                              nullptr,
                                                              "BasicLock");
      add_basic_lock_slot(lock);
      assert(basic_lock_slot_at(initial_jvm->locks_size()) == lock, "unbalanced monitors");
      store_to_address(lock, displaced_hdr, T_ADDRESS,
                       llvm::AtomicOrdering::Unordered);

      if (index == 0 && _method->is_synchronized()) {
        _sync_lock.set_object(TypedValue(BasicType::T_OBJECT, lock_object));
        _sync_lock.set_lock(lock);
      }
      initial_jvm->push_lock(LockValue(T_OBJECT, lock_object, lock));
    }
  }

  // Use the raw liveness computation to make sure that unexpected
  // values don't propagate into the OSR frame.
  MethodLivenessResult live_locals = _method->liveness_at_bci(_entry_bci);
  if (!live_locals.is_valid()) {
    // Degenerate or breakpointed method.
    assert(false, "OSR in empty or breakpointed method");
    JEANDLE_REPORT_ERROR_AND_RET_VOID("OSR in empty or breakpointed method");
  }

  // find all the locals that the interpreter thinks contain live oops
  const ResourceBitMap live_oops = _method->live_local_oops_at_bci(_entry_bci);

  // Extract the needed locals from the interpreter frame.
  int locals_addr_offset = (max_locals - 1) * wordSize;
  bool skip_next_slot = false; // skip next slot for double word type.
  for (int index = 0; index < max_locals; index++) {
    BasicType local_type = osr_entry_block->local_type_at(index)->basic_type();

    if (skip_next_slot) {
      assert(local_type == (BasicType)ciTypeFlow::StateVector::T_LONG2 || local_type == (BasicType)ciTypeFlow::StateVector::T_DOUBLE2, "sanity");
      skip_next_slot = false; // reset to false
      continue;
    }

    if (!live_locals.at(index)) {
      continue;
    }

    // Special handling for non-alive oops.
    if (is_reference_type(local_type) && !live_oops.at(index)) {
      llvm::Value* null_oop = llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(JeandleType::java2llvm(BasicType::T_OBJECT, *_context)));
      initial_jvm->set_locals_at(index, TypedValue(BasicType::T_OBJECT, null_oop));
      continue;
    }

    if (local_type == (BasicType)ciTypeFlow::StateVector::T_TOP ||
        local_type == (BasicType)ciTypeFlow::StateVector::T_BOTTOM) {
      continue;
    }

    assert(local_type != T_NARROWOOP, "sanity");

    if (local_type == (BasicType)ciTypeFlow::StateVector::T_NULL) {
      local_type = T_OBJECT;
    }

    assert(!is_subword_type(local_type), "subword types are treated as T_INT in calling sequences");

    int index_offset = 0;
    if (is_double_word_type(local_type)) {
      index_offset = 1;
      skip_next_slot = true;
    }

    llvm::Value* local_addr = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context),
                                                            osr_buffer,
                                                            _ir_builder.getInt64(locals_addr_offset - (index + index_offset) * wordSize));
    // Only live, typed interpreter slots contain initialized Java values.
    llvm::Value* local = load_from_address(
        local_addr, local_type, llvm::AtomicOrdering::Unordered, true /* is_java_value */);
    initial_jvm->set_locals_at(index, TypedValue(local_type, local));
  }

  assert(!skip_next_slot, "broken double word");

  // Release osr buffer
  llvm::FunctionCallee OSR_migration_end_callee = JeandleRuntimeRoutine::SharedRuntime_OSR_migration_end_callee(_module);
  llvm::CallInst* call_OSR_migration_end = _ir_builder.CreateCall(OSR_migration_end_callee, {osr_buffer});
  call_OSR_migration_end->setCallingConv(llvm::CallingConv::C);

  // Initialize vm_state for incoming uncommon_trap.
  _jvm = initial_jvm;

  // Now that the interpreter state is loaded, make sure it will match
  // at execution time what the compiler is expecting now:
  check_interpreter_type(osr_entry_block, &live_locals, &live_oops);
}

void JeandleAbstractInterpreter::check_interpreter_type(ciTypeFlow::Block* osr_entry_block,
                                                        MethodLivenessResult* live_locals,
                                                        const ResourceBitMap* live_oops) {
  // Initialize the active block pointer.
  // Create an anonymous block as the starting point for OSR type checks.
  llvm::BasicBlock* current_block = llvm::BasicBlock::Create(*_context, "", _llvm_func);
  _ir_builder.CreateBr(current_block);
  _ir_builder.SetInsertPoint(current_block);
  _block_builder->entry_block()->set_tail_llvm_block(current_block);

  llvm::BasicBlock* osr_entry_trap_block = nullptr;

  for (int index = 0; index < (int)(_jvm->max_locals()); index++) {
    BasicType local_type = osr_entry_block->local_type_at(index)->basic_type();

    bool is_null_oop = false;
    if (local_type == (BasicType)ciTypeFlow::StateVector::T_NULL) {
      local_type = T_OBJECT;
      is_null_oop = true;
    }

    if (!live_locals->at(index) || !is_reference_type(local_type)) {
      continue;
    }

    if (!live_oops->at(index)) {
      continue;
    }

    if (osr_entry_trap_block == nullptr) {
      osr_entry_trap_block = llvm::BasicBlock::Create(*_context, "osr_entry_trap_block", _llvm_func);
      _bytecodes.force_bci(_entry_bci);
      uncommon_trap(Deoptimization::Reason_constraint, Deoptimization::Action_reinterpret, osr_entry_trap_block);
    }

    // Set the name of current_block.
    current_block->setName("osr_entry_check_local_" + std::to_string(index));

    // Create a block for the success path.
    llvm::BasicBlock* next_block = llvm::BasicBlock::Create(*_context, "", _llvm_func);

    llvm::Value* cond = nullptr;
    if (is_null_oop || !osr_entry_block->local_type_at(index)->is_loaded()) {
      llvm::Value* null_oop = llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(JeandleType::java2llvm(BasicType::T_OBJECT, *_context)));
      cond = _ir_builder.CreateICmpEQ(_jvm->locals_at(index), null_oop);
    } else {
      Klass* klass = (Klass*)(osr_entry_block->local_type_at(index)->constant_encoding());
      assert(klass != nullptr, "klass not loaded");
      llvm::Value* klass_value = _ir_builder.CreateIntToPtr(_ir_builder.getInt64((intptr_t)klass),
                                                            llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace));
      cond = call_java_op("jeandle.checkcast", {klass_value, _jvm->locals_at(index)});
    }

    // The unexpected type happens because a new edge is active
    // in the CFG, which typeflow had previously ignored.
    // E.g., Object x = cond ? new CustomClass() : new String().
    // This x will be typed as String if CustomClass not loaded yet.
    // It could also happen due to a problem in ciTypeFlow analysis.
    _ir_builder.CreateCondBr(cond, next_block, osr_entry_trap_block);
    _ir_builder.SetInsertPoint(next_block);
    _block_builder->entry_block()->set_tail_llvm_block(next_block);

    current_block = next_block;
  }

  current_block->setName("osr_entry_check_locals_done");
}

void JeandleAbstractInterpreter::interpret() {
  assert(_method != nullptr, "only for Java method compilations");
  JeandleBasicBlock* current;
  if (!is_osr()) {
    current = bci2block()[0];
  } else {
    current = bci2block()[_entry_bci];
    assert(current->is_set(JeandleBasicBlock::is_loop_header), "sanity");
  }

  // Prepare work list. Push the first block.
  add_to_work_list(current);

  initialize_VM_state();
  RETURN_VOID_ON_JEANDLE_ERROR();

  accumulate_trap_counts_from_mdo(_method);
  prepare_loop_check_entries();

  if (!is_osr()) {
    if (_method->is_synchronized()) {
      JeandleCompilation::current()->set_has_monitors(true);
      _jvm = _block_builder->entry_block()->VM_state();
      _block = _block_builder->entry_block();

      // Strictly reserve 'entry' for allocas to ensure static stack allocation.
      // This prevents dynamic RSP adjustments and ensures valid StackMap generation for GC.
      llvm::BasicBlock* sync_method_lock = llvm::BasicBlock::Create(*_context, "sync_method_lock", _llvm_func);
      _ir_builder.CreateBr(sync_method_lock);
      _ir_builder.SetInsertPoint(sync_method_lock);
      _block->set_tail_llvm_block(sync_method_lock);

      // Setup Object Pointer
      llvm::Value* lock_obj = nullptr;
      if (_method->is_static()) {
        lock_obj = load_oop_constant(_method->holder()->java_mirror());
      } else {
        // Lock the "this" pointer, which is the first parameter
        lock_obj = _jvm->locals_at(0);
      }

      // Allocate a BasicLock on stack.
      // Alloca insts should be in the entry block to be 'StaticAlloca'. Then they could be folded into prologue code.
      llvm::IRBuilder entry_block_ir_builder(_block_builder->entry_block()->header_llvm_block()->getTerminator());
      llvm::Value* lock = entry_block_ir_builder.CreateAlloca(_ir_builder.getIntPtrTy(_module.getDataLayout()),
                                                              llvm::jeandle::AddrSpace::CHeapAddrSpace, nullptr, "BasicLock");
      add_basic_lock_slot(lock);
      assert(basic_lock_slot_at(_jvm->locks_size()) == lock, "unbalanced monitors");
      // record object and lock for synchronized method
      TypedValue obj(BasicType::T_OBJECT, lock_obj);
      _sync_lock.set_object(obj);
      _sync_lock.set_lock(lock);

      shared_lock(LockValue(obj, lock));
    }

    if (_compiled_code.needs_clinit_barrier_on_entry()) {
      assert(_method != nullptr, "only for Java method compilations");
      assert(!_method->holder()->is_not_initialized(), "initialization should have been started");

      _jvm = _block_builder->entry_block()->VM_state();
      _block = _block_builder->entry_block();
      _bytecodes.force_bci(0); // to get cur_bci for uncommon trap

      Klass* klass = (Klass*)_method->holder()->constant_encoding();
      llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
      llvm::Value* klass_addr = _ir_builder.getInt64((intptr_t)klass);
      llvm::Value* klass_ptr = _ir_builder.CreateIntToPtr(klass_addr, klass_type);
      guard_klass_being_initialized(klass_ptr);
    }
  }

  // Create branch from the entry block.
  _ir_builder.SetInsertPoint(_block_builder->entry_block()->tail_llvm_block());
  if (_parse_context.is_inlinee()) {
    // LLVM may resolve a virtual target only after parsing its caller. At
    // this boundary the concrete method and its entry locals are available.
    JeandleIntrinsicLowering lowering(this);
    if (lowering.lower_inlinee() && log_is_enabled(Debug, jeandle)) {
      ResourceMark rm;
      stringStream ss;
      _method->print_name(&ss);
      log_debug(jeandle)("Method `%s` is parsed as intrinsic inlinee", ss.as_string());
    }
  }
  _ir_builder.CreateBr(current->header_llvm_block());

  llvm::BasicBlock* incoming = create_loop_check_entry(current, _block_builder->entry_block(),
      _block_builder->entry_block()->tail_llvm_block(), _block_builder->entry_block()->VM_state());
  bool merged = current->merge_VM_state_from(_block_builder->entry_block()->VM_state(),
                                             incoming,
                                             _method, is_osr());
  JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to create initial VM state");

  // Iterate all blocks
  while (_work_list.size() > 0) {
    current = _work_list.back();
    _work_list.pop_back();

    // Keep the block marked while parsing: exception dispatch can try to enqueue
    // the current handler before it is marked compiled.
    _jsr_scope_data = current->jsr_scope();
    interpret_block(current);
    current->clear(JeandleBasicBlock::is_on_work_list);
    RETURN_VOID_ON_JEANDLE_ERROR();
  }

  // Defer insertion so a return parsed before a writing block still freezes.
  // Mirrors C2 Parse::do_exits (parse1.cpp): an instance constructor that
  // wrote final fields, any field under AlwaysSafeConstructors, or a
  // volatile field on a non-multi-copy-atomic CPU freezes before returning.
  // The volatile leg is constant-false on every multi-copy-atomic target
  // (x86, aarch64, riscv) and only PPC64 can enable it, as in C2.
  // Two deliberate divergences from C2's is_initializer() gate: an OSR parse
  // starts mid-body so the wrote-flags under-approximate earlier writes —
  // freeze unconditionally there; and <clinit> is excluded because the class
  // initialization protocol (JLS 12.4.2) already orders its writes against
  // any later use of the class.
  bool freeze = _method->is_object_initializer() &&
      (is_osr() || _wrote_final || (AlwaysSafeConstructors && _wrote_fields) ||
       (support_IRIW_for_not_multiple_copy_atomic_cpu && _wrote_volatile));
  for (llvm::Instruction* anchor : _normal_return_anchors) {
    llvm::IRBuilder<> builder(anchor);
    if (freeze) {
      llvm::Value* receiver = _constructor_receiver;
      if (receiver == nullptr) {
        receiver = llvm::ConstantPointerNull::get(llvm::PointerType::get(
            *_context, llvm::jeandle::AddrSpace::JavaHeapAddrSpace));
      }
      llvm::jeandle::createMemoryBarrier(
          builder, llvm::jeandle::MemoryBarrierKind::ConstructorFreeze, receiver);
    }
    if (_wrote_stable) {
      llvm::jeandle::createMemoryBarrier(
          builder, llvm::jeandle::MemoryBarrierKind::Release);
    }
  }
  if (!_block_builder->remove_dead_blocks()) {
    return;
  }
  if (!remove_dead_jsr_blocks()) {
    return;
  }
}

llvm::Value* JeandleAbstractInterpreter::ensure_orig_pc_slot() {
  if (llvm::Value* slot = _compiled_code.orig_pc_slot()) {
    return slot;
  }

  llvm::BasicBlock* entry_header = _block_builder->entry_block()->header_llvm_block();
  llvm::Instruction* term = entry_header->getTerminator();
  assert(term != nullptr, "OrigPcSlot should be allocated after the entry terminator exists");

  llvm::IRBuilder<> entry_block_ir_builder(term);
  llvm::Value* slot = entry_block_ir_builder.CreateAlloca(_ir_builder.getIntPtrTy(_module.getDataLayout()),
                                                          llvm::jeandle::AddrSpace::CHeapAddrSpace, nullptr, "OrigPcSlot");
  _compiled_code.set_orig_pc_slot(slot);
  return slot;
}

bool JeandleAbstractInterpreter::interpret_pure_bytecode(Bytecodes::Code code) {
  switch (code) {
      case Bytecodes::_nop: break;

      // Constants:

      case Bytecodes::_iconst_m1: _jvm->ipush(JeandleType::int_const(_ir_builder, -1)); break;
      case Bytecodes::_iconst_0: _jvm->ipush(JeandleType::int_const(_ir_builder, 0)); break;
      case Bytecodes::_iconst_1: _jvm->ipush(JeandleType::int_const(_ir_builder, 1)); break;
      case Bytecodes::_iconst_2: _jvm->ipush(JeandleType::int_const(_ir_builder, 2)); break;
      case Bytecodes::_iconst_3: _jvm->ipush(JeandleType::int_const(_ir_builder, 3)); break;
      case Bytecodes::_iconst_4: _jvm->ipush(JeandleType::int_const(_ir_builder, 4)); break;
      case Bytecodes::_iconst_5: _jvm->ipush(JeandleType::int_const(_ir_builder, 5)); break;

      case Bytecodes::_lconst_0: _jvm->lpush(JeandleType::long_const(_ir_builder, 0)); break;
      case Bytecodes::_lconst_1: _jvm->lpush(JeandleType::long_const(_ir_builder, 1)); break;

      case Bytecodes::_fconst_0: _jvm->fpush(JeandleType::float_const(_ir_builder, 0)); break;
      case Bytecodes::_fconst_1: _jvm->fpush(JeandleType::float_const(_ir_builder, 1)); break;
      case Bytecodes::_fconst_2: _jvm->fpush(JeandleType::float_const(_ir_builder, 2)); break;

      case Bytecodes::_dconst_0: _jvm->dpush(JeandleType::double_const(_ir_builder, 0)); break;
      case Bytecodes::_dconst_1: _jvm->dpush(JeandleType::double_const(_ir_builder, 1)); break;

      case Bytecodes::_aconst_null:
        _jvm->apush(llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(JeandleType::java2llvm(BasicType::T_OBJECT, *_context))));
        break;

      case Bytecodes::_bipush: _jvm->ipush(JeandleType::int_const(_ir_builder, (((signed char*)_bytecodes.cur_bcp())[1]))); break;
      case Bytecodes::_sipush: _jvm->ipush(JeandleType::int_const(_ir_builder, (short)Bytes::get_Java_u2(_bytecodes.cur_bcp()+1))); break;

      case Bytecodes::_iload_0: _jvm->ipush(_jvm->iload(0)); break;
      case Bytecodes::_iload_1: _jvm->ipush(_jvm->iload(1)); break;
      case Bytecodes::_iload_2: _jvm->ipush(_jvm->iload(2)); break;
      case Bytecodes::_iload_3: _jvm->ipush(_jvm->iload(3)); break;
      case Bytecodes::_iload: _jvm->ipush(_jvm->iload(_bytecodes.get_index())); break;

      case Bytecodes::_lload_0: _jvm->lpush(_jvm->lload(0)); break;
      case Bytecodes::_lload_1: _jvm->lpush(_jvm->lload(1)); break;
      case Bytecodes::_lload_2: _jvm->lpush(_jvm->lload(2)); break;
      case Bytecodes::_lload_3: _jvm->lpush(_jvm->lload(3)); break;
      case Bytecodes::_lload: _jvm->lpush(_jvm->lload(_bytecodes.get_index())); break;

      case Bytecodes::_fload_0: _jvm->fpush(_jvm->fload(0)); break;
      case Bytecodes::_fload_1: _jvm->fpush(_jvm->fload(1)); break;
      case Bytecodes::_fload_2: _jvm->fpush(_jvm->fload(2)); break;
      case Bytecodes::_fload_3: _jvm->fpush(_jvm->fload(3)); break;
      case Bytecodes::_fload: _jvm->fpush(_jvm->fload(_bytecodes.get_index())); break;

      case Bytecodes::_dload_0: _jvm->dpush(_jvm->dload(0)); break;
      case Bytecodes::_dload_1: _jvm->dpush(_jvm->dload(1)); break;
      case Bytecodes::_dload_2: _jvm->dpush(_jvm->dload(2)); break;
      case Bytecodes::_dload_3: _jvm->dpush(_jvm->dload(3)); break;
      case Bytecodes::_dload: _jvm->dpush(_jvm->dload(_bytecodes.get_index())); break;

      case Bytecodes::_aload_0: do_aload(0); break;
      case Bytecodes::_aload_1: do_aload(1); break;
      case Bytecodes::_aload_2: do_aload(2); break;
      case Bytecodes::_aload_3: do_aload(3); break;
      case Bytecodes::_aload: do_aload(_bytecodes.get_index()); break;

      case Bytecodes::_istore_0: _jvm->istore(0, _jvm->ipop()); break;
      case Bytecodes::_istore_1: _jvm->istore(1, _jvm->ipop()); break;
      case Bytecodes::_istore_2: _jvm->istore(2, _jvm->ipop()); break;
      case Bytecodes::_istore_3: _jvm->istore(3, _jvm->ipop()); break;
      case Bytecodes::_istore: _jvm->istore(_bytecodes.get_index(), _jvm->ipop()); break;

      case Bytecodes::_lstore_0: _jvm->lstore(0, _jvm->lpop()); break;
      case Bytecodes::_lstore_1: _jvm->lstore(1, _jvm->lpop()); break;
      case Bytecodes::_lstore_2: _jvm->lstore(2, _jvm->lpop()); break;
      case Bytecodes::_lstore_3: _jvm->lstore(3, _jvm->lpop()); break;
      case Bytecodes::_lstore: _jvm->lstore(_bytecodes.get_index(), _jvm->lpop()); break;

      case Bytecodes::_fstore_0: _jvm->fstore(0, _jvm->fpop()); break;
      case Bytecodes::_fstore_1: _jvm->fstore(1, _jvm->fpop()); break;
      case Bytecodes::_fstore_2: _jvm->fstore(2, _jvm->fpop()); break;
      case Bytecodes::_fstore_3: _jvm->fstore(3, _jvm->fpop()); break;
      case Bytecodes::_fstore: _jvm->fstore(_bytecodes.get_index(), _jvm->fpop()); break;

      case Bytecodes::_dstore_0: _jvm->dstore(0, _jvm->dpop()); break;
      case Bytecodes::_dstore_1: _jvm->dstore(1, _jvm->dpop()); break;
      case Bytecodes::_dstore_2: _jvm->dstore(2, _jvm->dpop()); break;
      case Bytecodes::_dstore_3: _jvm->dstore(3, _jvm->dpop()); break;
      case Bytecodes::_dstore: _jvm->dstore(_bytecodes.get_index(), _jvm->dpop()); break;

      case Bytecodes::_astore_0: do_astore(0); break;
      case Bytecodes::_astore_1: do_astore(1); break;
      case Bytecodes::_astore_2: do_astore(2); break;
      case Bytecodes::_astore_3: do_astore(3); break;
      case Bytecodes::_astore: do_astore(_bytecodes.get_index()); break;

      case Bytecodes::_pop:      // fall through
      case Bytecodes::_pop2:     // fall through
      case Bytecodes::_dup:      // fall through
      case Bytecodes::_dup_x1:   // fall through
      case Bytecodes::_dup_x2:   // fall through
      case Bytecodes::_dup2:     // fall through
      case Bytecodes::_dup2_x1:  // fall through
      case Bytecodes::_dup2_x2:  // fall through
      case Bytecodes::_swap: stack_op(code); break;

      case Bytecodes::_iadd: // fall through
      case Bytecodes::_isub: // fall through
      case Bytecodes::_imul: // fall through
      case Bytecodes::_iand: // fall through
      case Bytecodes::_ior:  // fall through
      case Bytecodes::_ixor: // fall through
      case Bytecodes::_ineg: arith_op(BasicType::T_INT, code); break;
      case Bytecodes::_ishl:  // fall through
      case Bytecodes::_ishr:  // fall through
      case Bytecodes::_iushr: shift_op(BasicType::T_INT, code); break;
      case Bytecodes::_iinc: increment(); break;

      case Bytecodes::_ladd: // fall through
      case Bytecodes::_lsub: // fall through
      case Bytecodes::_lmul: // fall through
      case Bytecodes::_land: // fall through
      case Bytecodes::_lor:  // fall through
      case Bytecodes::_lxor: // fall through
      case Bytecodes::_lneg: arith_op(BasicType::T_LONG, code); break;
      case Bytecodes::_lshl:  // fall through
      case Bytecodes::_lshr:  // fall through
      case Bytecodes::_lushr: shift_op(BasicType::T_LONG, code); break;

      case Bytecodes::_i2l: _jvm->lpush(_ir_builder.CreateSExt(_jvm->ipop(), JeandleType::java2llvm(BasicType::T_LONG, *_context))); break;
      case Bytecodes::_i2b: _jvm->ipush(_ir_builder.CreateSExt(_ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt8Ty(*_context)), JeandleType::java2llvm(BasicType::T_INT, *_context))); break;
      case Bytecodes::_i2c: _jvm->ipush(_ir_builder.CreateZExt(_ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt16Ty(*_context)), JeandleType::java2llvm(BasicType::T_INT, *_context))); break;
      case Bytecodes::_i2s: _jvm->ipush(_ir_builder.CreateSExt(_ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt16Ty(*_context)), JeandleType::java2llvm(BasicType::T_INT, *_context))); break;
      case Bytecodes::_l2i: _jvm->ipush(_ir_builder.CreateTrunc(_jvm->lpop(), JeandleType::java2llvm(BasicType::T_INT, *_context))); break;
      case Bytecodes::_lcmp: lcmp(); break;
    default: return false;
  }
  return true;
}

void JeandleAbstractInterpreter::interpret_block(JeandleBasicBlock* block) {
  assert(block != nullptr, "compile a null block");

  _ir_builder.SetInsertPoint(block->header_llvm_block());

  _block = block;
  _jvm = block->VM_state();
  _pruned_successor = nullptr;
  _skip_block_successors = false;

  // Skip blocks that are unreachable.
  if (_jvm == nullptr) {
    return;
  }

  if (block->is_set(JeandleBasicBlock::is_loop_header) ||
      block->is_set(JeandleBasicBlock::is_jsr_continuation) ||
      block->is_exception_handler() ||
      !block->is_ready()) {
    // A local kept alive only for debugging is never read by bytecodes from
    // this block. If an incoming edge can arrive after the block is parsed, its
    // first value does not establish a stable LLVM PHI type. Keep the local
    // unavailable instead of consulting another compiler's type-flow analysis.
    _jvm->invalidate_debug_only_locals(_method->raw_liveness_at_bci(block->start_bci()));

    // This follows C2's Parse::do_all_blocks(): loop headers and exception
    // handlers always preserve their entry state, and a block that is not ready
    // preserves it for late predecessor merges. C2 gates the readiness check
    // with has_irreducible because ciTypeFlow models irreducible loops and its
    // RPO guarantees that ordinary blocks in reducible control flow are ready.
    // Jeandle builds a separate OSR-rooted CFG and does not model
    // irreducibility, so check readiness directly. This may preserve an extra
    // state for a dead or pruned predecessor, but does not delay parsing or
    // affect correctness. For jsr continuations a ret edge might not exist yet,
    // so even a currently ready block needs this snapshot.
    block->set_initial_jvm(_jvm->copy());
  }

  _bytecodes.reset_to_bci(block->start_bci());

  Bytecodes::Code code = Bytecodes::_illegal;

  if (block->is_exception_handler() && block->is_set(JeandleBasicBlock::always_uncommon_trap)) {
    _bytecodes.force_bci(block->start_bci());
    uncommon_trap(Deoptimization::Reason_unloaded,
                  Deoptimization::Action_reinterpret);
  }

  // Iterate all bytecodes.
  while ((code = _bytecodes.next()) != ciBytecodeStream::EOBC() &&
          !JeandleCompilation::jeandle_error_occurred() &&
          current_bci2block()[_bytecodes.cur_bci()] == _block &&
          !_block->is_set(JeandleBasicBlock::always_uncommon_trap)) {
    // Handle by opcode, see: https://docs.oracle.com/javase/specs/jvms/se21/html/jvms-7.html
    if (interpret_pure_bytecode(code)) {
      continue;
    }
    switch (code) {
      case Bytecodes::_ldc:    // fall through
      case Bytecodes::_ldc_w:  // fall through
      case Bytecodes::_ldc2_w: load_constant(); break;

      // Loads:

      case Bytecodes::_iaload: do_array_load(T_INT); break;
      case Bytecodes::_laload: do_array_load(T_LONG); break;
      case Bytecodes::_faload: do_array_load(T_FLOAT); break;
      case Bytecodes::_daload: do_array_load(T_DOUBLE); break;
      case Bytecodes::_aaload: do_array_load(T_OBJECT); break;
      case Bytecodes::_baload: do_array_load(T_BYTE); break;
      case Bytecodes::_caload: do_array_load(T_CHAR); break;
      case Bytecodes::_saload: do_array_load(T_SHORT); break;

      // Stores:

      case Bytecodes::_iastore: do_array_store(T_INT); break;
      case Bytecodes::_lastore: do_array_store(T_LONG); break;
      case Bytecodes::_fastore: do_array_store(T_FLOAT); break;
      case Bytecodes::_dastore: do_array_store(T_DOUBLE); break;
      case Bytecodes::_aastore: do_array_store(T_OBJECT); break;
      case Bytecodes::_bastore: do_array_store(T_BYTE); break;
      case Bytecodes::_castore: do_array_store(T_CHAR); break;
      case Bytecodes::_sastore: do_array_store(T_SHORT); break;

      // Stack:

      // Math:

      case Bytecodes::_idiv: // fall through
      case Bytecodes::_irem: arith_op(BasicType::T_INT, code); break;
      case Bytecodes::_ldiv: // fall through
      case Bytecodes::_lrem: arith_op(BasicType::T_LONG, code); break;

      case Bytecodes::_fadd: // fall through
      case Bytecodes::_fsub: // fall through
      case Bytecodes::_fmul: // fall through
      case Bytecodes::_fdiv: // fall through
      case Bytecodes::_fneg: // fall through
      case Bytecodes::_frem: arith_op(BasicType::T_FLOAT, code); break;

      case Bytecodes::_dadd: // fall through
      case Bytecodes::_dsub: // fall through
      case Bytecodes::_dmul: // fall through
      case Bytecodes::_ddiv: // fall through
      case Bytecodes::_dneg: // fall through
      case Bytecodes::_drem: arith_op(BasicType::T_DOUBLE, code); break;

      // Conversions:

      case Bytecodes::_i2f: _jvm->fpush(_ir_builder.CreateSIToFP(_jvm->ipop(), JeandleType::java2llvm(BasicType::T_FLOAT, *_context))); break;
      case Bytecodes::_i2d: _jvm->dpush(_ir_builder.CreateSIToFP(_jvm->ipop(), JeandleType::java2llvm(BasicType::T_DOUBLE, *_context))); break;

      case Bytecodes::_l2f: _jvm->fpush(_ir_builder.CreateSIToFP(_jvm->lpop(), JeandleType::java2llvm(BasicType::T_FLOAT, *_context))); break;
      case Bytecodes::_l2d: _jvm->dpush(_ir_builder.CreateSIToFP(_jvm->lpop(), JeandleType::java2llvm(BasicType::T_DOUBLE, *_context))); break;

      case Bytecodes::_f2i: _jvm->ipush(_ir_builder.CreateIntrinsic(JeandleType::java2llvm(BasicType::T_INT, *_context), llvm::Intrinsic::fptosi_sat, {_jvm->fpop()})); break;
      case Bytecodes::_f2l: _jvm->lpush(_ir_builder.CreateIntrinsic(JeandleType::java2llvm(BasicType::T_LONG, *_context), llvm::Intrinsic::fptosi_sat, {_jvm->fpop()})); break;
      case Bytecodes::_f2d: _jvm->dpush(_ir_builder.CreateFPExt(_jvm->fpop(), JeandleType::java2llvm(BasicType::T_DOUBLE, *_context))); break;

      case Bytecodes::_d2i: _jvm->ipush(_ir_builder.CreateIntrinsic(JeandleType::java2llvm(BasicType::T_INT, *_context), llvm::Intrinsic::fptosi_sat, {_jvm->dpop()})); break;
      case Bytecodes::_d2l: _jvm->lpush(_ir_builder.CreateIntrinsic(JeandleType::java2llvm(BasicType::T_LONG, *_context), llvm::Intrinsic::fptosi_sat, {_jvm->dpop()})); break;
      case Bytecodes::_d2f: _jvm->fpush(_ir_builder.CreateFPTrunc(_jvm->dpop(), JeandleType::java2llvm(BasicType::T_FLOAT, *_context))); break;

      // Comparisons:

      case Bytecodes::_ifeq: if_zero(llvm::CmpInst::ICMP_EQ); break;
      case Bytecodes::_ifne: if_zero(llvm::CmpInst::ICMP_NE); break;
      case Bytecodes::_iflt: if_zero(llvm::CmpInst::ICMP_SLT); break;
      case Bytecodes::_ifge: if_zero(llvm::CmpInst::ICMP_SGE); break;
      case Bytecodes::_ifgt: if_zero(llvm::CmpInst::ICMP_SGT); break;
      case Bytecodes::_ifle: if_zero(llvm::CmpInst::ICMP_SLE); break;

      case Bytecodes::_if_icmpeq: if_icmp(llvm::CmpInst::ICMP_EQ); break;
      case Bytecodes::_if_icmpne: if_icmp(llvm::CmpInst::ICMP_NE); break;
      case Bytecodes::_if_icmplt: if_icmp(llvm::CmpInst::ICMP_SLT); break;
      case Bytecodes::_if_icmpgt: if_icmp(llvm::CmpInst::ICMP_SGT); break;
      case Bytecodes::_if_icmpge: if_icmp(llvm::CmpInst::ICMP_SGE); break;
      case Bytecodes::_if_icmple: if_icmp(llvm::CmpInst::ICMP_SLE); break;


      case Bytecodes::_fcmpl: fcmp(T_FLOAT, false); break;
      case Bytecodes::_fcmpg: fcmp(T_FLOAT, true); break;

      case Bytecodes::_dcmpl: fcmp(T_DOUBLE, false); break;
      case Bytecodes::_dcmpg: fcmp(T_DOUBLE, true); break;

      case Bytecodes::_if_acmpeq: if_acmp(llvm::CmpInst::ICMP_EQ); break;
      case Bytecodes::_if_acmpne: if_acmp(llvm::CmpInst::ICMP_NE); break;

      // Control:

      case Bytecodes::_goto: goto_bci(_bytecodes.get_dest()); break;
      case Bytecodes::_jsr: jsr(_bytecodes.get_dest()); break;
      case Bytecodes::_ret: ret(_bytecodes.get_index()); break;

      case Bytecodes::_tableswitch: table_switch(); break;
      case Bytecodes::_lookupswitch: lookup_switch(); break;

      case Bytecodes::_ireturn: add_return_safepoint_poll(); return_current(_jvm->ipop()); break;
      case Bytecodes::_lreturn: add_return_safepoint_poll(); return_current(_jvm->lpop()); break;
      case Bytecodes::_freturn: add_return_safepoint_poll(); return_current(_jvm->fpop()); break;
      case Bytecodes::_dreturn: add_return_safepoint_poll(); return_current(_jvm->dpop()); break;
      case Bytecodes::_areturn: add_return_safepoint_poll(); return_current(_jvm->apop()); break;
      case Bytecodes::_return:  add_return_safepoint_poll(); return_current(nullptr); break;

      // References:

      case Bytecodes::_getstatic: do_getstatic(); break;
      case Bytecodes::_putstatic: do_putstatic(); break;

      case Bytecodes::_getfield: do_getfield(); break;
      case Bytecodes::_putfield: do_putfield(); break;

      case Bytecodes::_invokevirtual:    // fall through
      case Bytecodes::_invokespecial:    // fall through
      case Bytecodes::_invokestatic:     // fall through
      case Bytecodes::_invokeinterface:  // fall through
      case Bytecodes::_invokedynamic: invoke(); break;

      case Bytecodes::_new: do_new(); break;
      case Bytecodes::_newarray: newarray(_bytecodes.get_index_u1()); break;
      case Bytecodes::_anewarray: anewarray(_bytecodes.get_index_u2()); break;

      case Bytecodes::_arraylength: arraylength(); break;
      case Bytecodes::_athrow:
        null_check(_jvm->raw_peek().value());
        dispatch_exception_to_handler(_jvm->apop());
        break;

      case Bytecodes::_checkcast: checkcast(); break;
      case Bytecodes::_instanceof: instanceof(_bytecodes.get_index_u2()); break;

      case Bytecodes::_monitorenter: monitorenter(); break;
      case Bytecodes::_monitorexit: monitorexit(); break;

      // Extended:

      case Bytecodes::_wide: ShouldNotReachHere();

      case Bytecodes::_multianewarray: multianewarray(); break;

      case Bytecodes::_ifnull: if_null(llvm::CmpInst::ICMP_EQ); break;
      case Bytecodes::_ifnonnull: if_null(llvm::CmpInst::ICMP_NE); break;

      case Bytecodes::_goto_w: goto_bci(_bytecodes.get_far_dest()); break;
      case Bytecodes::_jsr_w: jsr(_bytecodes.get_far_dest()); break;

      // Reserved:

      case Bytecodes::_breakpoint: Unimplemented(); break;

      default: {
        tty->print_cr("Unhandled bytecode %s", Bytecodes::name(code));
        ShouldNotReachHere();
      }
    }
  }

  RETURN_VOID_ON_JEANDLE_ERROR();

  // All blocks should have their terminator.
  if (block->tail_llvm_block()->getTerminator() == nullptr) {
    JeandleBasicBlock* fallthrough = block_at(_bytecodes.cur_bci());
    if (fallthrough->is_exception_handler()) {
      merge_into_exception_handler(fallthrough);
      RETURN_VOID_ON_JEANDLE_ERROR();
    }
    _ir_builder.CreateBr(fallthrough->header_llvm_block());
  }

  block->set(JeandleBasicBlock::is_compiled);

  // If the block is marked as always_uncommon_trap, only process its initialized exception handler successors.
  if (block->is_set(JeandleBasicBlock::always_uncommon_trap)) {
    for (JeandleBasicBlock* suc : block->successors()) {
      if (suc->is_exception_handler() &&
          suc->VM_state() != nullptr &&
          !suc->is_set(JeandleBasicBlock::is_compiled)) {
        add_to_work_list(suc);
      }
    }
    return;
  }

  if (_skip_block_successors) {
    _skip_block_successors = false;
    return;
  }

  // Add all successors to work list and set up their JeandleVMStates.
  for (JeandleBasicBlock* suc : block->successors()) {
    // Unstable-if prune: an edge pruned into an uncommon_trap has no LLVM successor edge from this
    // block, so merging into it would add a PHI incoming for a non-predecessor.
    // Skip it; if it has no other predecessor it becomes dead and is removed later.
    if (suc == _pruned_successor) {
      continue;
    }
    // Don't update handlers' VM state here. They are updated by exception throwers.
    llvm::BasicBlock* incoming = block->tail_llvm_block();
    if (!suc->is_exception_handler()) {
      incoming = create_loop_check_entry(suc, block, incoming, block->VM_state());
    }
    if (!suc->is_exception_handler() && !suc->merge_VM_state_from(block->VM_state(), incoming, _method, is_osr())) {
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(false, "failed to merge VM state into successor block");
    }

    if (!suc->is_set(JeandleBasicBlock::is_compiled)) {
      add_to_work_list(suc);
    }
  }
}

void JeandleAbstractInterpreter::uncommon_trap(Deoptimization::DeoptReason reason, Deoptimization::DeoptAction action,
                                                llvm::BasicBlock* insert_block, llvm::Value* original_check) {
  uncommon_trap(Deoptimization::make_trap_request(reason, action), insert_block, original_check);
}

void JeandleAbstractInterpreter::uncommon_trap(int trap_request, llvm::BasicBlock* insert_block, llvm::Value* original_check) {
  JeandlePreserveReexecuteState reexecute_scope(this);
  _should_reexecute = true;
  auto saved_insert_block = _ir_builder.GetInsertBlock();
  auto saved_insert_point = _ir_builder.GetInsertPoint();

  if (insert_block != nullptr) {
    _ir_builder.SetInsertPoint(insert_block);
  }

  llvm::Value* request = _ir_builder.getInt32(trap_request);
  if (original_check != nullptr) {
    // A widened condition may fail even when this bytecode's check succeeds.
    // Record that failed speculation separately, using this original state.
    llvm::Value* predicate_request = _ir_builder.getInt32(Deoptimization::make_trap_request(
        (trap_count(Deoptimization::Reason_predicate) == 0 &&
         _method->method_data()->trap_count(Deoptimization::Reason_predicate) == 0)
            ? Deoptimization::Reason_predicate : Deoptimization::Reason_profile_predicate,
        Deoptimization::Action_reinterpret));
    request = _ir_builder.CreateSelect(original_check, predicate_request, request, "check.trap_request");
  }

  // Emit the trap via `llvm.experimental.deoptimize.<ret_type>`. LLVM's
  // optimization passes (CFG-simplify, JumpThreading, CVP/SCCP, InstCombine)
  // are documented to treat this intrinsic as an opaque barrier and not
  // reverse-propagate "branch outcome -> operand value" facts through it.
  // RewriteStatepointsForGC later converts the call into a statepoint
  // targeting __llvm_deoptimize (declared in the template module) with the
  // deopt operand bundle preserved, so GC oop maps still come out right.
  llvm::Type* ret_type = _llvm_func->getReturnType();
  llvm::Function* deopt_decl = llvm::Intrinsic::getOrInsertDeclaration(
      &_module, llvm::Intrinsic::experimental_deoptimize, {ret_type});
  deopt_decl->setCallingConv(llvm::CallingConv::Hotspot_JIT);
  llvm::CallInst* call = _ir_builder.CreateCall(
      deopt_decl, {request}, {create_current_deopt_bundle()});
  call->setCallingConv(llvm::CallingConv::Hotspot_JIT);
  // The reason also classifies VM metadata guards. Only carry permission
  // from a Java null check. Only cold checks can be widened or marked
  // implicit by create_check_branch.
  bool implicit_null_check = original_check != nullptr;
  if (!implicit_null_check && insert_block != nullptr) {
    if (llvm::BasicBlock* pred = insert_block->getSinglePredecessor()) {
      implicit_null_check = pred->getTerminator()->getMetadata(llvm::LLVMContext::MD_make_implicit) != nullptr;
    }
  }
  Deoptimization::DeoptReason reason = Deoptimization::trap_request_reason(trap_request);
  if (ImplicitNullChecks && implicit_null_check && reason == Deoptimization::Reason_null_check && ProfileTraps && UseInterpreter &&
      Deoptimization::trap_request_action(trap_request) != Deoptimization::Action_none) {
    call->addFnAttr(llvm::Attribute::get(*_context, llvm::jeandle::Metadata::ImplicitNullCheck));
  }

  // LangRef: the block holding this intrinsic must terminate with a `ret`
  // returning the intrinsic's result. Never executed at runtime (the trap
  // deopts), but satisfies the IR verifier and tells optimizers the block
  // has a normal exit instead of `unreachable`.
  if (ret_type->isVoidTy()) {
    _ir_builder.CreateRetVoid();
  } else {
    _ir_builder.CreateRet(call);
  }

  if (insert_block != nullptr) {
    // Recover insert point.
    _ir_builder.SetInsertPoint(saved_insert_block, saved_insert_point);
  }
}

llvm::SmallVector<JeandleBasicBlock*>& JeandleAbstractInterpreter::current_bci2block() {
  return _jsr_scope_data == nullptr ? bci2block() : _jsr_scope_data->bci2block();
}

JeandleBasicBlock* JeandleAbstractInterpreter::block_at(int bci) {
  if (_jsr_scope_data == nullptr) {
    assert(bci >= 0 && bci < (int)bci2block().size(), "bci out of range");
    return bci2block()[bci];
  }
  return _jsr_scope_data->block_at(bci);
}

JsrScopeData* JeandleAbstractInterpreter::push_scope_for_jsr(JeandleBasicBlock* jsr_continuation, int jsr_dest_bci) {
  JsrScopeData* jsr_scope = new JsrScopeData(_jsr_scope_data,
                                             jsr_dest_bci,
                                             jsr_continuation,
                                             current_bci2block(),
                                             _method,
                                             _context,
                                             _llvm_func);
  _jsr_scopes.push_back(jsr_scope);
  _jsr_scope_data = jsr_scope;
  return jsr_scope;
}

bool JeandleAbstractInterpreter::remove_dead_jsr_blocks() {
  for (JsrScopeData* scope : _jsr_scopes) {
    if (!scope->remove_dead_blocks()) {
      return false;
    }
  }
  return true;
}

void JeandleAbstractInterpreter::add_to_work_list(JeandleBasicBlock* block) {
  add_to_work_list(block, _jsr_scope_data);
}

void JeandleAbstractInterpreter::add_to_work_list(JeandleBasicBlock* block, JsrScopeData* jsr_scope) {
  assert(block->jsr_scope() == jsr_scope, "scheduled block must belong to the requested JSR scope");
  if (!block->is_set(JeandleBasicBlock::is_on_work_list)) {
    block->set(JeandleBasicBlock::is_on_work_list);
    _work_list.push_back(block);

    // Sort blocks by their reverse-post-order.
    int rpo = block->reverse_post_order();
    int i = _work_list.size() - 2;
    while (i >= 0) {
      JeandleBasicBlock* cur = _work_list[i];
      if (cur->reverse_post_order() < rpo) {
        _work_list[i + 1] = cur;
      } else {
        break;
      }
      i--;
    }
    _work_list[i + 1] = block;
  }
}

void JeandleAbstractInterpreter::load_constant() {
  ciConstant con = _bytecodes.get_constant();
  if (!con.is_loaded()) {
    // If the constant is unresolved or in error state, run this BC in the interpreter.
    if (_bytecodes.is_in_error()) {
      uncommon_trap(Deoptimization::Reason_unhandled,
                    Deoptimization::Action_none);
    } else {
      int index = _bytecodes.get_constant_pool_index();
      uncommon_trap(Deoptimization::Reason_unloaded,
                    Deoptimization::Action_reinterpret);
    }

    _block->set(JeandleBasicBlock::always_uncommon_trap);

    return;
  }

  TypedValue value = constant_to_value(con);
  _jvm->push(value.actual_type(), value.value());
}

void JeandleAbstractInterpreter::do_aload(int index) {
  BasicType type = _jvm->locals_type_at(index);
  if (type == T_ADDRESS) {
    _jvm->addrpush(_jvm->addrload(index));
  } else {
    _jvm->apush(_jvm->aload(index));
  }
}

void JeandleAbstractInterpreter::do_astore(int index) {
  TypedValue value = _jvm->raw_peek();
  if (parsing_jsr()) {
    if (value.actual_type() == T_ADDRESS) {
      _jsr_scope_data->set_jsr_return_address_local(index);

      for (JsrScopeData* scope = _jsr_scope_data->parent(); scope != nullptr; scope = scope->parent()) {
        if (scope->jsr_return_address_local() == index) {
          JEANDLE_REPORT_ERROR_AND_RET_VOID("subroutine overwrites return address from previous subroutine");
        }
      }
    } else if (index == _jsr_scope_data->jsr_return_address_local()) {
      _jsr_scope_data->set_jsr_return_address_local(-1);
    }
  }

  value = _jvm->raw_pop();
  switch (value.actual_type()) {
    case T_ADDRESS:
      _jvm->addrstore(index, value.value());
      break;
    case T_OBJECT:
    case T_ARRAY:
      _jvm->store(value.actual_type(), index, value.value());
      break;
    default:
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(false, "astore encountered non-reference value");
  }
}

void JeandleAbstractInterpreter::increment() {
  llvm::Value* con = JeandleType::int_const(_ir_builder, _bytecodes.get_iinc_con());
  llvm::Value* result = _ir_builder.CreateAdd(_jvm->iload(_bytecodes.get_index()), con);
  _jvm->istore(_bytecodes.get_index(), result);
}

void JeandleAbstractInterpreter::attach_branch_weights(llvm::BranchInst* br, int bci) {
  JeandleProfile::BranchCounts counts = _profile.branch_at(bci);

  if (!_profile.is_mature() || !counts.valid) {
    return;
  }

  // After an uncommon loop entry the counts combine zero-trip calls with
  // the new distribution. Rotation would use that mixed average to peel
  // the loop and can give the residual backedge zero weight.
  if (_block->is_set(JeandleBasicBlock::is_loop_header) &&
      _method->method_data()->has_trap_at(bci, nullptr, Deoptimization::Reason_unstable_if) > 0) {
    return;
  }

  // Clamp zero counts to 1: an unpruned branch must not advertise an impossible
  // edge to LLVM. A genuinely-never-observed strict-zero side is handled by the unstable-if prune
  // pruning; reaching here with a 0 count means immature profile, where 0 is
  // "rare" rather than "impossible".
  uint32_t taken_weight     = counts.taken     == 0 ? 1u : (uint32_t) counts.taken;
  uint32_t not_taken_weight = counts.not_taken == 0 ? 1u : (uint32_t) counts.not_taken;
  llvm::MDBuilder md_builder(*_context);
  br->setMetadata(llvm::LLVMContext::MD_prof,
                  md_builder.createBranchWeights(taken_weight, not_taken_weight));
}

void JeandleAbstractInterpreter::attach_switch_weights(llvm::SwitchInst* switch_inst, int bci) {
  if (!_profile.is_mature()) {
    return;  // immature profile: let LLVM assume a uniform distribution
  }
  JeandleProfile::SwitchCounts counts = _profile.switch_at(bci);
  if (!counts.valid) {
    return;  // overflow: a saturated case count makes the weights unreliable
  }
  // A SwitchInst's successors are [default, case0, case1, ...]; the cases were added
  // in bytecode order, matching MultiBranchData::count_at(i). Require an exact size
  // match so a weight can never land on the wrong successor.
  if (counts.case_counts.size() != switch_inst->getNumCases()) {
    return;
  }
  // Clamp zero counts to 1 (see attach_branch_weights): an unpruned switch arm must
  // not be advertised as an impossible edge. Skip attaching entirely only when there
  // is no information at all (every count zero).
  llvm::SmallVector<uint32_t, 8> weights;
  weights.push_back(counts.default_count == 0 ? 1u : counts.default_count);
  bool any_nonzero = counts.default_count != 0;
  for (uint32_t count : counts.case_counts) {
    weights.push_back(count == 0 ? 1u : count);
    any_nonzero = any_nonzero || (count != 0);
  }
  if (!any_nonzero) {
    return;  // no information: let LLVM assume a uniform distribution
  }
  llvm::MDBuilder md_builder(*_context);
  switch_inst->setMetadata(llvm::LLVMContext::MD_prof, md_builder.createBranchWeights(weights));
}

// Based on C2's path_is_suitable_for_uncommon_trap, but deliberately more
// conservative: gate the strict-zero unstable-if prune on a mature profile, a
// meaningful sample count, a trap history that hasn't already de-speculated this
// bci, an available interpreter to deopt into, and -- unlike C2 -- skip OSR.
bool JeandleAbstractInterpreter::path_is_suitable_for_unstable_if_prune(
    int bci, JeandleProfile::BranchCounts counts) {
  // The prune deopts the cold side and reinterprets; with no interpreter to
  // re-enter there is nowhere safe to land, so don't prune (matches C2).
  if (!UseInterpreter) {
    return false;
  }
  // More conservative than C2, which prunes OSR too: an OSR compile sees a
  // partially-warmed profile, so an unobserved side may just be a path the
  // resumed frame hasn't reached yet. Skipping OSR avoids that false prune.
  if (is_osr()) {
    return false;
  }
  if (!_profile.is_mature() || !counts.valid) {
    return false;
  }

  return !too_many_traps(_method, bci, Deoptimization::Reason_unstable_if);
}

void JeandleAbstractInterpreter::do_if_branch(llvm::Value* cond, unsigned operands) {
  int bci = _bytecodes.cur_bci();
  JeandleBasicBlock* taken_jbb = block_at(_bytecodes.get_dest());
  JeandleBasicBlock* fallthrough_jbb = block_at(_bytecodes.next_bci());
  llvm::BasicBlock* taken_block = taken_jbb->header_llvm_block();
  llvm::BasicBlock* fallthrough_block = fallthrough_jbb->header_llvm_block();
  auto consume_operands = [&]() {
    while (operands != 0) {
      --operands;
      _jvm->raw_pop();
    }
  };

  // Degenerate `if (cond) {}` where taken == fallthrough. BasicBlockBuilder
  // pushes the shared target into _successors twice, so the post-loop merge
  // must see two LLVM edges -- emit a CondBr (not an unconditional br) but
  // skip branch weights and the unstable-if prune; !prof on a same-target CondBr trips a
  // verifier null-deref on LLVM 22 aarch64.
  if (taken_jbb == fallthrough_jbb) {
    consume_operands();
    if (taken_jbb->is_exception_handler()) {
      // The CondBr contributes two distinct CFG edges to the shared target.
      merge_into_exception_handler(taken_jbb);
      merge_into_exception_handler(taken_jbb);
    }
    _ir_builder.CreateCondBr(cond, taken_block, fallthrough_block);
    return;
  }

  // Unstable-if prune: strict-zero one-side prune into uncommon_trap(Reason_unstable_if).
  // Operands are still on the stack here so the trap deopt bundle sees the
  // pre-if state, same effect as C2's repush_if_args() without re-pushing.
  JeandleProfile::BranchCounts counts = _profile.branch_at(bci);
  if (path_is_suitable_for_unstable_if_prune(bci, counts)) {
    auto emit_pruned_branch = [&](JeandleBasicBlock* hot_jbb,
                                  llvm::BasicBlock* hot_block,
                                  bool cond_true_is_hot,
                                  JeandleBasicBlock* pruned_jbb) {
      llvm::BasicBlock* trap_block =
          llvm::BasicBlock::Create(*_context, "unstable_if_trap", _llvm_func);
      llvm::BranchInst* br =
          cond_true_is_hot ? _ir_builder.CreateCondBr(cond, hot_block, trap_block)
                           : _ir_builder.CreateCondBr(cond, trap_block, hot_block);
      llvm::MDBuilder md_builder(*_context);
      uint32_t hot_weight  = 0x7FFFFFFFu;
      uint32_t cold_weight = 1u;
      br->setMetadata(llvm::LLVMContext::MD_prof,
                      md_builder.createBranchWeights(
                          cond_true_is_hot ? hot_weight : cold_weight,
                          cond_true_is_hot ? cold_weight : hot_weight));
      // TODO: Here maybe we can use the liveness of the pruned branch's bci,
      // then the liveness info will be more accurate.
      uncommon_trap(Deoptimization::Reason_unstable_if,
                    Deoptimization::Action_reinterpret, trap_block);
      consume_operands();
      if (hot_jbb->is_exception_handler()) {
        merge_into_exception_handler(hot_jbb);
      }
      // Skip the pruned JBB in the post-loop successor merge; its preallocated
      // header_llvm_block is reclaimed by remove_dead_blocks.
      _pruned_successor = pruned_jbb;
    };

    if (counts.taken == 0 && counts.not_taken > 0) {
      emit_pruned_branch(fallthrough_jbb, fallthrough_block, /*cond_true_is_hot=*/false,
                         taken_jbb);
      return;
    }
    if (counts.not_taken == 0 && counts.taken > 0) {
      emit_pruned_branch(taken_jbb, taken_block, /*cond_true_is_hot=*/true,
                         fallthrough_jbb);
      return;
    }
  }

  consume_operands();
  if (taken_jbb->is_exception_handler()) {
    merge_into_exception_handler(taken_jbb);
  }
  if (fallthrough_jbb->is_exception_handler()) {
    merge_into_exception_handler(fallthrough_jbb);
  }
  llvm::BranchInst* br = _ir_builder.CreateCondBr(cond, taken_block, fallthrough_block);
  attach_branch_weights(br, bci);
}

void JeandleAbstractInterpreter::if_zero(llvm::CmpInst::Predicate p) {
  if (_bytecodes.get_dest() <= _bytecodes.cur_bci()) {
    add_safepoint_poll();
  }
  // Peek (do not pop): a pruned uncommon_trap must see the operand on the stack.
  llvm::Value* v = _jvm->raw_peek(0).value();
  llvm::Value* cond = _ir_builder.CreateICmp(p, v, JeandleType::int_const(_ir_builder, 0));
  do_if_branch(cond, 1);
}

void JeandleAbstractInterpreter::if_icmp(llvm::CmpInst::Predicate p) {
  if (_bytecodes.get_dest() <= _bytecodes.cur_bci()) {
    add_safepoint_poll();
  }
  // Peek (do not pop): a pruned uncommon_trap must see both operands on the stack.
  llvm::Value* r = _jvm->raw_peek(0).value();
  llvm::Value* l = _jvm->raw_peek(1).value();
  llvm::Value* cond = _ir_builder.CreateICmp(p, l, r);
  do_if_branch(cond, 2);
}

void JeandleAbstractInterpreter::lcmp() {
  llvm::Value* r = _jvm->lpop();
  llvm::Value* l = _jvm->lpop();
  llvm::Value* ne_cmp = _ir_builder.CreateICmpNE(l, r);
  ne_cmp = _ir_builder.CreateZExt(ne_cmp, JeandleType::java2llvm(BasicType::T_INT, *_context));
  llvm::Value* lt_cmp = _ir_builder.CreateICmpSLT(l, r);
  llvm::Value* less_than = JeandleType::int_const(_ir_builder, -1);
  _jvm->ipush(_ir_builder.CreateSelect(lt_cmp, less_than, ne_cmp));
}

void JeandleAbstractInterpreter::if_acmp(llvm::CmpInst::Predicate p) {
  if (_bytecodes.get_dest() <= _bytecodes.cur_bci()) {
    add_safepoint_poll();
  }
  // Peek (do not pop): a pruned uncommon_trap must see both operands on the stack.
  llvm::Value* r = _jvm->raw_peek(0).value();
  llvm::Value* l = _jvm->raw_peek(1).value();
  llvm::Value* cond = _ir_builder.CreateICmp(p, l, r);
  do_if_branch(cond, 2);
}

void JeandleAbstractInterpreter::if_null(llvm::CmpInst::Predicate p) {
  if (_bytecodes.get_dest() <= _bytecodes.cur_bci()) {
    add_safepoint_poll();
  }
  // Peek (do not pop): a pruned uncommon_trap must see the operand on the stack.
  llvm::Value* v = _jvm->raw_peek(0).value();
  llvm::Value* cond = _ir_builder.CreateICmp(p, v, llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(v->getType())));
  do_if_branch(cond, 1);
}

/*
 *  U  L  G  E  Inst         Flag
 * ---------------------------------------------------
 *  1 -1  1  0  fcmpg,dcmpg  true_if_unordered = true
 * -1 -1  1  0  fcmpl,dcmpl  true_if_unordered = false
 */
void JeandleAbstractInterpreter::fcmp(BasicType type, bool true_if_unordered) {
  assert(type == BasicType::T_FLOAT || type == BasicType::T_DOUBLE, "type must be float or double");
  llvm::Value* r = (type == BasicType::T_FLOAT) ? _jvm->fpop() : _jvm->dpop();
  llvm::Value* l = (type == BasicType::T_FLOAT) ? _jvm->fpop() : _jvm->dpop();

  llvm::Value* negative_case = nullptr;
  llvm::Value* non_negative_case = nullptr;
  if (true_if_unordered) {
    negative_case     = _ir_builder.CreateFCmpOLT(l, r);
    non_negative_case = _ir_builder.CreateFCmpUGT(l, r);
  } else {
    negative_case     = _ir_builder.CreateFCmpULT(l, r);
    non_negative_case = _ir_builder.CreateFCmpOGT(l, r);
  }

  non_negative_case = _ir_builder.CreateZExt(non_negative_case, JeandleType::java2llvm(BasicType::T_INT, *_context));
  _jvm->ipush(_ir_builder.CreateSelect(negative_case, JeandleType::int_const(_ir_builder, -1), non_negative_case));
}

void JeandleAbstractInterpreter::merge_into_exception_handler(JeandleBasicBlock* handler_block) {
  // The bytecode verifier guarantees that all paths reaching the same BCI have
  // consistent stack depth and types. So a normal flow branch (goto/if) targeting
  // a handler block has the same stack layout as the exception path. We just need
  // to merge the current VMState into the handler, bypassing the is_exception_handler()
  // skip in the successor loop of interpret_block().
  JeandleVMState* adjusted_state = _jvm->copy();
  if (!handler_block->merge_VM_state_from(adjusted_state, _ir_builder.GetInsertBlock(), _method, is_osr())) {
    JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(false, "failed to merge VM state into exception handler block from normal flow");
  }
  if (!handler_block->is_set(JeandleBasicBlock::is_compiled)) {
    add_to_work_list(handler_block);
  }
}

void JeandleAbstractInterpreter::goto_bci(int bci) {
  if (bci <= _bytecodes.cur_bci()) {
    add_safepoint_poll();
  }
  JeandleBasicBlock* succ = block_at(bci);
  if (succ->is_exception_handler()) {
    merge_into_exception_handler(succ);
  }
  _ir_builder.CreateBr(succ->header_llvm_block());
}

void JeandleAbstractInterpreter::jsr(int dest) {
  int next = _bytecodes.next_bci();
  if (next >= _method->code_size()) {
    JEANDLE_REPORT_ERROR_AND_RET_VOID("too-complicated jsr/ret structure");
  }

  for (JsrScopeData* scope = _jsr_scope_data; scope != nullptr; scope = scope->parent()) {
    if (scope->jsr_entry_bci() == dest) {
      JEANDLE_REPORT_ERROR_AND_RET_VOID("recursive jsr is not supported");
    }
  }

  JeandleBasicBlock* continuation = block_at(next);
  JsrScopeData* jsr_scope = push_scope_for_jsr(continuation, dest);
  JeandleBasicBlock* jsr_start = block_at(dest);

  llvm::Value* return_address =
      _ir_builder.CreateIntToPtr(_ir_builder.getInt64(next), JeandleType::java2llvm(T_ADDRESS, *_context));
  _jvm->addrpush(return_address);

  if (!llvm::is_contained(jsr_start->predecessors(), _block)) {
    BasicBlockBuilder::connect_block(jsr_start, _block);
  }
  _ir_builder.CreateBr(jsr_start->header_llvm_block());
  _block->set_tail_llvm_block(_ir_builder.GetInsertBlock());

  bool merged = jsr_start->merge_VM_state_from(_jvm, _block->tail_llvm_block(), _method, is_osr());
  JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to merge VM state into jsr subroutine");
  add_to_work_list(jsr_start, jsr_scope);

  _jsr_scope_data = jsr_scope->parent();
  _skip_block_successors = true;
  _bytecodes.force_bci(_block->limit_bci());
}

void JeandleAbstractInterpreter::ret(int index) {
  if (!parsing_jsr()) {
    JEANDLE_REPORT_ERROR_AND_RET_VOID("ret encountered while not parsing subroutine");
  }

  if (index != _jsr_scope_data->jsr_return_address_local()) {
    JEANDLE_REPORT_ERROR_AND_RET_VOID("can not handle complicated jsr/ret constructs");
  }

  _jvm->invalidate_local(index);

  JsrScopeData* parent_scope = _jsr_scope_data->parent();
  JeandleBasicBlock* continuation = _jsr_scope_data->jsr_continuation();
  assert(continuation->jsr_scope() == parent_scope,
         "jsr continuation must belong to the parent scope");

  if (!llvm::is_contained(continuation->predecessors(), _block)) {
    BasicBlockBuilder::connect_block(continuation, _block);
  }
  _ir_builder.CreateBr(continuation->header_llvm_block());
  _block->set_tail_llvm_block(_ir_builder.GetInsertBlock());

  bool merged = continuation->merge_VM_state_from(_jvm, _block->tail_llvm_block(), _method, is_osr());
  JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to merge VM state into jsr continuation");
  if (!continuation->is_set(JeandleBasicBlock::is_compiled)) {
    add_to_work_list(continuation, parent_scope);
  }

  _skip_block_successors = true;
  _bytecodes.force_bci(_block->limit_bci());
}

void JeandleAbstractInterpreter::lookup_switch() {
  Bytecode_lookupswitch sw(&_bytecodes);

  int length = sw.number_of_pairs();
  int cur_bci = _bytecodes.cur_bci();

  bool makes_backward_branch = (cur_bci + sw.default_offset()) <= cur_bci;
  for (int i = 0; i < length && !makes_backward_branch; i++) {
    LookupswitchPair pair = sw.pair_at(i);
    if ((cur_bci + pair.offset()) <= cur_bci) {
      makes_backward_branch = true;
    }
  }

  if (makes_backward_branch) {
    add_safepoint_poll();
  }

  llvm::Value* key = _jvm->ipop();
  JeandleBasicBlock* default_block = block_at(cur_bci + sw.default_offset());
  if (default_block->is_exception_handler()) {
    merge_into_exception_handler(default_block);
  }
  llvm::SwitchInst* switch_inst = _ir_builder.CreateSwitch(key, default_block->header_llvm_block(), length);

  for (int i = 0; i < length; i++) {
    LookupswitchPair pair = sw.pair_at(i);
    JeandleBasicBlock* case_block = block_at(cur_bci + pair.offset());
    if (case_block->is_exception_handler()) {
      merge_into_exception_handler(case_block);
    }
    switch_inst->addCase(JeandleType::int_const(_ir_builder, pair.match()), case_block->header_llvm_block());
  }
  attach_switch_weights(switch_inst, cur_bci);
}

void JeandleAbstractInterpreter::table_switch() {
  Bytecode_tableswitch sw(&_bytecodes);

  int length = sw.length();
  int cur_bci = _bytecodes.cur_bci();
  int low = sw.low_key();

  bool makes_backward_branch = (cur_bci + sw.default_offset()) <= cur_bci;
  for (int i = 0; i < length && !makes_backward_branch; i++) {
    if ((cur_bci + sw.dest_offset_at(i)) <= cur_bci) {
      makes_backward_branch = true;
    }
  }

  if (makes_backward_branch) {
    add_safepoint_poll();
  }

  llvm::Value* idx = _jvm->ipop();
  JeandleBasicBlock* default_block = block_at(cur_bci + sw.default_offset());
  if (default_block->is_exception_handler()) {
    merge_into_exception_handler(default_block);
  }
  llvm::SwitchInst* switch_inst = _ir_builder.CreateSwitch(idx, default_block->header_llvm_block(), length);

  for (int i = 0; i < length; i++) {
    JeandleBasicBlock* case_block = block_at(cur_bci + sw.dest_offset_at(i));
    if (case_block->is_exception_handler()) {
      merge_into_exception_handler(case_block);
    }
    switch_inst->addCase(JeandleType::int_const(_ir_builder, i + low), case_block->header_llvm_block());
  }
  attach_switch_weights(switch_inst, cur_bci);
}

// Return the exception edge to complete with the same frame state as the invoke.
llvm::BasicBlock* JeandleAbstractInterpreter::check_link_to_receiver(
    ciMethod* target, const ciTypeStackSlotEntries* profile) {
  vmIntrinsics::ID iid = target->intrinsic_id();
  if (iid != vmIntrinsics::_linkToSpecial && iid != vmIntrinsics::_linkToVirtual &&
      iid != vmIntrinsics::_linkToInterface) {
    return nullptr;
  }

  // A null first argument to an instance linkTo* always throws. The argument
  // profile can record it even when a speculative guard trapped first.
  bool null_seen = profile != nullptr && profile->number_of_entries() > 0 &&
                   TypeEntries::was_null_seen(profile->type(0));
  if (!null_seen && !builtin_throw_is_hot(Deoptimization::Reason_null_check)) {
    return nullptr;
  }

  // These static adapters take the target receiver as their first argument.
  llvm::Value* receiver = _jvm->raw_peek(target->arg_size() - 1).value();
  llvm::BasicBlock* fail = llvm::BasicBlock::Create(*_context, "link_to_null_receiver", _llvm_func);
  llvm::BasicBlock* pass = llvm::BasicBlock::Create(*_context, "link_to_non_null_receiver", _llvm_func);
  _ir_builder.CreateCondBr(_ir_builder.CreateIsNull(receiver), fail, pass);
  if (CURRENT_ENV->jvmti_can_post_on_exceptions()) {
    // Reexecution for JVMTI needs the full argument stack at the invoke BCI.
    _ir_builder.SetInsertPoint(fail);
    uncommon_trap_if_should_post_on_exceptions(Deoptimization::Reason_null_check);
    fail = _ir_builder.GetInsertBlock();
  }
  _ir_builder.SetInsertPoint(pass);
  _block->set_tail_llvm_block(pass);
  return fail;
}

// Generate call instructions.
void JeandleAbstractInterpreter::invoke() {
  bool will_link;
  ciSignature* method_signature = nullptr;
  ciMethod* target = _bytecodes.get_method(will_link, &method_signature);
  ciKlass*  holder = _bytecodes.get_declared_method_holder();
  assert(method_signature != nullptr, "cannot be null");
  assert(will_link == target->is_loaded(), "");

  const Bytecodes::Code bc = _bytecodes.cur_bc_raw();

  if (!will_link) {
    if (bc == Bytecodes::_invokedynamic) {
      uncommon_trap(Deoptimization::Reason_uninitialized,
                    Deoptimization::Action_reinterpret);
    } else {
      uncommon_trap(Deoptimization::Reason_unloaded,
                    Deoptimization::Action_reinterpret);
    }
    _block->set(JeandleBasicBlock::always_uncommon_trap);

    return;
  } else {
    ciInstanceKlass* holder_klass = target->holder();
    if (!holder_klass->is_being_initialized() &&
        !holder_klass->is_initialized() &&
        !holder_klass->is_interface()) {
      uncommon_trap(Deoptimization::Reason_uninitialized,
                    Deoptimization::Action_reinterpret);
      _block->set(JeandleBasicBlock::always_uncommon_trap);

      return;
    }
  }

  const int receiver =
  bc == Bytecodes::_invokespecial   ||
  bc == Bytecodes::_invokevirtual   ||
  bc == Bytecodes::_invokeinterface ||
  (bc == Bytecodes::_invokehandle && !target->is_static());

  llvm::Value* receiver_value = nullptr;

  // If the receiver is null, do not torture the system by attempting to call through it.
  if (receiver) {
    int receiver_depth = target->arg_size() - 1; // Index of stack slots where receiver locates.
    receiver_value = _jvm->raw_peek(receiver_depth).value();

    assert(receiver_value != nullptr, "receiver must be present");
    null_check(receiver_value);
  }

  bool is_method_handle_invoke = (target->is_method_handle_intrinsic() ||
                                  target->is_compiled_lambda_form());

  // Additional receiver subtype checks for interface calls via invokespecial or invokeinterface.
  // Must run before try_lower_intrinsic so that intrinsics (e.g. _getClass) cannot bypass
  // the runtime IllegalAccessError / IncompatibleClassChangeError that the JVMS requires
  // when the receiver is not a subtype of the declaring interface.
  {
    ciKlass* receiver_constraint = nullptr;
    if (bc == Bytecodes::_invokespecial && !target->is_object_initializer()) {
      ciInstanceKlass* sender_klass = _method->holder();
      if (sender_klass->is_interface()) {
        receiver_constraint = sender_klass;
      }
    } else if (bc == Bytecodes::_invokeinterface && target->is_private()) {
      assert(holder->is_interface(), "How did we get a non-interface method here!");
      receiver_constraint = holder;
    }

    if (receiver_constraint != nullptr) {
      assert(receiver, "receiver must be present");

      int receiver_depth = target->arg_size() - 1; // Index of stack slots where receiver locates.
      receiver_value = _jvm->raw_peek(receiver_depth).value();

      Klass* receiver_constraint_klass = (Klass*)(receiver_constraint->constant_encoding());
      llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
      llvm::Value* receiver_constraint_value = _ir_builder.CreateIntToPtr(_ir_builder.getInt64((intptr_t)receiver_constraint_klass),
                                                                          klass_type);

      llvm::CallInst* checkcast = call_java_op("jeandle.checkcast", {receiver_constraint_value, receiver_value});

      int cur_bci = _bytecodes.cur_bci();
      llvm::BasicBlock* checkcast_pass = llvm::BasicBlock::Create(*_context,
                                                                  "bci_" + std::to_string(cur_bci) + "_check_receiver_pass",
                                                                  _llvm_func);
      llvm::BasicBlock* checkcast_fail = llvm::BasicBlock::Create(*_context,
                                                                  "bci_" + std::to_string(cur_bci) + "_check_receiver_fail",
                                                                  _llvm_func);

      _ir_builder.CreateCondBr(checkcast, checkcast_pass, checkcast_fail);

      uncommon_trap(Deoptimization::Reason_class_check, Deoptimization::Action_none, checkcast_fail);

      _ir_builder.SetInsertPoint(checkcast_pass);
      _block->set_tail_llvm_block(checkcast_pass);
    }
  }

  // try inline callee as intrinsic
  if (target->is_loaded()
    && target->check_intrinsic_candidate()
    && try_lower_intrinsic(target)) {
    if (log_is_enabled(Debug, jeandle)) {
      ResourceMark rm;
      stringStream ss;
      target->print_name(&ss);
      log_debug(jeandle)("Method `%s` is parsed as intrinsic", ss.as_string());
    }
    return;
  }

  // Push appendix argument (MethodType, CallSite, etc.), if one.
  if (_bytecodes.has_appendix()) {
    assert(Bytecodes::has_optional_appendix(bc), "appendix only valid for invokedynamic or invokehandle");
    _jvm->push(T_OBJECT, load_oop_constant(_bytecodes.get_appendix()));
  }

  // Special handling for signature-polymorphic methods
  if (Bytecodes::has_optional_appendix(bc)) {
    assert(target->is_method_handle_intrinsic() || target->is_compiled_lambda_form(), "no a target for methodhandle invoke");
    method_signature = target->signature();
  } else {
    assert(method_signature == target->signature(), "method signature unmatched");
  }

  // Keep the full invocation stack until all speculative argument guards have
  // their pre-call state. Reexecution resumes here without replaying effects
  // that preceded this invocation, including argument evaluation.
  const int bci = _bytecodes.cur_bci();
  const ciTypeStackSlotEntries* profile = JeandleSpeculativeNullChecks && !Bytecodes::has_optional_appendix(bc)
      ? _profile.argument_profile_at(bci) : nullptr;
  if (profile != nullptr) {
    int depth = method_signature->size();
    int profile_index = 0;
    for (int i = 0; i < method_signature->count() && profile_index < profile->number_of_entries(); i++) {
      ciType* type = method_signature->type_at(i);
      depth -= type->size();
      if (!is_reference_type(type->basic_type())) {
        continue;
      }
      int index = profile_index++;
      llvm::Value* value = _jvm->raw_peek(depth).value();
      if (llvm::isa<llvm::Constant>(value)) {
        continue;
      }
      ProfilePtrKind kind = _profile.argument_null_kind_at(bci, profile, index);
      if (kind == ProfileMaybeNull) {
        continue;
      }
      auto* pass = llvm::BasicBlock::Create(*_context, "argument_null_profile_pass", _llvm_func);
      auto* fail = llvm::BasicBlock::Create(*_context, "argument_null_profile_fail", _llvm_func);
      // Keep the profile opaque until the inliner has exposed null tests
      // that can consume it. The backend drops the guard otherwise.
      llvm::Function* condition = _module.getFunction("jeandle.argument.null.profile");
      llvm::Value* expected = _ir_builder.CreateCall(condition,
          {value, _ir_builder.getInt1(kind == ProfileNeverNull)});
      _ir_builder.CreateCondBr(expected, pass, fail);
      uncommon_trap(kind == ProfileNeverNull ? Deoptimization::Reason_speculate_null_check
                                             : Deoptimization::Reason_speculate_null_assert,
                    Deoptimization::Action_make_not_entrant, fail);
      _ir_builder.SetInsertPoint(pass);
      _block->set_tail_llvm_block(pass);
    }
  }

  llvm::BasicBlock* null_receiver = target->is_method_handle_intrinsic()
      ? check_link_to_receiver(target, profile) : nullptr;

  // Pop arguments from the JVM stack in reverse order, then the receiver.
  const int arg_size = method_signature->count() + receiver;
  llvm::SmallVector<llvm::Value*> args(arg_size);
  for (int i = method_signature->count() - 1; i >= 0; --i) {
    BasicType type = method_signature->type_at(i)->basic_type();
    args[i + receiver] = _jvm->pop(type);
  }
  if (receiver) {
    args[0] = _jvm->pop(BasicType::T_OBJECT);
  }

  if (null_receiver != nullptr) {
    // As in Graal's explicit exception path, throw at the invoke BCI and
    // unwind through the normal exception edges, including inlined callers.
    llvm::BasicBlock* pass = _ir_builder.GetInsertBlock();
    _ir_builder.SetInsertPoint(null_receiver);
    llvm::Value* thread = call_java_op("jeandle.current_thread", {});
    create_call_ex(JeandleRuntimeRoutine::throw_null_pointer_exception_callee(_module),
                   {thread}, llvm::CallingConv::Hotspot_JIT, {create_current_deopt_bundle()});
    RETURN_VOID_ON_JEANDLE_ERROR();
    _ir_builder.CreateUnreachable();
    _ir_builder.SetInsertPoint(pass);
    _block->set_tail_llvm_block(pass);
  }

  const bool call_does_dispatch =
      (bc == Bytecodes::_invokevirtual || bc == Bytecodes::_invokeinterface) &&
      !target->can_be_statically_bound();
  llvm::InvokeInst* invoke = emit_java_call(
      target, holder, method_signature, args, receiver != 0,
      is_method_handle_invoke, bc, call_does_dispatch);
  RETURN_VOID_ON_JEANDLE_ERROR();

  BasicType return_type = method_signature->return_type()->basic_type();
  if (return_type != BasicType::T_VOID) {
    _jvm->push(return_type, invoke);
  }
}

llvm::InvokeInst* JeandleAbstractInterpreter::emit_java_call(ciMethod* target,
                                                              ciKlass* declared_holder,
                                                              const ciSignature* method_signature,
                                                              llvm::ArrayRef<llvm::Value*> args,
                                                              bool has_receiver,
                                                              bool is_method_handle_invoke,
                                                              Bytecodes::Code bc,
                                                              bool call_does_dispatch,
                                                              bool deoptimize_on_exception,
                                                              bool result_is_non_null) {
  assert(declared_holder != nullptr, "declared holder must be available");
  assert(!call_does_dispatch ||
             ((bc == Bytecodes::_invokevirtual ||
               bc == Bytecodes::_invokeinterface) &&
              has_receiver && !target->can_be_statically_bound()),
         "only non-statically-bound virtual calls may dispatch");
  const int arg_count = method_signature->count() + (has_receiver ? 1 : 0);
  assert(static_cast<int>(args.size()) == arg_count,
         "argument count mismatch: expected %d, got %zu", arg_count, args.size());

  // Build argument types: [receiver?] then signature params in declaration order.
  llvm::SmallVector<llvm::Type*> args_type(arg_count);
  if (has_receiver) {
    args_type[0] = JeandleType::java2llvm(BasicType::T_OBJECT, *_context);
  }
  for (int i = 0; i < method_signature->count(); ++i) {
    BasicType type = method_signature->type_at(i)->basic_type();
    args_type[i + (has_receiver ? 1 : 0)] = JeandleType::java2llvm(type, *_context);
  }

  // Declare callee function type.
  BasicType return_type = method_signature->return_type()->basic_type();
  llvm::FunctionType* func_type = llvm::FunctionType::get(JeandleType::java2llvm(return_type, *_context), args_type, false);
  std::string callee_name = JeandleFuncSig::method_name_with_signature(target);
  if (call_does_dispatch) {
    // Keep dynamic calls distinct from Java function definitions so LLVM
    // cannot resolve a virtual call as a direct call to a same-named symbol.
    callee_name = std::string("__jeandle_dynamic_call.") + callee_name;
  }
  llvm::FunctionCallee callee = _module.getOrInsertFunction(callee_name, func_type);
  llvm::Function* func = llvm::cast<llvm::Function>(callee.getCallee());
  func->setCallingConv(llvm::CallingConv::Hotspot_JIT);
  func->setGC(llvm::jeandle::JeandleGC);
  func->addFnAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaMethod,
      std::to_string(reinterpret_cast<uintptr_t>(target))));
  // Accessor-only inlining may be decided before LLVM asks the VM to parse the
  // callee body, so declarations must carry the same marker as definitions.
  if (target->is_accessor()) {
    func->addFnAttr(llvm::Attribute::get(func->getContext(),
                                         llvm::jeandle::Attribute::JavaAccessorMethod));
  }

  // Decide call type and destination.
  JeandleCompiledCall::Type call_type = JeandleCompiledCall::NOT_A_CALL;
  address dest = nullptr;
  switch (bc) {
    case Bytecodes::_invokevirtual:  // fall through
    case Bytecodes::_invokeinterface: {
      if (call_does_dispatch) {
        call_type = JeandleCompiledCall::DYNAMIC_CALL;
        dest = SharedRuntime::get_resolve_virtual_call_stub();
      } else {
        call_type = JeandleCompiledCall::STATIC_CALL;
        dest = SharedRuntime::get_resolve_opt_virtual_call_stub();
      }
      break;
    }
    case Bytecodes::_invokedynamic:
    case Bytecodes::_invokestatic: {
      call_type = JeandleCompiledCall::STATIC_CALL;
      dest = SharedRuntime::get_resolve_static_call_stub();
      break;
    }
    case Bytecodes::_invokehandle: {
      call_type = JeandleCompiledCall::STATIC_CALL;
      if (target->is_static()) {
        dest = SharedRuntime::get_resolve_static_call_stub();
      } else {
        assert(target->can_be_statically_bound(), "sanity");
        dest = SharedRuntime::get_resolve_opt_virtual_call_stub();
      }
      break;
    }
    case Bytecodes::_invokespecial: {
      call_type = JeandleCompiledCall::STATIC_CALL;
      dest = SharedRuntime::get_resolve_opt_virtual_call_stub();
      break;
    }
    default: ShouldNotReachHere();
  }

  assert(call_type != JeandleCompiledCall::NOT_A_CALL, "legal call type");
  assert(dest != nullptr, "legal destination");

  // Record this call.
  uint32_t id = _compiled_code.next_statepoint_id();
  _compiled_code.push_non_routine_call_site(new CallSiteInfo(call_type, dest, is_method_handle_invoke, id));

  // Every invoke instruction may throw exceptions, handle them here.
  DispatchedDest dispatched =
      dispatch_exception_for_invoke(deoptimize_on_exception);
  RETURN_ON_JEANDLE_ERROR(nullptr);

  // Create the invoke instruction with deopt operands.
  llvm::InvokeInst* invoke = _ir_builder.CreateInvoke(callee, dispatched._normal_dest, dispatched._unwind_dest, args,
                                                      {create_current_deopt_bundle()});

  // Continue to interpret the remaining bytecodes in the current JeandleBasicBlock at dispatched._normal_dest.
  _ir_builder.SetInsertPoint(dispatched._normal_dest);

  // The dispatched._normal_dest is now the new tail block for the current JeandleBasicBlock.
  _block->set_tail_llvm_block(dispatched._normal_dest);

  // Apply attributes and calling convention.
  invoke->setCallingConv(llvm::CallingConv::Hotspot_JIT);
  llvm::Attribute id_attr = llvm::Attribute::get(*_context,
                                                 llvm::jeandle::Attribute::StatepointID,
                                                 std::to_string(id));
  llvm::Attribute patch_bytes_attr = llvm::Attribute::get(*_context,
                                                 llvm::jeandle::Attribute::StatepointNumPatchBytes,
                                                 std::to_string(JeandleCompiledCall::call_site_patch_size(call_type)));
  llvm::Attribute bc_attr = llvm::Attribute::get(*_context,
                                                 llvm::jeandle::Attribute::Bytecode,
                                                 Bytecodes::name(bc));
  llvm::Attribute declared_holder_attr = llvm::Attribute::get(*_context,
                                                 llvm::jeandle::Attribute::DeclaredHolder,
                                                 std::to_string(reinterpret_cast<uintptr_t>(ciEnv::get_instance_klass_for_declared_method_holder(declared_holder)->constant_encoding())));
  invoke->addFnAttr(id_attr);
  invoke->addFnAttr(patch_bytes_attr);
  invoke->addFnAttr(bc_attr);
  invoke->addFnAttr(declared_holder_attr);
  if (has_receiver) {
    invoke->addParamAttr(0, llvm::Attribute::NonNull);
    invoke->addParamAttr(0, llvm::Attribute::NoUndef);
  }
  if (call_type != JeandleCompiledCall::DYNAMIC_CALL) {
    invoke->addFnAttr(llvm::Attribute::get(*_context,
                                            llvm::jeandle::Attribute::MonomorphicTarget));
  }
  if (target->is_method_handle_intrinsic()) {
    llvm::Attribute method_handle_intrinsic_name = llvm::Attribute::get(
        *_context, llvm::jeandle::Attribute::MhIntrinsicName, vmIntrinsics::name_at(target->intrinsic_id()));
      invoke->addFnAttr(method_handle_intrinsic_name);
  }
  if (result_is_non_null) {
    assert(return_type == T_OBJECT, "non-null result must be an object");
    invoke->addRetAttr(llvm::Attribute::NonNull);
  }
  if (return_type != T_VOID) {
    invoke->addRetAttr(llvm::Attribute::NoUndef);
  }

  // Attach java-klass return type attribute to the call site.
  attach_java_klass_ret_attr(invoke, method_signature->return_type(), *_context);

  return invoke;
}

bool JeandleAbstractInterpreter::is_intrinsic_enabled(vmIntrinsics::ID id) {
  // 1) Is this an intrinsic Jeandle can lower?
  if (!JeandleIntrinsicLowering::is_supported(id)) return false;

  // 2) Global / per-method disable flags
  if (vmIntrinsics::is_disabled_by_flags(id)) return false;
  if (CompileTask* task = ciEnv::current()->task()) {
    if (DirectiveSet* directive = task->directive()) {
      if (directive->is_intrinsic_disabled(id)) {
        return false;
      }
    }
  }

  return true;
}

bool JeandleAbstractInterpreter::try_lower_intrinsic(const ciMethod* target) {
  const vmIntrinsics::ID id = target->intrinsic_id();
  if (!is_intrinsic_enabled(id)) {
    return false;
  }

  // 3) Lower. Trap throttling is intrinsic-specific: a lowering may decline,
  // choose a less speculative mode, or deliberately keep emitting its trap.
  JeandleIntrinsicLowering lowering(this);
  return lowering.lower(id, target);
}

// Generate IR for calling into llvm FunctionCallee, without exception handling.
llvm::CallInst* JeandleAbstractInterpreter::create_call(llvm::FunctionCallee callee, llvm::ArrayRef<llvm::Value *> args, llvm::CallingConv::ID calling_conv, llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle) {
  llvm::CallInst *call = _ir_builder.CreateCall(callee, args, deopt_bundle);
  if (auto callee_constant = llvm::dyn_cast<llvm::Constant>(callee.getCallee())) {
    llvm::ConstantInt* addr_value = llvm::dyn_cast<llvm::ConstantInt>(
      llvm::ConstantFoldCastOperand(llvm::Instruction::PtrToInt, callee_constant, llvm::Type::getInt64Ty(*_context), _module.getDataLayout()));
    if (addr_value != nullptr && JeandleRuntimeRoutine::is_gc_leaf((address)addr_value->getZExtValue())) {
      call->addFnAttr(llvm::Attribute::NoUnwind);
      call->addFnAttr(llvm::Attribute::get(call->getContext(), "gc-leaf-function"));
    }
  }
  call->setCallingConv(calling_conv);
  return call;
}

// Generate IR for calling into llvm FunctionCallee, with exception handling.
llvm::InvokeInst* JeandleAbstractInterpreter::create_call_ex(llvm::FunctionCallee callee, llvm::ArrayRef<llvm::Value *> args, llvm::CallingConv::ID calling_conv, llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle, bool deoptimize_on_exception) {

  // Handle exceptions for the routine.
  DispatchedDest dispatched = dispatch_exception_for_invoke(deoptimize_on_exception);
  RETURN_ON_JEANDLE_ERROR(nullptr);

  // Create the invoke instruction.
  llvm::InvokeInst* invoke = _ir_builder.CreateInvoke(callee, dispatched._normal_dest, dispatched._unwind_dest, args, deopt_bundle);

  // Continue to interpret the remaining bytecodes in the current JeandleBasicBlock at dispatched._normal_dest.
  _ir_builder.SetInsertPoint(dispatched._normal_dest);

  // The dispatched._normal_dest is now the new tail block for the current JeandleBasicBlock.
  _block->set_tail_llvm_block(dispatched._normal_dest);

  invoke->setCallingConv(calling_conv);

  return invoke;
}

void JeandleAbstractInterpreter::stack_op(Bytecodes::Code code) {
  switch (code) {
    case Bytecodes::_pop: {
      _jvm->raw_pop();
      break;
    }
    case Bytecodes::_pop2: {
      _jvm->raw_pop();
      _jvm->raw_pop();
      break;
    }
    case Bytecodes::_dup: {
      TypedValue value = _jvm->raw_pop();
      _jvm->raw_push(value);
      _jvm->raw_push(value);
      break;
    }
    case Bytecodes::_dup_x1: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      _jvm->raw_push(value1);
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      break;
    }
    case Bytecodes::_dup_x2: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      TypedValue value3 = _jvm->raw_pop();
      _jvm->raw_push(value1);
      _jvm->raw_push(value3);
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      break;
    }
    case Bytecodes::_dup2: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      break;
    }
    case Bytecodes::_dup2_x1: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      TypedValue value3 = _jvm->raw_pop();
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      _jvm->raw_push(value3);
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      break;
    }
    case Bytecodes::_dup2_x2: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      TypedValue value3 = _jvm->raw_pop();
      TypedValue value4 = _jvm->raw_pop();
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      _jvm->raw_push(value4);
      _jvm->raw_push(value3);
      _jvm->raw_push(value2);
      _jvm->raw_push(value1);
      break;
    }
    case Bytecodes::_swap: {
      TypedValue value1 = _jvm->raw_pop();
      TypedValue value2 = _jvm->raw_pop();
      _jvm->raw_push(value1);
      _jvm->raw_push(value2);
      break;
    }
    default: ShouldNotReachHere();
  }
}

void JeandleAbstractInterpreter::shift_op(BasicType type, Bytecodes::Code code) {
  switch (type) {
    case BasicType::T_INT: {
      llvm::Value* amount = _ir_builder.CreateAnd(_jvm->ipop(), _ir_builder.getInt32(0x1F));
      llvm::Value* operand = _jvm->ipop();
      switch (code) {
        case Bytecodes::_ishl: _jvm->ipush(_ir_builder.CreateShl(operand, amount)); break;
        case Bytecodes::_ishr: _jvm->ipush(_ir_builder.CreateAShr(operand, amount)); break;
        case Bytecodes::_iushr: _jvm->ipush(_ir_builder.CreateLShr(operand, amount)); break;
        default: ShouldNotReachHere();
      }
      break;
    }
    case BasicType::T_LONG: {
      llvm::Value* amount = _ir_builder.CreateZExt(_ir_builder.CreateAnd(_jvm->ipop(),
                                                   _ir_builder.getInt32(0x3F)),
                                                   JeandleType::java2llvm(BasicType::T_LONG, *_context));
      llvm::Value* operand = _jvm->lpop();
      switch (code) {
        case Bytecodes::_lshl: _jvm->lpush(_ir_builder.CreateShl(operand, amount)); break;
        case Bytecodes::_lshr: _jvm->lpush(_ir_builder.CreateAShr(operand, amount)); break;
        case Bytecodes::_lushr: _jvm->lpush(_ir_builder.CreateLShr(operand, amount)); break;
        default: ShouldNotReachHere();
      }
      break;
    }
    default: ShouldNotReachHere();
  }
}

enum class StaticTypeCheck { Unknown, Subtype, Incompatible };

static StaticTypeCheck static_type_check(llvm::Value* obj, ciKlass* target) {
  // Loop PHIs may still lack backedges while parsing. Query only direct
  // producers, looking through the decoding cast on a compressed field load.
  // OSR locals and unverified interface declarations carry no class fact.
  if (auto* cast = llvm::dyn_cast<llvm::AddrSpaceCastInst>(obj)) {
    if (!llvm::jeandle::isOopCast(cast->getSrcTy(), cast->getDestTy())) {
      return StaticTypeCheck::Unknown;
    }
    obj = cast->getOperand(0);
  }
  if (!llvm::isa<llvm::Argument, llvm::LoadInst, llvm::CallBase>(obj) ||
      llvm::jeandle::getJavaIdentityInput(obj) != nullptr) {
    return StaticTypeCheck::Unknown;
  }
  auto type = llvm::jeandle::getJavaType(obj, nullptr, nullptr, nullptr);
  if (!type.isKnown()) {
    return StaticTypeCheck::Unknown;
  }
  uintptr_t super = reinterpret_cast<uintptr_t>(target->constant_encoding());
  if (JeandleVMCallback::is_subtype(type.Klass, super)) {
    return StaticTypeCheck::Subtype;
  }
  return llvm::jeandle::areKlassesIncompatible(type.Klass, type.Exact, super)
      ? StaticTypeCheck::Incompatible : StaticTypeCheck::Unknown;
}

bool JeandleAbstractInterpreter::guard_profiled_type(llvm::Value* obj, ciKlass* target) {
  if (llvm::isa<llvm::Constant>(obj) || _bytecodes.is_unresolved_klass() ||
      target == ciEnv::current()->Object_klass() || is_effectively_final(target)) {
    return false;
  }

  JeandleProfile::TypeCheckProfile profile = _profile.type_check_at(_bytecodes.cur_bci());
  if (profile.receiver == nullptr) {
    return false;
  }
  bool is_checkcast = _bytecodes.cur_bc() == Bytecodes::_checkcast;
  if (is_checkcast) {
    // Primary supers already have a fixed-offset test. Replace a secondary
    // lookup only if the exact class proves that the cast must succeed.
    const juint secondary_offset = in_bytes(Klass::secondary_super_cache_offset());
    if (target->super_check_offset() != secondary_offset || !profile.receiver->is_subtype_of(target)) {
      return false;
    }
  }

  // Static types describe non-null values. A cast to a known supertype
  // preserves the operand for both null and non-null inputs.
  StaticTypeCheck result = static_type_check(obj, target);
  if (is_checkcast && result == StaticTypeCheck::Subtype) {
    return true;
  }

  if (profile.never_null) {
    // Null is legal for both bytecodes. Keep this guard cold so it always
    // deoptimizes to the original state and can never throw a fast NPE.
    auto* guard = llvm::BasicBlock::Create(*_context, "type_guard", _llvm_func);
    auto* unexpected_null = llvm::BasicBlock::Create(*_context, "type_null", _llvm_func);
    create_check_branch(_ir_builder.CreateIsNotNull(obj), guard, unexpected_null,
                        Deoptimization::Reason_null_check, false /* hot */, false /* allow_widen */);
    _ir_builder.SetInsertPoint(guard);
    _block->set_tail_llvm_block(guard);
  }

  // Leave the ordinary type check to LLVM when an exact receiver cannot
  // improve its result.
  if (result != StaticTypeCheck::Unknown) {
    return false;
  }

  // The profiled class may be loaded by an unrelated loader. Keep the
  // embedded pointer visible to nmethod unloading even after folding.
  Metadata* encoding = profile.receiver->constant_encoding();
  ciEnv::current()->oop_recorder()->find_index(encoding);
  auto* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* expected = _ir_builder.CreateIntToPtr(_ir_builder.getInt64((intptr_t)encoding), klass_type);
  auto* miss = llvm::BasicBlock::Create(*_context, "type_miss", _llvm_func);
  auto* pass = llvm::BasicBlock::Create(*_context, "type_pass", _llvm_func);
  if (!profile.never_null) {
    auto* guard = llvm::BasicBlock::Create(*_context, "type_guard", _llvm_func);
    _ir_builder.CreateCondBr(_ir_builder.CreateIsNull(obj), pass, guard);
    _ir_builder.SetInsertPoint(guard);
  }
  auto* actual = call_java_op("jeandle.load_klass", {obj});
  auto* exact = call_java_op("jeandle.check_exact_klass", {expected, actual});
  _ir_builder.CreateCondBr(exact, pass, miss);
  // A different class may still satisfy the target. Reexecute the bytecode
  // with its original operand stack and let the interpreter decide.
  uncommon_trap(Deoptimization::Reason_class_check, Deoptimization::Action_maybe_recompile, miss);
  _ir_builder.SetInsertPoint(pass);
  _block->set_tail_llvm_block(pass);
  return true;
}

void JeandleAbstractInterpreter::checkcast() {
  llvm::Value* obj = _jvm->raw_peek().value();

  bool will_link;
  ciKlass* ci_super_klass = _bytecodes.get_klass(will_link);

  if (!will_link) {
    null_assert(obj);
    return;
  }

  if (guard_profiled_type(obj, ci_super_klass)) {
    return;
  }

  Klass* super_klass = (Klass*)(ci_super_klass->constant_encoding());
  llvm::PointerType* klass_type = llvm::PointerType::get(*_context,llvm::jeandle::AddrSpace::CHeapAddrSpace);

  llvm::Value* super_klass_addr = _ir_builder.getInt64((intptr_t)super_klass);
  llvm::Value* super_klass_ptr = _ir_builder.CreateIntToPtr(super_klass_addr,klass_type);

  llvm::CallInst* call = call_java_op("jeandle.checkcast", {super_klass_ptr, obj});

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* checkcast_pass = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_checkcast_pass",
                                                               _llvm_func);
  llvm::BasicBlock* checkcast_fail = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_checkcast_fail",
                                                               _llvm_func);

  _ir_builder.CreateCondBr(call, checkcast_pass, checkcast_fail);

  builtin_throw(Deoptimization::Reason_class_check, checkcast_fail);

  _ir_builder.SetInsertPoint(checkcast_pass);
  _block->set_tail_llvm_block(checkcast_pass);
}

void JeandleAbstractInterpreter::instanceof(int klass_index) {
  llvm::Value* obj = _jvm->raw_peek().value();

  bool will_link;
  ciKlass* ci_super_klass = _bytecodes.get_klass(will_link);

  if (!will_link) {
    null_assert(obj);
    _jvm->apop(); // Object was already fetched by raw_peek().
    _jvm->ipush(JeandleType::int_const(_ir_builder, 0));
    return;
  }

  llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  guard_profiled_type(obj, ci_super_klass);
  _jvm->apop();

  Klass* super_klass = (Klass*)(ci_super_klass->constant_encoding());
  llvm::Value* super_klass_addr = _ir_builder.getInt64((intptr_t)super_klass);
  llvm::Value* super_klass_ptr = _ir_builder.CreateIntToPtr(super_klass_addr, klass_type);

  llvm::CallInst* call = call_java_op("jeandle.instanceof", {super_klass_ptr, obj});

  _jvm->ipush(call);
}

void JeandleAbstractInterpreter::arith_op(BasicType type, Bytecodes::Code code) {
  assert(type == BasicType::T_INT || type == BasicType::T_LONG ||
         type == BasicType::T_FLOAT || type == BasicType::T_DOUBLE, "unexpected type");

  if (code == Bytecodes::_idiv || code == Bytecodes::_irem ||
      code == Bytecodes::_ldiv || code == Bytecodes::_lrem) {
    size_t depth = is_double_word_type(type) ? 1 : 0;
    zero_check(_jvm->raw_peek(depth).value());
  }

  llvm::Value* r = _jvm->pop(type);
  llvm::Value* l = nullptr;

  if (!(code == Bytecodes::_ineg || code == Bytecodes::_lneg ||
      code == Bytecodes::_fneg || code == Bytecodes::_dneg)) {
    l = _jvm->pop(type);
  }

  switch (code) {
    // Integral
    case Bytecodes::_iadd: // fall through
    case Bytecodes::_ladd: _jvm->push(type, _ir_builder.CreateAdd(l, r)); break;
    case Bytecodes::_isub: // fall through
    case Bytecodes::_lsub: _jvm->push(type, _ir_builder.CreateSub(l, r)); break;
    case Bytecodes::_imul: // fall through
    case Bytecodes::_lmul: _jvm->push(type, _ir_builder.CreateMul(l, r)); break;
    case Bytecodes::_idiv: _jvm->push(type, call_java_op("jeandle.idiv", {l, r})); break;
    case Bytecodes::_ldiv: _jvm->push(type, call_java_op("jeandle.ldiv", {l, r})); break;
    case Bytecodes::_irem: _jvm->push(type, call_java_op("jeandle.irem", {l, r})); break;
    case Bytecodes::_lrem: _jvm->push(type, call_java_op("jeandle.lrem", {l, r})); break;
    case Bytecodes::_iand: // fall through
    case Bytecodes::_land: _jvm->push(type, _ir_builder.CreateAnd(l, r)); break;
    case Bytecodes::_ior:  // fall through
    case Bytecodes::_lor:  _jvm->push(type, _ir_builder.CreateOr(l, r)); break;
    case Bytecodes::_ixor: // fall through
    case Bytecodes::_lxor: _jvm->push(type, _ir_builder.CreateXor(l, r)); break;
    case Bytecodes::_ineg: // fall through
    case Bytecodes::_lneg: {
      assert(l == nullptr, "only one operand for negation");
      _jvm->push(type, _ir_builder.CreateNeg(r));
      break;
    }
    // Floating-Point
    case Bytecodes::_fadd: // fall through
    case Bytecodes::_dadd: _jvm->push(type, _ir_builder.CreateFAdd(l, r)); break;
    case Bytecodes::_fsub: // fall through
    case Bytecodes::_dsub: _jvm->push(type, _ir_builder.CreateFSub(l, r)); break;
    case Bytecodes::_fmul: // fall through
    case Bytecodes::_dmul: _jvm->push(type, _ir_builder.CreateFMul(l, r)); break;
    case Bytecodes::_fdiv: // fall through
    case Bytecodes::_ddiv: _jvm->push(type, _ir_builder.CreateFDiv(l, r)); break;
    case Bytecodes::_frem: {
      _jvm->fpush(create_call(JeandleRuntimeRoutine::SharedRuntime_frem_callee(_module), {l, r}, llvm::CallingConv::C));
      break;
    }
    case Bytecodes::_drem: {
      _jvm->dpush(create_call(JeandleRuntimeRoutine::SharedRuntime_drem_callee(_module), {l, r}, llvm::CallingConv::C));
      break;
    }
    case Bytecodes::_fneg: // fall through
    case Bytecodes::_dneg: {
      assert(l == nullptr, "only one operand for negation");
      _jvm->push(type, _ir_builder.CreateFNeg(r));
      break;
    }
    default: ShouldNotReachHere();
  }
}

JeandlePreserveReexecuteState::JeandlePreserveReexecuteState(JeandleAbstractInterpreter* interp)
  : _interp(interp), _saved(interp->_should_reexecute) {}

JeandlePreserveReexecuteState::~JeandlePreserveReexecuteState() {
  _interp->_should_reexecute = _saved;
}

// Call a Java operation, without exception handling.
llvm::CallInst* JeandleAbstractInterpreter::call_java_op(llvm::StringRef java_op, llvm::ArrayRef<llvm::Value*> args, llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle ) {
  llvm::Function* java_op_func = _module.getFunction(java_op);
  assert(java_op_func != nullptr, "invalid JavaOp");
  llvm::CallInst* call_inst = create_call(java_op_func, args, llvm::CallingConv::Hotspot_JIT, deopt_bundle);
  return call_inst;
}

// Call a Java operation, with exception handling.
llvm::InvokeInst* JeandleAbstractInterpreter::call_java_op_ex(llvm::StringRef java_op, llvm::ArrayRef<llvm::Value*> args, llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle, bool deoptimize_on_exception) {
  llvm::Function* java_op_func = _module.getFunction(java_op);
  assert(java_op_func != nullptr, "invalid JavaOp");
  llvm::InvokeInst* invoke_inst = create_call_ex(java_op_func, args, llvm::CallingConv::Hotspot_JIT, deopt_bundle, deoptimize_on_exception);
  RETURN_ON_JEANDLE_ERROR(nullptr);
  if (java_op == "jeandle.new_instance" || java_op == "jeandle.new_array") {
    attach_allocation_result_attrs(invoke_inst);
  }
  return invoke_inst;
}

llvm::OperandBundleDef JeandleAbstractInterpreter::create_current_deopt_bundle() {
  ensure_orig_pc_slot();
  int bci = _bytecodes.cur_bci();
  // Per-bci liveness lets deopt_args drop locals that are dead at this bci, so they
  // are not pinned live across the deopt point (cf. C2's liveness-pruned debug info).
  // liveness_at_bci caches the analysis in ciMethod after first use, so this is cheap;
  // in debug modes (retain locals / DeoptimizeALot) it returns all-live -> no pruning.
  MethodLivenessResult liveness = _method->liveness_at_bci(bci);
  return llvm::OperandBundleDef("deopt", _jvm->deopt_args(_ir_builder, liveness, _parse_context, bci, _should_reexecute));
}

llvm::Value* JeandleAbstractInterpreter::load_oop_constant(ciObject* object) {
  assert(object != nullptr && !object->is_null_object(), "must be a non-null constant");
  llvm::Value* handle = JeandleCompilation::current()->find_or_insert_oop(object);
  llvm::LoadInst* value = _ir_builder.CreateLoad(JeandleType::java2llvm(T_OBJECT, *_context), handle);
  attach_non_null_load_metadata(value);
  return value;
}

TypedValue JeandleAbstractInterpreter::constant_to_value(ciConstant con) {
  if (!con.is_valid()) {
    return TypedValue::null_value();
  }

  switch (con.basic_type()) {
    case BasicType::T_BOOLEAN: return TypedValue(T_BOOLEAN, JeandleType::int_const(_ir_builder, con.as_boolean()));
    case BasicType::T_BYTE:    return TypedValue(T_BYTE, JeandleType::int_const(_ir_builder, con.as_byte()));
    case BasicType::T_CHAR:    return TypedValue(T_CHAR, JeandleType::int_const(_ir_builder, con.as_char()));
    case BasicType::T_SHORT:   return TypedValue(T_SHORT, JeandleType::int_const(_ir_builder, con.as_short()));
    case BasicType::T_INT:     return TypedValue(T_INT, JeandleType::int_const(_ir_builder, con.as_int()));
    case BasicType::T_LONG:    return TypedValue(T_LONG, JeandleType::long_const(_ir_builder, con.as_long()));
    case BasicType::T_FLOAT:   return TypedValue(T_FLOAT, JeandleType::float_const(_ir_builder, con.as_float()));
    case BasicType::T_DOUBLE:  return TypedValue(T_DOUBLE, JeandleType::double_const(_ir_builder, con.as_double()));
    case BasicType::T_ARRAY:   // fall through
    case BasicType::T_OBJECT: {
      ciObject* con_obj = con.as_object();
      if (con_obj->is_null_object()) {
        llvm::Value* value = llvm::ConstantPointerNull::get(
            llvm::cast<llvm::PointerType>(JeandleType::java2llvm(BasicType::T_OBJECT, *_context)));
        return TypedValue(T_OBJECT, value);
      }
      return TypedValue(T_OBJECT, load_oop_constant(con_obj));
    }
    default:
      Unimplemented();
      return TypedValue::null_value();
  }
}

void JeandleAbstractInterpreter::do_field_access(bool is_get, bool is_static) {
  bool will_link;
  ciField* field = _bytecodes.get_field(will_link);
  if (!will_link) {
    uncommon_trap(Deoptimization::Reason_unloaded,
                  Deoptimization::Action_reinterpret);
    _block->set(JeandleBasicBlock::always_uncommon_trap);
    return;
  }

  ciInstanceKlass* field_holder = field->holder();
  if (!is_get && field->is_call_site_target() &&
      (!(_method->holder() == field_holder && _method->is_object_initializer()))) {
    // TODO: To keep consistent with C2, but no suitable test case for now.
    // uncommon_trap(Deoptimization::Reason_unhandled,
    //               Deoptimization::Action_reinterpret);
    // _block->set(JeandleBasicBlock::always_uncommon_trap);
    // return;
    Unimplemented();
  }

  if (_compiled_code.needs_clinit_barrier(field, _method)) {
    clinit_barrier(field_holder, _method);
    if (_block->is_set(JeandleBasicBlock::always_uncommon_trap)) {
      return;
    }
  }

  if (!is_static) {
    size_t depth = is_get ? 0 : field->type()->size();
    null_check(_jvm->raw_peek(depth).value());
  }

  if (is_get) {
    do_get_xxx(field, is_static);
  } else {
    do_put_xxx(field, is_static);
  }
}

void JeandleAbstractInterpreter::do_get_xxx(ciField* field, bool is_static) {
  // Expose static final Class mirrors to Class intrinsic lowering. Keep other
  // static constants as loads so the normal constant-field passes handle them.
  if (field->is_static_constant() && field->layout_type() == T_OBJECT &&
      field->type()->is_loaded()) {
    ciConstant constant = field->constant_value();
    ciObject* object = constant.is_valid() ? constant.as_object() : nullptr;
    if (object != nullptr && object->is_instance() &&
        object->as_instance()->java_mirror_type() != nullptr) {
      _jvm->push(field->type()->basic_type(), constant_to_value(constant).value());
      return;
    }
  }

  int offset = field->offset_in_bytes();
  llvm::Value* addr = nullptr;
  llvm::Value* receiver = is_static ? nullptr : _jvm->apop();

  if (is_static) {
    addr = compute_static_field_address(field->holder(), offset);
  } else {
    addr = compute_instance_field_address(receiver, offset);
  }

  bool is_volatile = field->is_volatile();
  BasicType bt = field->layout_type();
  llvm::AtomicOrdering ordering = is_volatile
      ? llvm::AtomicOrdering::SequentiallyConsistent
      : llvm::AtomicOrdering::Unordered;
  if (UseCompressedOops && is_reference_type(bt)) {
    bt = T_NARROWOOP;
  }
  bool is_referent = !is_static && is_reference_type(field->layout_type()) &&
      field->holder()->is_subclass_of(ciEnv::current()->Reference_klass()) &&
      offset == java_lang_ref_Reference::referent_offset();
  llvm::Value* value;
  if (is_referent) {
    value = call_java_op("jeandle.reference_get", {receiver});
    // GC may clear the initialized referent to null. Decoding and the SATB
    // barrier preserve that Java value without making it non-null.
    llvm::cast<llvm::CallBase>(value)->addRetAttr(llvm::Attribute::NoUndef);
    bt = T_OBJECT; // The JavaOp performs compressed-oop decoding itself.
  } else {
    value = load_from_address(addr, bt, ordering, true /* is_java_value */);
  }

  // Attach java-klass metadata to the actual field load before decoding.
  // Skip interface types: the verifier does not enforce interface types,
  // so a field declared as an interface could hold any Object at runtime.
  if (field->type()->is_klass()) {
    ciKlass* field_klass = field->type()->as_klass();
    if (field_klass->is_loaded() && !is_unverified_interface(field_klass)) {
      Klass* klass_enc = (Klass*)(field_klass->constant_encoding());
      if (is_referent) {
        auto* call = llvm::cast<llvm::CallBase>(value);
        call->addRetAttr(llvm::Attribute::get(
            *_context, llvm::jeandle::Attribute::JavaKlass,
            std::to_string((uintptr_t)klass_enc)));
        if (is_effectively_final(field_klass)) {
          call->addRetAttr(llvm::Attribute::get(
              *_context, llvm::jeandle::Attribute::JavaKlassExact));
        }
      } else if (llvm::Instruction* load_inst = llvm::dyn_cast<llvm::Instruction>(value)) {
        llvm::MDNode* klass_md = llvm::MDNode::get(*_context, {
            llvm::ConstantAsMetadata::get(_ir_builder.getInt64((intptr_t)klass_enc))
        });
        load_inst->setMetadata(llvm::jeandle::Metadata::JavaKlass, klass_md);
        if (is_effectively_final(field_klass)) {
          load_inst->setMetadata(llvm::jeandle::Metadata::JavaKlassExact,
                                 llvm::MDNode::get(*_context, {}));
        }
      }
    }
  }

  if (bt == T_NARROWOOP) {
    llvm::Type* oop_type = JeandleType::java2llvm(T_OBJECT, *_context);
    value = llvm::jeandle::createOopCast(_ir_builder, value, oop_type);
  }

  _jvm->push(field->type()->basic_type(), value);
}

void JeandleAbstractInterpreter::do_put_xxx(ciField* field, bool is_static) {
  int offset = field->offset_in_bytes();
  llvm::Value* addr = nullptr;

  llvm::Value* value = _jvm->pop(field->type()->basic_type());

  if (is_static) {
    addr = compute_static_field_address(field->holder(), offset);
  } else {
    addr = compute_instance_field_address(_jvm->apop(), offset);
  }

  bool is_volatile = field->is_volatile();
  BasicType bt = field->layout_type();
  llvm::AtomicOrdering ordering = is_volatile
      ? llvm::AtomicOrdering::SequentiallyConsistent
      : llvm::AtomicOrdering::Unordered;
  if (UseCompressedOops && is_reference_type(bt)) {
    llvm::Type* narrow_oop_type = JeandleType::java2llvm(T_NARROWOOP, *_context);
    value = llvm::jeandle::createOopCast(_ir_builder, value, narrow_oop_type);
    bt = T_NARROWOOP;
  }
  store_to_address(addr, value, bt, ordering);
  // Like C2 (Parse::do_put_xxx in parse3.cpp), only INSTANCE field writes
  // feed the exit barriers: the freeze orders this object's initialization
  // writes before publication, and the @Stable release orders a freshly
  // written instance field value. A static store writes neither the object
  // under construction nor a fresh instance field.
  if (!is_static) {
    _wrote_fields = true;
    _wrote_final |= field->is_final();
    _wrote_volatile |= is_volatile;
    _wrote_stable |= field->is_stable();
  }
}

llvm::Value* JeandleAbstractInterpreter::compute_instance_field_address(llvm::Value* obj, int offset) {
  return _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context), obj,
                                       _ir_builder.getInt64(offset));
}

llvm::Value* JeandleAbstractInterpreter::compute_static_field_address(ciInstanceKlass* holder, int offset) {
  ciInstance* holder_instance = holder->java_mirror();
  llvm::Value* holder_oop = load_oop_constant(holder_instance);
  return _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context),
                                       holder_oop,
                                       _ir_builder.getInt64(offset));
}

llvm::Value* JeandleAbstractInterpreter::load_from_address(
    llvm::Value* addr, BasicType type, llvm::AtomicOrdering ordering,
    bool is_java_value) {
  llvm::Type* expected_ty = JeandleType::java2llvm(type, *_context);
  llvm::LoadInst* load_inst = nullptr;
  llvm::Value* res_inst = nullptr;
  switch (type) {
    case T_BOOLEAN: {
      load_inst = _ir_builder.CreateLoad(llvm::Type::getInt8Ty(*_context), addr);
      res_inst = _ir_builder.CreateZExt(load_inst, expected_ty);
      break;
    }
    case T_BYTE: {
      load_inst = _ir_builder.CreateLoad(llvm::Type::getInt8Ty(*_context), addr);
      res_inst = _ir_builder.CreateSExt(load_inst, expected_ty);
      break;
    }
    case T_CHAR: {
      load_inst = _ir_builder.CreateLoad(llvm::Type::getInt16Ty(*_context), addr);
      res_inst = _ir_builder.CreateZExt(load_inst, expected_ty);
      break;
    }
    case T_SHORT: {
      load_inst = _ir_builder.CreateLoad(llvm::Type::getInt16Ty(*_context), addr);
      res_inst = _ir_builder.CreateSExt(load_inst, expected_ty);
      break;
    }
    default: {
      load_inst = _ir_builder.CreateLoad(expected_ty, addr);
      res_inst = load_inst;
      break;
    }
  }

  if (is_java_value) {
    load_inst->setMetadata(llvm::LLVMContext::MD_noundef, llvm::MDNode::get(*_context, {}));
  }

  load_inst->setAtomic(ordering);

  return res_inst;
}

void JeandleAbstractInterpreter::store_to_address(
    llvm::Value* addr, llvm::Value* value, BasicType type,
    llvm::AtomicOrdering ordering) {
  llvm::Type* expected_ty = JeandleType::java2llvm(type, *_context);
  assert(value->getType() == expected_ty, "Value type must match field type");

  switch (type) {
    case T_BOOLEAN: {
      value = _ir_builder.CreateTrunc(value, llvm::Type::getInt8Ty(*_context));
      value = _ir_builder.CreateAnd(value, _ir_builder.getInt8(1));
      break;
    }
    case T_BYTE: {
      value = _ir_builder.CreateTrunc(value, llvm::Type::getInt8Ty(*_context));
      break;
    }
    case T_CHAR: // fall through
    case T_SHORT: {
      value = _ir_builder.CreateTrunc(value, llvm::Type::getInt16Ty(*_context));
      break;
    }
    default:
      break;
  }

  llvm::StoreInst* store_inst = _ir_builder.CreateStore(value, addr);

  store_inst->setAtomic(ordering);
}

void JeandleAbstractInterpreter::add_safepoint_poll() {
  call_java_op("jeandle.safepoint_poll", {}, {create_current_deopt_bundle()});
}

void JeandleAbstractInterpreter::add_return_safepoint_poll() {
  if (!_parse_context.is_root()) {
    return;
  }
  add_safepoint_poll();
}

void JeandleAbstractInterpreter::arraylength() {
  null_check(_jvm->raw_peek().value());

  llvm::Value* array_oop = _jvm->apop();

  llvm::CallInst* call = call_java_op("jeandle.arraylength", {array_oop});
  _jvm->ipush(call);
}

// Jeandle counterpart of C2 GraphKit::load_object_klass().
llvm::Value* JeandleAbstractInterpreter::load_object_klass(llvm::Value* obj) {
  llvm::CallBase* allocation = llvm::dyn_cast<llvm::CallBase>(obj);
  llvm::Function* new_array = _module.getFunction("jeandle.new_array");
  llvm::Function* new_instance = _module.getFunction("jeandle.new_instance");
  if (allocation != nullptr &&
      ((new_array != nullptr &&
        allocation->getCalledFunction() == new_array) ||
       (new_instance != nullptr &&
        allocation->getCalledFunction() == new_instance))) {
    // Keep the allocation invoke and its exceptional edge; only reuse its
    // Klass input on the successful path.
    llvm::Value* klass = allocation->getArgOperand(0);
    assert(klass->getType()->isPointerTy(), "allocation klass must be a pointer");
    return klass;
  }

  // Loop PHIs are completed after their bodies are parsed. Defer type-based
  // Klass folding to LLVM, where all incoming values and guards are available.
  llvm::CallInst* loaded_klass = call_java_op("jeandle.load_klass", {obj});
  loaded_klass->setName("arraycopy_klass");
  return loaded_klass;
}

// Jeandle counterpart of C2 GraphKit::get_layout_helper(). If Klass is a
// compile-time constant with a non-neutral layout helper, return the value via
// constant_value. Otherwise emit the unordered runtime load.
llvm::Value* JeandleAbstractInterpreter::get_layout_helper(
    llvm::Value* klass, jint& layout_con) {
  // Match GraphKit::get_layout_helper(): a known Klass is represented by a
  // null returned value plus a constant layout_con; otherwise load the layout
  // helper from the Klass at runtime. LLVM does not carry C2's TypeKlassPtr,
  // so reuse the shared Klass-constant extraction for supported IR wrappers.
  layout_con = Klass::_lh_neutral_value;
  if (!StressReflectiveCode) {
    Klass* known_klass = reinterpret_cast<Klass*>(
        llvm::jeandle::extractKlassConstant(klass));
    if (known_klass != nullptr) {
      const jint known_layout = known_klass->layout_helper();
      if (known_layout != Klass::_lh_neutral_value) {
        layout_con = known_layout;
        return nullptr;
      }
    }
  }

  return call_java_op("jeandle.layout_helper", {klass});
}

llvm::Value* JeandleAbstractInterpreter::compute_array_element_address(BasicType basic_type, llvm::Type* type) {
  llvm::Value* index = _jvm->ipop();
  llvm::Value* array_oop = _jvm->apop();

  llvm::Value* array_base_offset = _ir_builder.getInt32(arrayOopDesc::base_offset_in_bytes(basic_type));
  llvm::Value* array_base = _ir_builder.CreateInBoundsPtrAdd(array_oop, array_base_offset, "array_element_base");
  llvm::Value* element_address = _ir_builder.CreateInBoundsGEP(type, array_base, index, "array_element_address");
  return element_address;
}

llvm::Value* JeandleAbstractInterpreter::do_array_load_inner(BasicType basic_type, llvm::Type* load_type) {
  llvm::Value* element_address = compute_array_element_address(basic_type, load_type);
  llvm::LoadInst* load_inst = _ir_builder.CreateLoad(load_type, element_address);
  load_inst->setAtomic(llvm::AtomicOrdering::Unordered);
  load_inst->setMetadata(llvm::LLVMContext::MD_noundef, llvm::MDNode::get(*_context, {}));
  load_inst->setMetadata("jeandle.array.access", llvm::MDNode::get(*_context,
      llvm::ConstantAsMetadata::get(_ir_builder.getInt32(_bytecodes.cur_bci()))));
  return load_inst;
}

void JeandleAbstractInterpreter::do_array_load(BasicType basic_type) {
  // Operand Stack: ..., arrayref, index ->
  //                     |
  //                     depth = 1
  //
  llvm::Value* index = _jvm->raw_peek(0).value();
  llvm::Value* array_ref = _jvm->raw_peek(1).value();

  // TODO: C2 checks if the array klass and element klass are loaded; if not,
  // it inserts an uncommon_trap, which seems to be for some special corner case.
  // We can't get array klass because of the lack of a mechanism like GVN.
  array_access_check(array_ref, index);

  switch (basic_type) {
    case T_INT: {
      llvm::Value* load_value = do_array_load_inner(T_INT, llvm::Type::getInt32Ty(*_context));
      _jvm->ipush(load_value);
      break;
    }
    case T_LONG: {
      llvm::Value* load_value = do_array_load_inner(T_LONG, llvm::Type::getInt64Ty(*_context));
      _jvm->lpush(load_value);
      break;
    }
    case T_FLOAT: {
      llvm::Value* load_value = do_array_load_inner(T_FLOAT, llvm::Type::getFloatTy(*_context));
      _jvm->fpush(load_value);
      break;
    }
    case T_DOUBLE: {
      llvm::Value* load_value = do_array_load_inner(T_DOUBLE, llvm::Type::getDoubleTy(*_context));
      _jvm->dpush(load_value);
      break;
    }
    case T_OBJECT: {
      llvm::Type* load_type = UseCompressedOops
          ? llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::NarrowOopAddrSpace)
          : llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
      llvm::Value* load_value = do_array_load_inner(T_OBJECT, load_type);

      // Element type metadata is attached on the LLVM side by RecoverTypeInfo,
      // which can use context-sensitive type information of the array.

      if (UseCompressedOops) {
        llvm::Type* oop_type = JeandleType::java2llvm(T_OBJECT, *_context);
        load_value = llvm::jeandle::createOopCast(_ir_builder, load_value, oop_type);
      }

      _jvm->apush(load_value);
      break;
    }
    case T_BYTE: {
      llvm::Value* load_value = do_array_load_inner(T_BYTE, llvm::Type::getInt8Ty(*_context));
      _jvm->ipush(_ir_builder.CreateSExt(load_value, JeandleType::java2llvm(BasicType::T_BYTE, *_context)));
      break;
    }
    case T_CHAR: {
      llvm::Value* load_value = do_array_load_inner(T_CHAR, llvm::Type::getInt16Ty(*_context));
      _jvm->ipush(_ir_builder.CreateZExt(load_value, JeandleType::java2llvm(BasicType::T_CHAR, *_context)));
      break;
    }
    case T_SHORT: {
      llvm::Value* load_value = do_array_load_inner(T_SHORT, llvm::Type::getInt16Ty(*_context));
      _jvm->ipush(_ir_builder.CreateSExt(load_value, JeandleType::java2llvm(BasicType::T_SHORT, *_context)));
      break;
    }
    default: ShouldNotReachHere();
  }
}

void JeandleAbstractInterpreter::do_array_store_inner(BasicType basic_type, llvm::Type* store_type, llvm::Value* value) {
  llvm::Value* element_address = compute_array_element_address(basic_type, store_type);
  llvm::StoreInst* store_inst = _ir_builder.CreateStore(value, element_address);
  store_inst->setAtomic(llvm::AtomicOrdering::Unordered);
  store_inst->setMetadata("jeandle.array.access", llvm::MDNode::get(*_context,
      llvm::ConstantAsMetadata::get(_ir_builder.getInt32(_bytecodes.cur_bci()))));
}

void JeandleAbstractInterpreter::do_array_store(BasicType basic_type) {
  // Operand Stack: ..., arrayref, index, value ->
  //                     |
  //                     depth = sizeof(value) + 1
  //
  size_t value_depth = (is_double_word_type(basic_type) ? 2 : 1);
  llvm::Value* index = _jvm->raw_peek(value_depth).value();
  llvm::Value* array_ref = _jvm->raw_peek(value_depth + 1).value();

  // TODO: C2 checks if the array klass and element klass are loaded; if not,
  // it inserts an uncommon_trap, which seems to be for some special corner case.
  // We can't get array klass because of the lack of a mechanism like GVN.
  array_access_check(array_ref, index);

  if (basic_type == T_OBJECT) {
    array_store_check(_jvm->raw_peek().value(), array_ref);
  }

  llvm::Value* value = nullptr;
  switch (basic_type) {
    case T_INT: {
      value = _jvm->ipop();
      do_array_store_inner(T_INT, llvm::Type::getInt32Ty(*_context), value);
      break;
    }
    case T_LONG: {
      value = _jvm->lpop();
      do_array_store_inner(T_LONG, llvm::Type::getInt64Ty(*_context), value);
      break;
    }
    case T_FLOAT: {
      value = _jvm->fpop();
      do_array_store_inner(T_FLOAT, llvm::Type::getFloatTy(*_context), value);
      break;
    }
    case T_DOUBLE: {
      value = _jvm->dpop();
      do_array_store_inner(T_DOUBLE, llvm::Type::getDoubleTy(*_context), value);
      break;
    }
    case T_OBJECT: {
      value = _jvm->apop();
      llvm::Type* store_type = llvm::PointerType::get(*_context, UseCompressedOops
          ? llvm::jeandle::AddrSpace::NarrowOopAddrSpace
          : llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
      if (UseCompressedOops) {
        value = llvm::jeandle::createOopCast(_ir_builder, value, store_type);
      }
      do_array_store_inner(T_OBJECT, store_type, value);
      break;
    }
    case T_BYTE: {
      value = _ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt8Ty(*_context));
      do_array_store_inner(T_BYTE, llvm::Type::getInt8Ty(*_context), value);
      break;
    }
    case T_CHAR: {
      value = _ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt16Ty(*_context));
      do_array_store_inner(T_CHAR, llvm::Type::getInt16Ty(*_context), value);
      break;
    }
    case T_SHORT: {
      value = _ir_builder.CreateTrunc(_jvm->ipop(), llvm::Type::getInt16Ty(*_context));
      do_array_store_inner(T_SHORT, llvm::Type::getInt16Ty(*_context), value);
      break;
    }
    default: ShouldNotReachHere();
  }
}

void JeandleAbstractInterpreter::array_store_check(llvm::Value* value, llvm::Value* array_ref) {
  assert(value != nullptr, "value should not be null");
  assert(value->getType() == JeandleType::java2llvm(T_OBJECT, *_context), "non-object types do not require array store type checking");

  llvm::CallInst* call = call_java_op("jeandle.array_store_check", {value, array_ref});

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* array_store_check_pass = llvm::BasicBlock::Create(*_context,
                                                                      "bci_" + std::to_string(cur_bci) + "_array_store_check_pass",
                                                                      _llvm_func);
  llvm::BasicBlock* array_store_check_fail = llvm::BasicBlock::Create(*_context,
                                                                      "bci_" + std::to_string(cur_bci) + "_array_store_check_fail",
                                                                      _llvm_func);

  _ir_builder.CreateCondBr(call, array_store_check_pass, array_store_check_fail);

  builtin_throw(Deoptimization::Reason_array_check, array_store_check_fail);

  _ir_builder.SetInsertPoint(array_store_check_pass);
  _block->set_tail_llvm_block(array_store_check_pass);
}

void JeandleAbstractInterpreter::do_new() {
  bool will_link;
  ciInstanceKlass* klass = _bytecodes.get_klass(will_link)->as_instance_klass();

  // The deoptimizer resolves the class in the allocating method's constant pool.
  if (!will_link || _bytecodes.is_unresolved_klass()) {
    uncommon_trap(_bytecodes.get_klass_index());
    _block->set(JeandleBasicBlock::always_uncommon_trap);
    return;
  }
  if (klass->is_abstract() || klass->is_interface() || klass->name() == ciSymbols::java_lang_Class()) {
    uncommon_trap(Deoptimization::Reason_unhandled,
                  Deoptimization::Action_none);
    _block->set(JeandleBasicBlock::always_uncommon_trap);
    return;
  }

  if (_compiled_code.needs_clinit_barrier(klass, _method)) {
    clinit_barrier(klass, _method);
    if (_block->is_set(JeandleBasicBlock::always_uncommon_trap)) {
      return;
    }
  }

  jint layout_helper = klass->layout_helper();
  assert(Klass::layout_helper_is_instance(layout_helper), "Unexpected klass");

  Klass* klass_enc = (Klass*)(klass->constant_encoding());
  llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* klass_addr = _ir_builder.getInt64((int64_t)klass_enc);
  llvm::Value* klass_ptr = _ir_builder.CreateIntToPtr(klass_addr, klass_type);

  llvm::InvokeInst* new_inst;
  if (Klass::layout_helper_needs_slow_path(layout_helper)) {
    // Must go slow path: class has finalizer, is abstract, too large, etc.
    llvm::Value* current_thread = call_java_op("jeandle.current_thread", {});
    new_inst = create_call_ex(JeandleRuntimeRoutine::new_instance_callee(_module),
                              {klass_ptr, current_thread},
                              llvm::CallingConv::Hotspot_JIT,
                              {create_current_deopt_bundle()});
  } else {
    llvm::Value* size_in_bytes = _ir_builder.getInt32(Klass::layout_helper_size_in_bytes(layout_helper));
    new_inst = call_java_op_ex("jeandle.new_instance",
                              {klass_ptr, size_in_bytes, _ir_builder.getFalse()},
                              {create_current_deopt_bundle()});
  }
  RETURN_VOID_ON_JEANDLE_ERROR();

  attach_allocation_result_attrs(new_inst);

  // new always produces an exact type.
  new_inst->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlass,
      std::to_string((uintptr_t)klass_enc)));
  new_inst->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlassExact));

  _jvm->apush(new_inst);
}

JeandleAbstractInterpreter::DispatchedDest JeandleAbstractInterpreter::dispatch_exception_for_invoke(bool deoptimize_on_exception) {
  int cur_bci = _bytecodes.cur_bci();

  DispatchedDest dispatched;

  // Create the unwind dest block.
  llvm::BasicBlock* unwind_dest = llvm::BasicBlock::Create(*_context,
                                                           "bci_" + std::to_string(cur_bci) + "_unwind_dest",
                                                           _llvm_func);
  dispatched._unwind_dest = unwind_dest;

  auto saved_insert_block = _ir_builder.GetInsertBlock();
  auto saved_insert_point = _ir_builder.GetInsertPoint();
  _ir_builder.SetInsertPoint(unwind_dest);

  // Create a landingpad instruction to indicate this is an unwind entry. But we never use the result from it.
  // Create our landingpad result type
  llvm::Type* landingpad_result_type = llvm::Type::getInt64Ty(*_context); // The landingpad type will be rewrite to token type by RS4GC to support statepoint.
  llvm::LandingPadInst* landingpad = _ir_builder.CreateLandingPad(landingpad_result_type,
                                                                  0 /* NumClauses */);
  // This landingpad should always be entered during exception handling.
  landingpad->setCleanup(true);

  // Every landingpad consumes the exception root installed by the runtime
  // handler, including allocation failures that reexecute in the interpreter.
  llvm::Type* oop_type = JeandleType::java2llvm(BasicType::T_OBJECT, *_context);
  llvm::Value* exception_oop_addr = _ir_builder.CreateIntToPtr(
      _ir_builder.getInt64((uint64_t)JavaThread::exception_oop_offset()),
      llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::TLSAddrSpace));
  llvm::LoadInst* exception_oop = _ir_builder.CreateLoad(
      oop_type, exception_oop_addr, true /* is_volatile */);
  attach_non_null_load_metadata(exception_oop);
  _ir_builder.CreateStore(
      llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(oop_type)),
      exception_oop_addr, true /* is_volatile */);

  if (deoptimize_on_exception) {
    // Match GraphKit::make_slow_call_ex(..., deoptimize=true): an allocation
    // exception must not be merged into the caller's exception state.  The
    // invoke's deopt bundle was built before any intrinsic operands were
    // consumed, so the interpreter can reexecute the original bytecode. The
    // exception is deliberately discarded: Unpack_uncommon_trap resumes at
    // that bytecode and does not deliver the exception in TLS. As in C2, a
    // repeated allocation failure is thrown by the interpreter; if allocation
    // succeeds on retry, execution continues normally. Do not write it back
    // as a pending exception when entering the uncommon-trap runtime.
    assert(_should_reexecute, "must reexecute after discarding an exception");
    uncommon_trap(Deoptimization::Reason_unhandled,
                  Deoptimization::Action_none);
  } else {
    dispatch_exception_to_handler(exception_oop, landingpad);
  }
  RETURN_ON_JEANDLE_ERROR(dispatched);

  // Recover insert point.
  _ir_builder.SetInsertPoint(saved_insert_block, saved_insert_point);

  // Get the normal dest block.
  llvm::BasicBlock* normal_dest = llvm::BasicBlock::Create(*_context,
                                                           "bci_" + std::to_string(cur_bci) + "_normal_dest",
                                                           _llvm_func);
  dispatched._normal_dest = normal_dest;

  return dispatched;
}

void JeandleAbstractInterpreter::dispatch_exception_to_handler(llvm::Value* exception_oop, llvm::LandingPadInst* landingpad) {
  llvm::Value* exception_klass = nullptr;
  llvm::Value* current_thread = nullptr;
  llvm::Value* current_method_ptr = nullptr;

  int cur_bci = _bytecodes.cur_bci();

  // traverse exception handler table
  for (ciExceptionHandlerStream handlers(_method, cur_bci); !handlers.is_done(); handlers.next()) {
    ciExceptionHandler* handler = handlers.handler();
    if (handler->is_rethrow()) {
      // unlock before the exception is rethrown out of the synchronized method
      if (_method && _method->is_synchronized()) {
        shared_unlock(_sync_lock);
      }
      throw_exception(exception_oop, landingpad);
      return;
    }
    int handler_bci = handler->handler_bci();
    JeandleBasicBlock* handler_block = block_at(handler_bci);
    assert(handler_block != nullptr, "invalid handler block");

    // catch_all
    if (handler->is_catch_all()) {
      if (handler_bci <= cur_bci) {
        add_safepoint_poll();
      }
      bool merged = handler_block->merge_VM_state_from(_jvm->copy_for_exception_handler(exception_oop),
                                                       _ir_builder.GetInsertBlock(),
                                                       _method, is_osr());
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to update handler's VM state");
      if (!handler_block->is_set(JeandleBasicBlock::is_compiled)) {
        add_to_work_list(handler_block);
      }
      _ir_builder.CreateBr(handler_block->header_llvm_block());
      return;
    }

    // dispatch
    ciKlass* klass = handler->catch_klass();
    llvm::Value* match = nullptr;
    bool needs_explicit_poll = false;
    if (klass != nullptr && klass->is_loaded()) {
      Klass* super_klass = (Klass*)(klass->constant_encoding());
      llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
      llvm::Value* super_klass_addr = _ir_builder.getInt64((intptr_t)super_klass);
      llvm::Value* super_klass_ptr = _ir_builder.CreateIntToPtr(super_klass_addr, klass_type);

      // instanceof distinguish
      match = call_java_op("jeandle.instanceof", {super_klass_ptr, exception_oop});
      needs_explicit_poll = (handler_bci <= cur_bci);
    } else {
      if (exception_klass == nullptr) {
        exception_klass = call_java_op("jeandle.load_klass", {exception_oop});
        current_thread = call_java_op("jeandle.current_thread", {});
        Method* current_method = (Method*)(_method->constant_encoding());
        llvm::PointerType* method_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
        llvm::Value* current_method_addr = _ir_builder.getInt64((intptr_t)current_method);
        current_method_ptr = _ir_builder.CreateIntToPtr(current_method_addr, method_type);
      }

      _bytecodes.force_bci(handler_bci);
      match = create_call_ex(JeandleRuntimeRoutine::instanceof_unloaded_or_null_callee(_module),
                            {current_method_ptr, _ir_builder.getInt32(handler->catch_klass_index()), exception_klass, current_thread},
                            llvm::CallingConv::Hotspot_JIT);
      _bytecodes.force_bci(cur_bci);
      RETURN_VOID_ON_JEANDLE_ERROR();
    }
    // if match, the right handler is found, else try the next
    llvm::BasicBlock* match_dest = handler_block->header_llvm_block();
    llvm::BasicBlock* next_dest = llvm::BasicBlock::Create(*_context,
                                                           "bci_" + std::to_string(cur_bci) + "_exception_dispatch_to_bci_" + std::to_string(handler_block->start_bci()),
                                                           _llvm_func);

    llvm::Value* cond = _ir_builder.CreateICmpEQ(match, _ir_builder.getInt32(1));
    if (needs_explicit_poll) {
      llvm::BasicBlock* match_poll = llvm::BasicBlock::Create(*_context, "bci_" + std::to_string(cur_bci) + "_exception_handler_safepoint", _llvm_func);
      _ir_builder.CreateCondBr(cond, match_poll, next_dest);
      _ir_builder.SetInsertPoint(match_poll);
      add_safepoint_poll();

      bool merged = handler_block->merge_VM_state_from(_jvm->copy_for_exception_handler(exception_oop),
                                                     _ir_builder.GetInsertBlock(),
                                                     _method, is_osr());
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to update handler's VM state");
      if (!handler_block->is_set(JeandleBasicBlock::is_compiled)) {
        add_to_work_list(handler_block);
      }
      _ir_builder.CreateBr(match_dest);
    } else {
      bool merged = handler_block->merge_VM_state_from(_jvm->copy_for_exception_handler(exception_oop),
                                                     _ir_builder.GetInsertBlock(),
                                                     _method, is_osr());
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(merged, "failed to update handler's VM state");
      if (!handler_block->is_set(JeandleBasicBlock::is_compiled)) {
        add_to_work_list(handler_block);
      }
      _ir_builder.CreateCondBr(cond, match_dest, next_dest);
    }
    _ir_builder.SetInsertPoint(next_dest);
  }

  // At least one handler is found.
  ShouldNotReachHere();
}

void JeandleAbstractInterpreter::throw_exception(llvm::Value* exception_oop, llvm::LandingPadInst* landingpad) {
  if (_parse_context.is_inlinee()) {
    llvm::Value* exception_oop_addr = _ir_builder.CreateIntToPtr(
        _ir_builder.getInt64((uint64_t)JavaThread::exception_oop_offset()),
        llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::TLSAddrSpace));
    _ir_builder.CreateStore(exception_oop, exception_oop_addr, true /* is_volatile */);

    if (landingpad == nullptr) {
      // For the unwind of athrow bytecode, resume passes a dummy value solely
      // to signal that an exception occurred here. During inlining, this resume
      // will be replaced with a branch to the caller's landing pad. Since all
      // exception data is stored in and loaded from TLS (exception_oop), the
      // dummy resume value is never consumed and causes no issues.
      llvm::Type* landingpad_result_type = llvm::Type::getInt64Ty(*_context);
      llvm::Value* dummy = llvm::ConstantInt::get(landingpad_result_type, 0);
      _ir_builder.CreateResume(dummy);
    } else {
      _ir_builder.CreateResume(landingpad);
    }

    return;
  }

  // Call install_exceptional_return.
  llvm::CallInst* current_thread = call_java_op("jeandle.current_thread", {});
  llvm::CallInst* call_inst = create_call(JeandleRuntimeRoutine::install_exceptional_return_callee(_module),
                                          {exception_oop, current_thread}, llvm::CallingConv::Hotspot_JIT);

  // Return
  llvm::Type* ret_type = _llvm_func->getReturnType();
  if (ret_type->isVoidTy()) {
    _ir_builder.CreateRetVoid();
  } else if (ret_type->isIntegerTy()) {
    _ir_builder.CreateRet(llvm::ConstantInt::get(ret_type, 0));
  } else if (ret_type->isFloatTy() || ret_type->isDoubleTy()) {
    _ir_builder.CreateRet(llvm::ConstantFP::get(ret_type, 0.0));
  } else if (ret_type->isPointerTy()) {
    _ir_builder.CreateRet(llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(ret_type)));
  } else {
    ShouldNotReachHere();
  }
}

void JeandleAbstractInterpreter::uncommon_trap_if_should_post_on_exceptions(Deoptimization::DeoptReason reason) {
  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* should_post_block = llvm::BasicBlock::Create(*_context,
                                                                 "bci_" + std::to_string(cur_bci) + "_should_post_on_exceptions",
                                                                 _llvm_func);
  llvm::BasicBlock* fallthrough_block = llvm::BasicBlock::Create(*_context,
                                                                 "bci_" + std::to_string(cur_bci) + "_no_exception_post",
                                                                 _llvm_func);

  llvm::Value* should_post_flag_addr = _ir_builder.CreateIntToPtr(_ir_builder.getInt64((uint64_t)in_bytes(JavaThread::should_post_on_exceptions_flag_offset())),
                                                               llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::TLSAddrSpace));
  llvm::Value* should_post_flag = _ir_builder.CreateLoad(_ir_builder.getInt32Ty(), should_post_flag_addr, true /* is_volatile */);

  llvm::Value* should_post = _ir_builder.CreateICmpNE(should_post_flag, _ir_builder.getInt32(0));
  _ir_builder.CreateCondBr(should_post, should_post_block, fallthrough_block);

  uncommon_trap(reason, Deoptimization::Action_none, should_post_block);

  _ir_builder.SetInsertPoint(fallthrough_block);
  _block->set_tail_llvm_block(fallthrough_block);
}

bool JeandleAbstractInterpreter::has_exception_handler() {
  // TODO: When inline is implemented, the caller chain should also be traversed
  // to check whether any caller has exception handlers,
  // similar to C2 GraphKit::has_ex_handler().

  return _method->has_exception_handlers();
}

// This is a logical copy of GraphKit::builtin_throw
// TODO: may need to adjust it for Jeandle's features.
bool JeandleAbstractInterpreter::builtin_throw_is_hot(Deoptimization::DeoptReason reason) {
  bool treat_throw_as_hot = false;
  int cur_bci = _bytecodes.cur_bci();

  if (ProfileTraps) {
    // If we have already hit too many traps at this exact method and bci for this reason,
    // we should treat it as a hot throw.
    if (too_many_traps(_method, cur_bci, reason)) {
      treat_throw_as_hot = true;
    }

    // Alternatively, if there's a history of traps for this reason, and there is a local
    // exception handler that can catch it, we also treat it as hot.
    if (trap_count(reason) != 0 &&
        _method->method_data()->trap_count(reason) != 0 &&
        has_exception_handler()) {
      treat_throw_as_hot = true;
    }
  }

  return treat_throw_as_hot;
}

void JeandleAbstractInterpreter::create_check_branch(
    llvm::Value* ok, llvm::BasicBlock* pass, llvm::BasicBlock* fail,
    Deoptimization::DeoptReason reason, bool hot, bool allow_widen) {
  assert(reason == Deoptimization::Reason_null_check || reason == Deoptimization::Reason_range_check,
         "only null and bounds checks can be widened");
  // After a predicate trap in the compilation or the current method,
  // widening requires explicit permission at a recoverable loop entry.
  bool legacy = trap_count(Deoptimization::Reason_predicate) == 0 &&
                _method->method_data()->trap_count(Deoptimization::Reason_predicate) == 0;
  bool widen = ProfileTraps && UseInterpreter && !hot && allow_widen &&
               (legacy || has_loop_check_permission(_bytecodes.cur_bci()));
  llvm::Value* condition = ok;
  if (widen) {
    llvm::Function* wc = llvm::Intrinsic::getOrInsertDeclaration(
        &_module, llvm::Intrinsic::experimental_widenable_condition);
    condition = _ir_builder.CreateAnd(ok, _ir_builder.CreateCall(wc), "check.widenable");
  }
  llvm::BranchInst* branch = _ir_builder.CreateCondBr(condition, pass, fail);
  if (auto* cmp = llvm::dyn_cast<llvm::ICmpInst>(ok)) {
    const char* kind = reason == Deoptimization::Reason_range_check
        ? llvm::jeandle::Metadata::RangeCheck : llvm::jeandle::Metadata::NullCheck;
    auto* origin = llvm::MDNode::get(*_context, llvm::ConstantAsMetadata::get(_ir_builder.getInt32(_bytecodes.cur_bci())));
    cmp->setMetadata(kind, origin);
    branch->setMetadata(kind, origin);
  }
  llvm::MDBuilder md_builder(*_context);
  if (!hot) {
    branch->setMetadata(llvm::LLVMContext::MD_prof, md_builder.createBranchWeights(1048575, 1));
  }
  if (ImplicitNullChecks && !widen && reason == Deoptimization::Reason_null_check && ProfileTraps && UseInterpreter && !hot) {
    branch->setMetadata(llvm::LLVMContext::MD_make_implicit, llvm::MDNode::get(*_context, {}));
  }
  builtin_throw(reason, fail, hot, widen ? ok : nullptr);
}

void JeandleAbstractInterpreter::builtin_throw(Deoptimization::DeoptReason reason, llvm::BasicBlock* insert_block,
                                               bool treat_throw_as_hot, llvm::Value* original_check) {
  int cur_bci = _bytecodes.cur_bci();
  // If this throw happens frequently, an uncommon trap might cause
  // a performance pothole.  If there is a local exception handler,
  // and if this particular bytecode appears to be deoptimizing often,
  // let us handle the throw inline, with a preconstructed instance.
  if (treat_throw_as_hot && _method->can_omit_stack_trace()) {
    ciEnv* env = CURRENT_ENV;
    ciInstance* ex_obj = nullptr;

    switch (reason) {
      case Deoptimization::Reason_null_check:
        ex_obj = env->NullPointerException_instance();
        break;
      case Deoptimization::Reason_div0_check:
        ex_obj = env->ArithmeticException_instance();
        break;
      case Deoptimization::Reason_range_check:
        ex_obj = env->ArrayIndexOutOfBoundsException_instance();
        break;
      case Deoptimization::Reason_class_check:
        ex_obj = env->ClassCastException_instance();
        break;
      case Deoptimization::Reason_array_check:
        ex_obj = env->ArrayStoreException_instance();
        break;
      default:
        break;
    }

    if (ex_obj != nullptr) {
      auto saved_insert_block = _ir_builder.GetInsertBlock();
      auto saved_insert_point = _ir_builder.GetInsertPoint();

      if (insert_block != nullptr) {
        _ir_builder.SetInsertPoint(insert_block);
      }
      if (env->jvmti_can_post_on_exceptions()) {
        // Check whether exception events must be posted; if so, take an uncommon trap.
        uncommon_trap_if_should_post_on_exceptions(reason);
      }

      llvm::Value* value = load_oop_constant(ex_obj);

      int offset = java_lang_Throwable::get_detailMessage_offset();
      llvm::Value* exception_oop_field_addr = compute_instance_field_address(value, offset);

      BasicType oop_field_type = UseCompressedOops ? T_NARROWOOP : T_OBJECT;
      llvm::Value* null_oop = llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(JeandleType::java2llvm(oop_field_type, *_context)));
      llvm::StoreInst* store_inst = _ir_builder.CreateStore(null_oop, exception_oop_field_addr, true /* is_volatile */);

      store_inst->setAtomic(llvm::AtomicOrdering::Unordered);
      dispatch_exception_to_handler(value);

      if (insert_block != nullptr) {
        // Recover insert point.
        _ir_builder.SetInsertPoint(saved_insert_block, saved_insert_point);
      }
      return;
    }
  }
  // Slow path: Bail to interpreter
  ciMethod* m = Deoptimization::reason_is_speculate(reason) ? JeandleCompilation::current()->method() : nullptr;
  Deoptimization::DeoptAction action = Deoptimization::Action_maybe_recompile;
  // Keep the code when further recompilation is unlikely to help this hot throw.
  if (treat_throw_as_hot && (_method->method_data()->trap_recompiled_at(cur_bci, m) || too_many_traps(reason))) {
    action = Deoptimization::Action_none;
  }

  uncommon_trap(reason, action, insert_block, original_check);
}

void JeandleAbstractInterpreter::newarray(int element_type) {
  // Get array type from bytecode
  ciTypeArrayKlass* ci_array_klass = ciTypeArrayKlass::make(static_cast<BasicType>(element_type));
  Klass* array_klass = (Klass*)(ci_array_klass->constant_encoding());
  do_unified_newarray(array_klass);
}

void JeandleAbstractInterpreter::anewarray(int klass_index) {
  // Get the element class from the constant pool index
  bool will_link;
  ciKlass* element_klass = _bytecodes.get_klass(will_link);

  if (!will_link) {
    uncommon_trap(Deoptimization::Reason_unloaded,
                  Deoptimization::Action_reinterpret);
    _block->set(JeandleBasicBlock::always_uncommon_trap);
    return;
  }

  ciObjArrayKlass* array_klass = ciObjArrayKlass::make(element_klass);
  if (array_klass->is_loaded()) {
    // Convert ciKlass to runtime Klass pointer
    Klass* klass = (Klass*)(array_klass->constant_encoding());
    do_unified_newarray(klass);
  } else {
    // TODO: To keep consistent with C2, but no suitable test case for now.
    // uncommon_trap(Deoptimization::Reason_unloaded,
    //               Deoptimization::Action_reinterpret);
    // _block->set(JeandleBasicBlock::always_uncommon_trap);
    // return;
    Unimplemented();
  }
}

// size_in_bytes = align((length << log2_element_size) + base_offset, MinObjAlignmentInBytes).
// log2_element_size and base_offset are i32 constants on the bytecode path (array klass known
// at IR build time) and runtime values decoded from Klass::layout_helper on the reflection
// path; the arithmetic is identical and LLVM folds the constant case. Mirrors C2's
// GraphKit::new_array size computation.
llvm::Value* JeandleAbstractInterpreter::emit_array_size_in_bytes(llvm::Value* length,
                                                                  llvm::Value* log2_element_size,
                                                                  llvm::Value* header_size,
                                                                  jint round_mask) {
  llvm::Value* body_bytes = _ir_builder.CreateShl(length, log2_element_size,
                                                   "new_array.body_bytes");
  llvm::Value* with_header = _ir_builder.CreateAdd(body_bytes, header_size);
  if (round_mask == 0) {
    return with_header;
  }
  llvm::Value* with_align_pad = _ir_builder.CreateAdd(
      with_header, _ir_builder.getInt32(round_mask));
  return _ir_builder.CreateAnd(with_align_pad,
                               _ir_builder.getInt32(~round_mask));
}

llvm::Value* JeandleAbstractInterpreter::emit_array_length(llvm::Value* array_oop) {
  return call_java_op("jeandle.arraylength", {array_oop});
}

llvm::InvokeInst* JeandleAbstractInterpreter::new_instance(
    llvm::Value* klass, llvm::Value* extra_slow_test,
    llvm::Value** return_size_val, bool deoptimize_on_exception) {
  jint layout_con = Klass::_lh_neutral_value;
  llvm::Value* layout_val = get_layout_helper(klass, layout_con);
  bool layout_is_con = layout_val == nullptr;

  // Match GraphKit::new_instance(): a missing extra test is the constant
  // false condition (C2's intcon(0)). LLVM's allocation JavaOp takes an i1,
  // so normalize an integer condition before using it below.
  if (extra_slow_test == nullptr) {
    extra_slow_test = _ir_builder.getInt1(false);
  }
  if (extra_slow_test->getType()->isIntegerTy(32)) {
    extra_slow_test = _ir_builder.CreateICmpNE(
        extra_slow_test, _ir_builder.getInt32(0),
        "new_instance.extra_needs_slow_path");
  }
  assert(extra_slow_test->getType()->isIntegerTy(1),
         "extra_slow_test must be i1 or i32");

  llvm::Value* initial_slow_test = nullptr;
  if (layout_is_con) {
    assert(!StressReflectiveCode,
           "stress mode does not use compile-time layout paths");
    bool must_go_slow = Klass::layout_helper_needs_slow_path(layout_con);
    initial_slow_test = must_go_slow ? _ir_builder.getInt1(true) : extra_slow_test;
  } else {
    llvm::Value* slow_path_bits = _ir_builder.CreateAnd(
        layout_val, _ir_builder.getInt32(Klass::_lh_instance_slow_path_bit),
        "new_instance.slow_path_bits");
    initial_slow_test = _ir_builder.CreateICmpNE(
        slow_path_bits, _ir_builder.getInt32(0),
        "new_instance.layout_needs_slow_path");
    auto* extra_slow_const = llvm::dyn_cast<llvm::ConstantInt>(extra_slow_test);
    if (!(extra_slow_const && extra_slow_const->isZero())) {
      initial_slow_test = _ir_builder.CreateOr(initial_slow_test, extra_slow_test, "new_instance.needs_slow_path");
    }
  }

  // The JavaOp allocation ABI and the layout-helper size are both i32 here.
  // Instance layout helpers are jint values and the slow-path bit routes
  // oversized classes away from the TLAB fast path.
  llvm::Value* size = nullptr;
  if (layout_is_con) {
    size = _ir_builder.getInt32(
        Klass::layout_helper_size_in_bytes(layout_con));
  } else {
    // Clear the low bits to extract layout_helper_size_in_bytes:
    assert((int)Klass::_lh_instance_slow_path_bit < BytesPerLong,
           "clear bit");
    llvm::Value* mask = _ir_builder.getInt32(
        ~(jint)right_n_bits(LogBytesPerLong));
    size = _ir_builder.CreateAnd(layout_val, mask, "new_instance.size");
  }
  if (return_size_val != nullptr) {
    *return_size_val = size;
  }

  return call_java_op_ex(
      "jeandle.new_instance",
      {klass, size, initial_slow_test},
      {create_current_deopt_bundle()}, deoptimize_on_exception);
}


//-------------------------------new_array-------------------------------------
llvm::InvokeInst* JeandleAbstractInterpreter::emit_jeandle_newarray(
    llvm::Value* array_klass, llvm::Value* length,
    llvm::Value** return_size_val, bool deoptimize_on_exception,
    bool uninitialized, bool defer_initialization_membar) {
  assert(!defer_initialization_membar || uninitialized,
         "deferred array publication requires uninitialized allocation");
  jint layout_con = Klass::_lh_neutral_value;
  llvm::Value* layout_val = get_layout_helper(array_klass, layout_con);
  bool layout_is_con = layout_val == nullptr;

  // Callers establish that array_klass is an array klass. An unknown layout
  // is not evidence for an Object[] layout: clone may supply a primitive
  // array klass, including one only discovered by LLVM's later type analysis.
  // Keep the dynamic size/header/limit recipe below instead of speculating
  // and deoptimizing on a layout mismatch. ConstantFieldFolding can specialize
  // these operands later without reconstructing an allocation CFG. Always
  // pass the original array_klass to new_array, even for a constant layout.

  int round_mask = MinObjAlignmentInBytes - 1;
  llvm::Value* header_size = nullptr;
  llvm::Value* log2_element_size = nullptr;
  if (layout_is_con) {
    int hsize = Klass::layout_helper_header_size(layout_con);
    int eshift = Klass::layout_helper_log2_element_size(layout_con);
    if ((round_mask & ~right_n_bits(eshift)) == 0) {
      round_mask = 0;
    }
    assert((hsize & right_n_bits(eshift)) == 0,
           "hsize is pre-rounded");
    header_size = _ir_builder.getInt32(hsize);
    log2_element_size = _ir_builder.getInt32(eshift);
  } else {
    header_size = _ir_builder.CreateAnd(
        _ir_builder.CreateLShr(
            layout_val,
            _ir_builder.getInt32(Klass::_lh_header_size_shift)),
        _ir_builder.getInt32(Klass::_lh_header_size_mask),
        "new_array.header_size");
    log2_element_size = _ir_builder.CreateAnd(
        layout_val,
        _ir_builder.getInt32(Klass::_lh_log2_element_size_mask),
        "new_array.log2_element_size");
  }

  llvm::Value* elem_shift = nullptr;
  if (layout_is_con) {
    int eshift = Klass::layout_helper_log2_element_size(layout_con);
    if (eshift != 0) {
      elem_shift = _ir_builder.getInt32(eshift);
    }
  } else {
    assert(Klass::_lh_log2_element_size_shift == 0, "use shift in place");
    // Unlike C2's LShiftINode, LLVM does not implicitly mask the shift
    // amount.  Use the explicitly masked log2 value for the LLVM shift.
    elem_shift = log2_element_size;
  }

  // Match GraphKit::new_array(): calculate the unrounded copy size in the
  // native address width before exposing it to clone().  The allocation
  // JavaOp still receives the separate i32 size_in_bytes below.
  llvm::Value* lengthx = _ir_builder.CreateSExt(
      length, _ir_builder.getInt64Ty(), "new_array.length_x");
  llvm::Value* headerx = _ir_builder.CreateSExt(
      header_size, _ir_builder.getInt64Ty(), "new_array.header_x");

  llvm::Value* abody = lengthx;
  if (elem_shift != nullptr) {
    llvm::Value* elem_shift_x = _ir_builder.CreateZExt(
        elem_shift, _ir_builder.getInt64Ty(),
        "new_array.elem_shift_x");

    abody = _ir_builder.CreateShl(lengthx, elem_shift_x, "new_array.body_size_x");
  }

  llvm::Value* non_rounded_size = _ir_builder.CreateAdd(headerx, abody, "new_array.unrounded_size_x");
  if (return_size_val != nullptr) {
    *return_size_val = non_rounded_size;
  }

  llvm::Value* size_in_bytes = emit_array_size_in_bytes(
      length, log2_element_size, header_size, round_mask);

  // C2 scales FastAllocateSizeLimit by element width for an exact array
  // layout. With a dynamic layout the shift remains an SSA value; element
  // widths are bounded by LogBytesPerLong, so this preserves the same limit.
  llvm::Value* length_limit = _ir_builder.CreateShl(
      _ir_builder.getInt32((int)FastAllocateSizeLimit),
      _ir_builder.CreateSub(_ir_builder.getInt32(LogBytesPerLong),
                            log2_element_size),
      "new_array.length_limit");

  return call_java_op_ex(
      "jeandle.new_array",
      {array_klass, length, size_in_bytes, header_size, length_limit,
       _ir_builder.getInt1(uninitialized),
       _ir_builder.getInt1(defer_initialization_membar)},
      {create_current_deopt_bundle()}, deoptimize_on_exception);
}

void JeandleAbstractInterpreter::do_unified_newarray(Klass* array_klass) {
  llvm::Value* length = _jvm->ipop();
  llvm::PointerType* klass_type = llvm::PointerType::get(
      *_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* array_klass_ptr = _ir_builder.CreateIntToPtr(
      _ir_builder.getInt64((intptr_t)array_klass), klass_type);
  llvm::InvokeInst* result = emit_jeandle_newarray(array_klass_ptr, length);
  RETURN_VOID_ON_JEANDLE_ERROR();

  // newarray always produces an exact type.
  result->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlass,
      std::to_string((uintptr_t)array_klass)));
  result->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlassExact));

  _jvm->apush(result);
}

void JeandleAbstractInterpreter::multianewarray() {
  int ndimensions = _bytecodes.get_dimensions();

  bool will_link;
  ciArrayKlass* array_klass = _bytecodes.get_klass(will_link)->as_array_klass();

  if (!will_link) {
    uncommon_trap(Deoptimization::Reason_unloaded,
                  Deoptimization::Action_reinterpret);
    _block->set(JeandleBasicBlock::always_uncommon_trap);
    return;
  }

  // Note: Array classes are always initialized; no is_initialized check.

  if (ndimensions == 1) {
    // Use [a]newarray if only one dimension
    Klass* klass = (Klass*)(array_klass->constant_encoding());
    do_unified_newarray(klass);
    return;
  }

  llvm::FunctionCallee callee = [&]() -> llvm::FunctionCallee {
    switch (ndimensions) {
      case 1:  ShouldNotReachHere(); break;
      case 2:  return JeandleRuntimeRoutine::multianewarray2_callee(_module);
      case 3:  return JeandleRuntimeRoutine::multianewarray3_callee(_module);
      case 4:  return JeandleRuntimeRoutine::multianewarray4_callee(_module);
      case 5:  return JeandleRuntimeRoutine::multianewarray5_callee(_module);
      default: return JeandleRuntimeRoutine::multianewarrayN_callee(_module);
    }
  }();

  llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* array_klass_addr = _ir_builder.getInt64((intptr_t)(array_klass->constant_encoding()));
  llvm::Value* array_klass_ptr = _ir_builder.CreateIntToPtr(array_klass_addr, klass_type);

  llvm::SmallVector<llvm::Value*, 7> args;
  args.push_back(array_klass_ptr);

  if (ndimensions <= 5) {
    // Get the lengths from the stack (first dimension is on top)
    for (int index = 0; index < ndimensions; index++) {
      args.push_back(_jvm->ipop());
    }
    // Reverse the dimension arguments
    std::reverse(args.begin() + 1, args.end());
  } else {
    // Create a java array for dimension sizes
    Klass* int_array_klass = (Klass*)(ciTypeArrayKlass::make(T_INT)->constant_encoding());
    llvm::Value* dimensions_array_length = _ir_builder.getInt32(ndimensions);

    llvm::PointerType* klass_type = llvm::PointerType::get(
        *_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
    llvm::Value* int_array_klass_ptr = _ir_builder.CreateIntToPtr(
        _ir_builder.getInt64((intptr_t)int_array_klass), klass_type);
    llvm::InvokeInst* dimensions_array_oop = emit_jeandle_newarray(
        int_array_klass_ptr, dimensions_array_length);
    RETURN_VOID_ON_JEANDLE_ERROR();

    llvm::Value* array_base_offset = _ir_builder.CreateLoad(llvm::Type::getInt32Ty(*_context),
                                                            _module.getGlobalVariable("arrayOopDesc.base_offset_in_bytes.int", true));
    llvm::Value* array_base = _ir_builder.CreateInBoundsPtrAdd(dimensions_array_oop, array_base_offset,
                                                               "dimension_array_element_base");

    // Fill-in it with values
    for (int index = ndimensions - 1; index >= 0; index--) {
      // No need to do boundary_check here
      llvm::Value* index_value = _ir_builder.getInt32(index);
      llvm::Value* element_address = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt32Ty(*_context), array_base, index_value,
                                                                   "dimension_" + std::to_string(index) + "_array_element_address");
      llvm::StoreInst* store_inst = _ir_builder.CreateStore(_jvm->ipop(), element_address);
    }

    // Push the dimensions_array_oop
    args.push_back(dimensions_array_oop);
  }

  args.push_back(call_java_op("jeandle.current_thread", {}));

  llvm::InvokeInst* result = create_call_ex(callee, args, llvm::CallingConv::Hotspot_JIT,
                                          {create_current_deopt_bundle()});
  RETURN_VOID_ON_JEANDLE_ERROR();
  attach_allocation_result_attrs(result);
  result->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlass,
      std::to_string((uintptr_t)array_klass->constant_encoding())));
  result->addRetAttr(llvm::Attribute::get(*_context,
      llvm::jeandle::Attribute::JavaKlassExact));
  _jvm->apush(result);
}

void JeandleAbstractInterpreter::shared_lock(LockValue lock) {
  assert(lock.object().value() != nullptr, "sanity");
  assert(_block != nullptr, "sanity");

  if (lock.lock() == nullptr) {
    llvm::Value* basic_lock = nullptr;
    int monitor_nest_level = _jvm->locks_size();
    if (needs_new_basic_lock_slot(monitor_nest_level)) {
      // Allocate a BasicLock on stack.
      // Alloca insts should be in the entry block to be 'StaticAlloca'. Then they could be folded into prologue code.
      llvm::IRBuilder entry_block_ir_builder(_block_builder->entry_block()->header_llvm_block()->getTerminator());
      basic_lock = entry_block_ir_builder.CreateAlloca(_ir_builder.getIntPtrTy(_module.getDataLayout()),
                                                       llvm::jeandle::AddrSpace::CHeapAddrSpace, nullptr, "BasicLock");
      // Save the basic_lock for later reuse.
      add_basic_lock_slot(basic_lock);
      assert(basic_lock_slot_at(monitor_nest_level) == basic_lock, "unbalanced monitors");
    } else {
      basic_lock = basic_lock_slot_at(monitor_nest_level);
    }
    lock.set_lock(basic_lock);
  }

  _jvm->push_lock(lock);

  int cur_bci = _bytecodes.cur_bcp() == nullptr ? -1 : _bytecodes.cur_bci();

  // The monitor op is a single complete JavaOp whose body contains both the
  // fast path and the slow path (a call to SharedRuntime_complete_monitor_locking_C).
  // It is emitted lower-phase=1 (see templatemodule/template.ll), so
  // JavaOperationLower(0) — which runs before PEA — leaves this one opaque call
  // intact for PEA, which can then fold it atomically; the slow-path runtime
  // call inside the unexpanded body is invisible to PEA.
  if (DiagnoseSyncOnValueBasedClasses != 0) {
    // Off-by-default diagnostic: keep the value-based check and its own slow
    // path in user IR. PEA already materializes on jeandle.check_if_value_based,
    // so atomicity on this rare path is not expected; the value-based warning
    // is triggered by routing directly to the SharedRuntime slow routine.
    llvm::BasicBlock* monitorenter_slow_path = llvm::BasicBlock::Create(*_context, "bci_" + std::to_string(cur_bci) + "_monitorenter_slow_path", _llvm_func);
    llvm::BasicBlock* monitor_entered = llvm::BasicBlock::Create(*_context, "bci_" + std::to_string(cur_bci) + "_monitor_entered", _llvm_func);
    llvm::BasicBlock* not_value_based = llvm::BasicBlock::Create(*_context, "bci_" + std::to_string(cur_bci) + "_not_value_based", _llvm_func);
    llvm::CallInst* check = call_java_op("jeandle.check_if_value_based", {lock.object().value()});
    _ir_builder.CreateCondBr(check, monitorenter_slow_path, not_value_based);

    _ir_builder.SetInsertPoint(not_value_based);
    emit_monitorenter_java_op(lock);
    _ir_builder.CreateBr(monitor_entered);

    _ir_builder.SetInsertPoint(monitorenter_slow_path);
    llvm::FunctionCallee monitorenter_callee = JeandleRuntimeRoutine::SharedRuntime_complete_monitor_locking_C_callee(_module);
    llvm::CallInst* current_thread = call_java_op("jeandle.current_thread", {});
    llvm::CallInst* call_monitorenter = _ir_builder.CreateCall(monitorenter_callee, {lock.object().value(), lock.lock(), current_thread});
    call_monitorenter->setCallingConv(llvm::CallingConv::Hotspot_JIT);
    _ir_builder.CreateBr(monitor_entered);

    _ir_builder.SetInsertPoint(monitor_entered);
    _block->set_tail_llvm_block(monitor_entered);
  } else {
    // Common case: just the JavaOp. No cond_br, no slow-path block, no
    // current_thread fetch — all of that now lives inside the JavaOp body.
    emit_monitorenter_java_op(lock);
  }
}

void JeandleAbstractInterpreter::emit_monitorenter_java_op(LockValue lock) {
  if (LockingMode == LM_MONITOR) {
    call_java_op("jeandle.monitorenter_with_monitor_lock", {lock.object().value(), lock.lock()});
  } else if (LockingMode == LM_LEGACY) {
    call_java_op("jeandle.monitorenter_with_thin_lock", {lock.object().value(), lock.lock()});
  } else {
    assert(LockingMode == LM_LIGHTWEIGHT, "");
    call_java_op("jeandle.monitorenter_with_lightweight_lock", {lock.object().value(), lock.lock()});
  }
}

void JeandleAbstractInterpreter::shared_unlock(LockValue lock) {
  assert(!lock.is_null(), "sanity");

  // The monitor op is a single complete JavaOp whose body contains both the
  // fast path and the slow path (a call to SharedRuntime_complete_monitor_unlocking_C).
  // PEA sees only this one opaque call and can fold it atomically. No cond_br,
  // slow-path block, or current_thread fetch is emitted here.
  if (LockingMode == LM_MONITOR) {
    call_java_op("jeandle.monitorexit_with_monitor_lock", {lock.object().value(), lock.lock()});
  } else if (LockingMode == LM_LEGACY) {
    call_java_op("jeandle.monitorexit_with_thin_lock", {lock.object().value(), lock.lock()});
  } else {
    assert(LockingMode == LM_LIGHTWEIGHT, "");
    call_java_op("jeandle.monitorexit_with_lightweight_lock", {lock.object().value(), lock.lock()});
  }
}

void JeandleAbstractInterpreter::monitorenter() {
  JeandleCompilation::current()->set_has_monitors(true);
  null_check(_jvm->raw_peek().value());

  llvm::Value* obj = _jvm->apop();
  shared_lock(LockValue(BasicType::T_OBJECT, obj, nullptr));
}

void JeandleAbstractInterpreter::monitorexit() {
  JeandleCompilation::current()->set_has_monitors(true);
  llvm::Value* obj = _jvm->apop();

  LockValue lock = _jvm->pop_lock();
  assert(basic_lock_slot_at(_jvm->locks_size()) == lock.lock(), "unbalanced monitors");

  shared_unlock(lock);
}

void JeandleAbstractInterpreter::null_check(llvm::Value* obj, bool allow_widen) {
  assert(obj->getType()->isPointerTy() &&
         obj->getType()->getPointerAddressSpace() == llvm::jeandle::AddrSpace::JavaHeapAddrSpace,
         "only Java objects may receive implicit null check permission");

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* null_check_pass = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_null_check_pass",
                                                               _llvm_func);
  llvm::BasicBlock* null_check_fail = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_null_check_fail",
                                                               _llvm_func);
  llvm::Value* ok = _ir_builder.CreateIsNotNull(obj);
  create_check_branch(ok, null_check_pass, null_check_fail, Deoptimization::Reason_null_check,
                      builtin_throw_is_hot(Deoptimization::Reason_null_check), allow_widen);

  _ir_builder.SetInsertPoint(null_check_pass);
  _block->set_tail_llvm_block(null_check_pass);
}

void JeandleAbstractInterpreter::null_assert(llvm::Value* obj) {
  assert(obj->getType() == llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::JavaHeapAddrSpace), "must be a java object");

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* null_assert_pass = llvm::BasicBlock::Create(*_context,
                                                                 "bci_" + std::to_string(cur_bci) + "_null_assert_pass",
                                                                 _llvm_func);
  llvm::BasicBlock* null_assert_fail = llvm::BasicBlock::Create(*_context,
                                                                 "bci_" + std::to_string(cur_bci) + "_null_assert_fail",
                                                                 _llvm_func);
  llvm::Value* is_null = _ir_builder.CreateIsNull(obj);
  _ir_builder.CreateCondBr(is_null, null_assert_pass, null_assert_fail);

  // The type-flow path says the operand must be null, so only an unexpected
  // non-null value deoptimizes and makes this compilation not entrant.
  uncommon_trap(Deoptimization::Reason_null_assert,
                Deoptimization::Action_make_not_entrant,
                null_assert_fail);

  _ir_builder.SetInsertPoint(null_assert_pass);
  _block->set_tail_llvm_block(null_assert_pass);
}

void JeandleAbstractInterpreter::zero_check(llvm::Value* divisor) {
  llvm::Type* divisor_type = divisor->getType();
  assert(divisor_type == llvm::Type::getInt32Ty(*_context) ||
         divisor_type == llvm::Type::getInt64Ty(*_context), "should be non subword integral type");

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* zero_check_pass = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_zero_check_pass",
                                                               _llvm_func);
  llvm::BasicBlock* zero_check_fail = llvm::BasicBlock::Create(*_context,
                                                               "bci_" + std::to_string(cur_bci) + "_zero_check_fail",
                                                               _llvm_func);
  llvm::Value* if_zero = _ir_builder.CreateICmp(llvm::CmpInst::ICMP_EQ,
                                                divisor,
                                                llvm::ConstantInt::get(divisor_type, 0));
  _ir_builder.CreateCondBr(if_zero, zero_check_fail, zero_check_pass);

  builtin_throw(Deoptimization::Reason_div0_check, zero_check_fail);

  _ir_builder.SetInsertPoint(zero_check_pass);
  _block->set_tail_llvm_block(zero_check_pass);
}

void JeandleAbstractInterpreter::array_access_check(llvm::Value* array_oop, llvm::Value* index) {
  // A widened null guard can absorb the following bounds failure. Preserve
  // hot bounds handling and use the same profile for the branch and throw.
  bool hot_range = builtin_throw_is_hot(Deoptimization::Reason_range_check);
  null_check(array_oop, !hot_range);

  assert(array_oop->getType() == llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::JavaHeapAddrSpace), "must be a java object");

  int cur_bci = _bytecodes.cur_bci();
  llvm::BasicBlock* boundary_check_pass = llvm::BasicBlock::Create(*_context,
                                                                   "bci_" + std::to_string(cur_bci) + "_boundary_check_pass",
                                                                   _llvm_func);
  llvm::BasicBlock* boundary_check_fail = llvm::BasicBlock::Create(*_context,
                                                                   "bci_" + std::to_string(cur_bci) + "_boundary_check_fail",
                                                                   _llvm_func);
  llvm::CallInst* call = call_java_op("jeandle.arraylength", {array_oop});
  llvm::Value* ok = _ir_builder.CreateICmpULT(index, call);
  create_check_branch(ok, boundary_check_pass, boundary_check_fail,
                      Deoptimization::Reason_range_check, hot_range);

  _ir_builder.SetInsertPoint(boundary_check_pass);
  _block->set_tail_llvm_block(boundary_check_pass);
}

void JeandleAbstractInterpreter::call_register_finalizer() {
  llvm::Value* receiver = _jvm->locals_at(0);
  assert(receiver != nullptr, "must have a receiver");
  call_java_op("jeandle.register_finalizer_if_needed", {receiver});
}

void JeandleAbstractInterpreter::return_current(llvm::Value* value) {
  if (RegisterFinalizersAtInit &&
      _method &&
      _method->intrinsic_id() == vmIntrinsics::_Object_init) {
    call_register_finalizer();
  }

  llvm::BasicBlock* return_block = _ir_builder.GetInsertBlock();
  llvm::Instruction* previous = return_block->empty() ? nullptr : &return_block->back();

  if (_method && _method->is_synchronized()) {
    LockValue lock = _jvm->pop_lock();
    assert(lock.equals(_sync_lock), "sanity");
    shared_unlock(lock);
  }

  if (value == nullptr) {
    _ir_builder.CreateRetVoid();
  } else {
    _ir_builder.CreateRet(value);
  }
  _normal_return_anchors.push_back(previous ? previous->getNextNode()
                                           : &return_block->front());
}

void JeandleAbstractInterpreter::guard_klass_being_initialized(llvm::Value* klass) {
  llvm::BasicBlock* fallthrough_block = llvm::BasicBlock::Create(*_context, "guard_klass_being_initialized_fallthrough", _llvm_func);
  llvm::BasicBlock* uncommon_block = llvm::BasicBlock::Create(*_context, "guard_klass_being_initialized_uncommon_trap", _llvm_func);

  llvm::Value* init_state_offset = llvm::ConstantInt::get(_ir_builder.getInt32Ty(), (uint64_t)InstanceKlass::init_state_offset());
  llvm::Value* klass_init_state_addr = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context), klass, init_state_offset);
  llvm::Value* init_state = _ir_builder.CreateLoad(_ir_builder.getInt8Ty(), klass_init_state_addr, true /* is_volatile */);
  llvm::Value* being_initialized = llvm::ConstantInt::get(_ir_builder.getInt8Ty(), (uint64_t)InstanceKlass::being_initialized);
  llvm::Value* if_being_initialized = _ir_builder.CreateICmpEQ(init_state, being_initialized);
  _ir_builder.CreateCondBr(if_being_initialized, fallthrough_block, uncommon_block);

  uncommon_trap(Deoptimization::Reason_initialized, Deoptimization::Action_reinterpret, uncommon_block);

  _ir_builder.SetInsertPoint(fallthrough_block);
  _block->set_tail_llvm_block(fallthrough_block);
}

void JeandleAbstractInterpreter::guard_init_thread(llvm::Value* klass) {
  llvm::BasicBlock* fallthrough_block = llvm::BasicBlock::Create(*_context, "guard_init_thread_fallthrough", _llvm_func);
  llvm::BasicBlock* uncommon_block = llvm::BasicBlock::Create(*_context, "guard_init_thread_uncommon_trap", _llvm_func);

  llvm::Value* init_thread_offset = llvm::ConstantInt::get(_ir_builder.getInt32Ty(), (uint64_t)InstanceKlass::init_thread_offset());
  llvm::Value* klass_init_thread_addr = _ir_builder.CreateInBoundsGEP(llvm::Type::getInt8Ty(*_context), klass, init_thread_offset);
  llvm::Value* init_thread = _ir_builder.CreateLoad(_ir_builder.getPtrTy(), klass_init_thread_addr, true /* is_volatile */);

  // get current thread
  llvm::CallInst* current_thread = call_java_op("jeandle.current_thread", {});
  llvm::Value* if_current_thread = _ir_builder.CreateICmpEQ(init_thread, current_thread);
  _ir_builder.CreateCondBr(if_current_thread, fallthrough_block, uncommon_block);

  uncommon_trap(Deoptimization::Reason_uninitialized, Deoptimization::Action_none, uncommon_block);

  _ir_builder.SetInsertPoint(fallthrough_block);
  _block->set_tail_llvm_block(fallthrough_block);
}

void JeandleAbstractInterpreter::clinit_barrier(ciInstanceKlass* ik, ciMethod* context) {
  if (ik->is_being_initialized()) {
    if (_compiled_code.needs_clinit_barrier(ik, context)) {
      Klass* klass = (Klass*)ik->constant_encoding();
      llvm::PointerType* klass_type = llvm::PointerType::get(*_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
      llvm::Value* klass_addr = _ir_builder.getInt64((intptr_t)klass);
      llvm::Value* klass_ptr = _ir_builder.CreateIntToPtr(klass_addr, klass_type);
      guard_klass_being_initialized(klass_ptr);
      guard_init_thread(klass_ptr);
    }
  } else if (ik->is_initialized()) {
    return; // no barrier needed
  } else {
    uncommon_trap(Deoptimization::Reason_uninitialized, Deoptimization::Action_reinterpret);
    _block->set(JeandleBasicBlock::always_uncommon_trap);
  }
}

bool JeandleAbstractInterpreter::too_many_traps(ciMethod* method, int bci, Deoptimization::DeoptReason reason) {
  ciMethodData* md = method->method_data();
  if (md->is_empty()) {
    // Assume the trap has not occurred, or that it occurred only
    // because of a transient condition during start-up in the interpreter.
    return false;
  }
  ciMethod* m = Deoptimization::reason_is_speculate(reason) ? JeandleCompilation::current()->method() : nullptr;
  if (md->has_trap_at(bci, m, reason) != 0) {
    // Assume PerBytecodeTrapLimit==0, for a more conservative heuristic.
    // Also, if there are multiple reasons, or if there is no per-BCI record,
    // assume the worst.
    return true;
  }
  // Ignore method/bci and see if there have been too many globally.
  return too_many_traps(reason);
}

bool JeandleAbstractInterpreter::too_many_traps(Deoptimization::DeoptReason reason) {
  if (trap_count(reason) >= Deoptimization::per_method_trap_limit(reason)) {
    // Too many traps globally.
    // Note that we use cumulative trap_count, not just md->trap_count.
    return true;
  }
  return false;
}

void JeandleAbstractInterpreter::accumulate_trap_counts_from_mdo(ciMethod* method) {
  ciMethodData* md = method->method_data();

  for (uint reason = 0; reason < md->trap_reason_limit(); reason++) {
    uint md_count = md->trap_count(reason);
    if (md_count != 0) {
      if (md_count >= md->trap_count_limit()) {
        md_count = md->trap_count_limit() + md->overflow_trap_count();
      }
      uint total_count = trap_count(reason);
      uint old_count = total_count;
      total_count += md_count;
      // Saturate the add if it overflows.
      if (total_count < old_count || total_count < md_count) {
        total_count = uint(-1);
      }
      set_trap_count(reason, total_count);
    }
  }
  JeandleCompilation::current()->add_decompile_count(md->decompile_count());
}
