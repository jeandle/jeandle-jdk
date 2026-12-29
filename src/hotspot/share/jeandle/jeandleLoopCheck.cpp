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
#include "llvm/ADT/DenseMap.h"
#include "llvm/ADT/SmallPtrSet.h"
#include "llvm/Analysis/LoopInfo.h"
#include "llvm/IR/Dominators.h"
#include "llvm/IR/Intrinsics.h"
#include "llvm/IR/Jeandle/GCStrategy.h"
#include "jeandle/jeandleAbstractInterpreter.hpp"
#include "jeandle/jeandleCompiledCode.hpp"
#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciMethodData.hpp"
#include "logging/log.hpp"
#include "runtime/globals.hpp"
#include <algorithm>
#include <memory>

static bool is_loop_check_prefix(Bytecodes::Code code) {
  switch (code) {
    case Bytecodes::_nop:
    case Bytecodes::_iconst_m1:
    case Bytecodes::_iconst_0:
    case Bytecodes::_iconst_1:
    case Bytecodes::_iconst_2:
    case Bytecodes::_iconst_3:
    case Bytecodes::_iconst_4:
    case Bytecodes::_iconst_5:
    case Bytecodes::_lconst_0:
    case Bytecodes::_lconst_1:
    case Bytecodes::_fconst_0:
    case Bytecodes::_fconst_1:
    case Bytecodes::_fconst_2:
    case Bytecodes::_dconst_0:
    case Bytecodes::_dconst_1:
    case Bytecodes::_aconst_null:
    case Bytecodes::_bipush:
    case Bytecodes::_sipush:
    case Bytecodes::_iload_0:
    case Bytecodes::_iload_1:
    case Bytecodes::_iload_2:
    case Bytecodes::_iload_3:
    case Bytecodes::_iload:
    case Bytecodes::_lload_0:
    case Bytecodes::_lload_1:
    case Bytecodes::_lload_2:
    case Bytecodes::_lload_3:
    case Bytecodes::_lload:
    case Bytecodes::_fload_0:
    case Bytecodes::_fload_1:
    case Bytecodes::_fload_2:
    case Bytecodes::_fload_3:
    case Bytecodes::_fload:
    case Bytecodes::_dload_0:
    case Bytecodes::_dload_1:
    case Bytecodes::_dload_2:
    case Bytecodes::_dload_3:
    case Bytecodes::_dload:
    case Bytecodes::_aload_0:
    case Bytecodes::_aload_1:
    case Bytecodes::_aload_2:
    case Bytecodes::_aload_3:
    case Bytecodes::_aload:
    case Bytecodes::_istore_0:
    case Bytecodes::_istore_1:
    case Bytecodes::_istore_2:
    case Bytecodes::_istore_3:
    case Bytecodes::_istore:
    case Bytecodes::_lstore_0:
    case Bytecodes::_lstore_1:
    case Bytecodes::_lstore_2:
    case Bytecodes::_lstore_3:
    case Bytecodes::_lstore:
    case Bytecodes::_fstore_0:
    case Bytecodes::_fstore_1:
    case Bytecodes::_fstore_2:
    case Bytecodes::_fstore_3:
    case Bytecodes::_fstore:
    case Bytecodes::_dstore_0:
    case Bytecodes::_dstore_1:
    case Bytecodes::_dstore_2:
    case Bytecodes::_dstore_3:
    case Bytecodes::_dstore:
    case Bytecodes::_astore_0:
    case Bytecodes::_astore_1:
    case Bytecodes::_astore_2:
    case Bytecodes::_astore_3:
    case Bytecodes::_astore:
    case Bytecodes::_pop:
    case Bytecodes::_pop2:
    case Bytecodes::_dup:
    case Bytecodes::_dup_x1:
    case Bytecodes::_dup_x2:
    case Bytecodes::_dup2:
    case Bytecodes::_dup2_x1:
    case Bytecodes::_dup2_x2:
    case Bytecodes::_swap:
    case Bytecodes::_iadd:
    case Bytecodes::_isub:
    case Bytecodes::_imul:
    case Bytecodes::_iand:
    case Bytecodes::_ior:
    case Bytecodes::_ixor:
    case Bytecodes::_ineg:
    case Bytecodes::_ishl:
    case Bytecodes::_ishr:
    case Bytecodes::_iushr:
    case Bytecodes::_iinc:
    case Bytecodes::_ladd:
    case Bytecodes::_lsub:
    case Bytecodes::_lmul:
    case Bytecodes::_land:
    case Bytecodes::_lor:
    case Bytecodes::_lxor:
    case Bytecodes::_lneg:
    case Bytecodes::_lshl:
    case Bytecodes::_lshr:
    case Bytecodes::_lushr:
    case Bytecodes::_i2l:
    case Bytecodes::_i2b:
    case Bytecodes::_i2c:
    case Bytecodes::_i2s:
    case Bytecodes::_l2i:
    case Bytecodes::_lcmp:
      return true;
    default: return false;
  }
}

static bool has_ordinary_loop_profile(Bytecodes::Code code) {
  return (code >= Bytecodes::_ifeq && code <= Bytecodes::_if_acmpne) ||
         code == Bytecodes::_ifnull || code == Bytecodes::_ifnonnull ||
         (code >= Bytecodes::_invokevirtual && code <= Bytecodes::_invokedynamic);
}

static bool may_produce_loop_check(Bytecodes::Code code) {
  return (code >= Bytecodes::_iaload && code <= Bytecodes::_saload) ||
         (code >= Bytecodes::_iastore && code <= Bytecodes::_sastore) ||
         (code >= Bytecodes::_invokevirtual && code <= Bytecodes::_invokedynamic) ||
         code == Bytecodes::_getfield || code == Bytecodes::_putfield ||
         code == Bytecodes::_arraylength || code == Bytecodes::_monitorenter ||
         code == Bytecodes::_athrow || code == Bytecodes::_checkcast || code == Bytecodes::_instanceof;
}

void JeandleAbstractInterpreter::prepare_loop_check_entries() {
  if (!JeandleLoopCheckAnchors || !ProfileTraps || !UseInterpreter || !_block_builder->has_loops()) {
    return;
  }
  // Pure arithmetic loops need no recovery checkpoints. Stop the cheap
  // bytecode scan at the first possible check, including inlineable calls.
  ciBytecodeStream scan(_method);
  Bytecodes::Code code;
  do {
    code = scan.next();
    if (code == ciBytecodeStream::EOBC()) {
      return;
    }
  } while (!may_produce_loop_check(code));
  // Analyze the bytecode CFG before translation. A private structural graph
  // lets LLVM's dominator/loop analyses handle irreducibility and OSR roots.
  std::unique_ptr<llvm::Function> graph(llvm::Function::Create(
      llvm::FunctionType::get(_ir_builder.getVoidTy(), false),
      llvm::GlobalValue::InternalLinkage, "loop_shape"));
  llvm::BasicBlock* entry = llvm::BasicBlock::Create(*_context, "entry", graph.get());
  llvm::DenseMap<JeandleBasicBlock*, llvm::BasicBlock*> forward;
  llvm::DenseMap<llvm::BasicBlock*, JeandleBasicBlock*> backward;
  // Only blocks that control flow can reach from the compilation entry belong
  // to the graph; mark_loops orders exactly those. An OSR compilation never
  // executes the blocks before its entry, but they still target the entry
  // loop's header and would make that loop look like it has several entries.
  for (JeandleBasicBlock* block : bci2block()) {
    if (block != nullptr && block->reverse_post_order() >= 0 &&
        !forward.count(block)) {
      auto* bb = llvm::BasicBlock::Create(*_context, "", graph.get());
      forward[block] = bb;
      backward[bb] = block;
    }
  }
  JeandleBasicBlock* first = bci2block()[is_osr() ? _entry_bci : 0];
  llvm::IRBuilder<> builder(entry);
  builder.CreateBr(forward[first]);
  for (auto& pair : forward) {
    builder.SetInsertPoint(pair.second);
    auto& successors = pair.first->successors();
    if (successors.empty()) {
      builder.CreateRetVoid();
    } else if (successors.size() == 1) {
      builder.CreateBr(forward[successors[0]]);
    } else {
      auto* sw = builder.CreateSwitch(builder.getInt32(0), forward[successors[0]], successors.size() - 1);
      for (unsigned i = 1; i < successors.size(); i++) {
        sw->addCase(builder.getInt32(i), forward[successors[i]]);
      }
    }
  }
  llvm::DominatorTree dt(*graph);
  llvm::LoopInfo loops(dt);
  // Inspect each bytecode block at most once. A check in a nested loop also
  // makes its enclosing loops candidates for an entry anchor.
  llvm::SmallPtrSet<llvm::Loop*, 32> useful;
  for (const auto& pair : forward) {
    llvm::Loop* loop = loops.getLoopFor(pair.second);
    if (loop == nullptr || useful.contains(loop)) {
      continue;
    }
    ciBytecodeStream codes(_method);
    codes.reset_to_bci(pair.first->start_bci());
    while (codes.next() != ciBytecodeStream::EOBC() && codes.cur_bci() < pair.first->limit_bci()) {
      if (may_produce_loop_check(codes.cur_bc())) {
        while (loop != nullptr && useful.insert(loop).second) {
          loop = loop->getParentLoop();
        }
        break;
      }
    }
  }
  auto preorder = loops.getLoopsInPreorder();
  for (llvm::Loop* loop : preorder) {
    if (!useful.contains(loop)) {
      continue;
    }
    JeandleBasicBlock* header = backward[loop->getHeader()];
    llvm::BasicBlock* predecessor = loop->getLoopPredecessor();
    if (!header->is_set(JeandleBasicBlock::is_loop_header) ||
        header->is_exception_handler() || predecessor == nullptr) {
      continue;
    }
    unsigned entry_edges = 0;
    for (llvm::BasicBlock* pred : llvm::predecessors(loop->getHeader())) {
      entry_edges += !loop->contains(pred);
    }
    if (entry_edges != 1) {
      continue;
    }
    LoopCheckEntry candidate;
    candidate.header = header;
    candidate.predecessor = predecessor == entry ? _block_builder->entry_block() : backward[predecessor];
    candidate.resume_bci = header->start_bci();
    ciBytecodeStream prefix(_method);
    prefix.reset_to_bci(header->start_bci());
    while (prefix.next() != ciBytecodeStream::EOBC() && prefix.cur_bci() < header->limit_bci()) {
      if (has_ordinary_loop_profile(prefix.cur_bc())) {
        candidate.resume_bci = prefix.cur_bci();
        break;
      }
      if (!is_loop_check_prefix(prefix.cur_bc())) {
        break;
      }
    }
    ciMethodData* md = _method->method_data();
    auto capacity = md->trap_recordability_at(candidate.resume_bci);
    candidate.open = capacity != ciMethodData::TrapRecordUnavailable &&
        !too_many_traps(_method, candidate.resume_bci, Deoptimization::Reason_profile_predicate);
    candidate.count = 0;
    log_debug(jeandle)("loop anchor header=%d resume=%d open=%d capacity=%d",
                      header->start_bci(), candidate.resume_bci, candidate.open, int(capacity));
    _loop_check_entries.push_back(std::move(candidate));
  }
  const unsigned max_entries = 32;
  log_debug(jeandle)("loop anchor candidates=%u selected=%u", unsigned(_loop_check_entries.size()),
                     MIN2(unsigned(_loop_check_entries.size()), max_entries));
  if (_loop_check_entries.size() > max_entries) {
    // Only ranking needs execution counts. Trap eligibility is needed even for
    // discarded candidates because a closed region must block absorption.
    for (LoopCheckEntry& candidate : _loop_check_entries) {
      candidate.count = _profile.loop_check_count_at(candidate.resume_bci);
    }
    for (unsigned i = 0; i < max_entries; i++) {
      unsigned best = i;
      for (unsigned j = i + 1; j < _loop_check_entries.size(); j++) {
        if (_loop_check_entries[j].count > _loop_check_entries[best].count) {
          best = j;
        }
      }
      std::swap(_loop_check_entries[i], _loop_check_entries[best]);
    }
    for (unsigned i = max_entries; i < _loop_check_entries.size(); i++) {
      if (!_loop_check_entries[i].open) {
        _llvm_func->addFnAttr("jeandle-anchor-absorption-disabled");
      }
    }
    _loop_check_entries.resize(max_entries);
  }
  // Map a block to the innermost *selected* entry. Its open state may still
  // change during translation if its deoptimization state cannot be built.
  llvm::DenseMap<llvm::Loop*, unsigned> entries;
  for (unsigned i = 0; i < _loop_check_entries.size(); i++) {
    entries[loops.getLoopFor(forward[_loop_check_entries[i].header])] = i;
  }
  for (llvm::Loop* loop : preorder) {
    auto parent = entries.find(loop->getParentLoop());
    if (!entries.count(loop) && parent != entries.end()) {
      unsigned inherited = parent->second;
      entries[loop] = inherited;
    }
  }
  for (const auto& pair : forward) {
    auto match = entries.find(loops.getLoopFor(pair.second));
    if (match != entries.end()) {
      _loop_check_entry_for_block[pair.first] = match->second;
    }
  }
}

bool JeandleAbstractInterpreter::has_loop_check_permission(int bci) {
  if (!JeandleLoopCheckAnchors) {
    return false;
  }
  auto match = _loop_check_entry_for_block.find(bci2block()[bci]);
  return match != _loop_check_entry_for_block.end() && _loop_check_entries[match->second].open &&
      _method->method_data()->trap_recordability_at(bci) != ciMethodData::TrapRecordUnavailable &&
      !too_many_traps(_method, bci, Deoptimization::Reason_profile_predicate);
}

llvm::BasicBlock* JeandleAbstractInterpreter::create_loop_check_entry(
    JeandleBasicBlock* header, JeandleBasicBlock* predecessor,
    llvm::BasicBlock* incoming, JeandleVMState* state) {
  for (LoopCheckEntry& candidate : _loop_check_entries) {
    if (candidate.header != header || candidate.predecessor != predecessor) {
      continue;
    }
    auto saved_ip = _ir_builder.saveIP();
    ciBytecodeStream saved_codes = _bytecodes;
    JeandleVMState* saved_state = _jvm;
    std::unique_ptr<JeandleVMState> snapshot(state->copy());
    llvm::BasicBlock* anchor = llvm::BasicBlock::Create(*_context, "loop_anchor", _llvm_func);
    _ir_builder.SetInsertPoint(anchor);
    _jvm = snapshot.get();
    _bytecodes.reset_to_bci(header->start_bci());
    bool available = true;
    while (_bytecodes.next() != ciBytecodeStream::EOBC() && _bytecodes.cur_bci() < candidate.resume_bci) {
      Bytecodes::Code code = _bytecodes.cur_bc();
      int index = -1;
      if (code >= Bytecodes::_iload && code <= Bytecodes::_aload) {
        index = _bytecodes.get_index();
      } else if (code >= Bytecodes::_iload_0 && code <= Bytecodes::_aload_3) {
        index = (code - Bytecodes::_iload_0) % 4;
      } else if (code == Bytecodes::_iinc) {
        index = _bytecodes.get_index();
      }
      if ((index >= 0 && snapshot->locals_at(index) == nullptr) || !interpret_pure_bytecode(code)) {
        available = false;
        break;
      }
    }
    MethodLivenessResult live = _method->liveness_at_bci(candidate.resume_bci);
    for (unsigned i = 0; available && live.is_valid() && i < snapshot->locals_size(); i++) {
      if (live.at(i) && snapshot->locals_at(i) == nullptr &&
          (i == 0 || snapshot->locals_at(i - 1) == nullptr ||
           !is_double_word_type(snapshot->locals_computational_type_at(i - 1)))) {
        available = false;
      }
    }
    if (!available) {
      // A missing live slot cannot be repaired by changing the feedback key.
      candidate.open = false;
      _llvm_func->addFnAttr("jeandle-anchor-absorption-disabled");
      anchor->dropAllReferences();
      anchor->eraseFromParent();
      _jvm = saved_state;
      _bytecodes = saved_codes;
      _ir_builder.restoreIP(saved_ip);
      return incoming;
    }
    ensure_orig_pc_slot();
    auto bundle = llvm::OperandBundleDef("deopt", snapshot->deopt_args(
        _ir_builder, live, _parse_context, candidate.resume_bci, true));
    llvm::BasicBlock* fail = llvm::BasicBlock::Create(*_context, "loop_anchor_fail", _llvm_func);
    llvm::Function* condition = _module.getFunction("jeandle.loop.anchor.condition");
    assert(condition != nullptr, "loop anchor protocol declaration missing");
    llvm::CallInst* test = _ir_builder.CreateCall(condition);
    llvm::BranchInst* branch = _ir_builder.CreateCondBr(test, header->header_llvm_block(), fail);
    llvm::Metadata* fields[] = {
      llvm::ConstantAsMetadata::get(_ir_builder.getInt1(candidate.open)),
      llvm::ConstantAsMetadata::get(_ir_builder.getInt32(header->start_bci())),
      llvm::ConstantAsMetadata::get(_ir_builder.getInt32(candidate.resume_bci))
    };
    branch->setMetadata("jeandle.loop.anchor", llvm::MDNode::get(*_context, fields));
    _ir_builder.SetInsertPoint(fail);
    llvm::Type* result = _llvm_func->getReturnType();
    llvm::Function* deopt = llvm::Intrinsic::getOrInsertDeclaration(
        &_module, llvm::Intrinsic::experimental_deoptimize, {result});
    deopt->setCallingConv(llvm::CallingConv::Hotspot_JIT);
    auto* trap = _ir_builder.CreateCall(deopt,
        {_ir_builder.getInt32(Deoptimization::make_trap_request(
            Deoptimization::Reason_profile_predicate, Deoptimization::Action_reinterpret))}, {bundle});
    trap->setCallingConv(llvm::CallingConv::Hotspot_JIT);
    if (result->isVoidTy()) {
      _ir_builder.CreateRetVoid();
    } else {
      _ir_builder.CreateRet(trap);
    }
    for (unsigned i = 0; i < incoming->getTerminator()->getNumSuccessors(); i++) {
      if (incoming->getTerminator()->getSuccessor(i) == header->header_llvm_block()) {
        incoming->getTerminator()->setSuccessor(i, anchor);
      }
    }
    _jvm = saved_state;
    _bytecodes = saved_codes;
    _ir_builder.restoreIP(saved_ip);
    return anchor;
  }
  return incoming;
}
