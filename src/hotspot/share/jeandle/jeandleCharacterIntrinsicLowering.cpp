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

#include "jeandle/jeandleIntrinsicLowering.hpp"

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/IR/Constants.h"
#include "llvm/IR/GlobalVariable.h"
#include "jeandle/jeandleAbstractInterpreter.hpp"
#include "jeandle/jeandleType.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciMethod.hpp"
#include "ci/ciSignature.hpp"
#include "ci/ciStreams.hpp"
#include "logging/log.hpp"
#include "runtime/deoptimization.hpp"

// Locate the character-success branch in the trusted encoding/scan bytecodes.
// Its taken edge continues; the fallthrough stops at the first failing cell.
// Decline to use the profile if the bytecode shape is ambiguous or changes.
static int character_success_branch(ciMethod* target, vmIntrinsics::ID id) {
  const bool scan = id == vmIntrinsics::_countPositives;
  const bool ascii = id == vmIntrinsics::_encodeAsciiArray;
  const int limit = ascii ? 128 : 255;
  const Bytecodes::Code comparison = scan ? Bytecodes::_ifge :
                                    ascii ? Bytecodes::_if_icmplt : Bytecodes::_if_icmple;
  ciBytecodeStream stream(target);
  Bytecodes::Code previous = Bytecodes::_illegal;
  bool character_limit = false;
  int branch_bci = -1;
  for (Bytecodes::Code code; (code = stream.next()) != ciBytecodeStream::EOBC(); previous = code) {
    if ((scan ? previous == Bytecodes::_baload : character_limit) && code == comparison) {
      if (branch_bci != -1) {
        return -1;
      }
      branch_bci = stream.cur_bci();
    }
    character_limit = code == Bytecodes::_sipush &&
                      (previous == Bytecodes::_iload ||
                       (previous >= Bytecodes::_iload_0 && previous <= Bytecodes::_iload_3)) &&
                      (short)Bytes::get_Java_u2(stream.cur_bcp() + 1) == limit;
  }
  return branch_bci;
}

// Require the complete encoding loop so its two exits count the same calls.
static int character_loop_exit_branch(ciMethod* target, vmIntrinsics::ID id, int success_bci) {
  if (!target->is_static() || target->signature()->count() != 5 ||
      (id != vmIntrinsics::_encodeByteISOArray && id != vmIntrinsics::_encodeISOArray &&
       id != vmIntrinsics::_encodeAsciiArray)) {
    return -1;
  }
  const bool src_bytes = id == vmIntrinsics::_encodeByteISOArray;
  const bool ascii = id == vmIntrinsics::_encodeAsciiArray;
  enum {
    loop_header_step = 2,
    length_load_step = 3,
    loop_exit_step = 4,
    source_increment_step = 7,
    character_store_step = 9,
    compared_character_load_step = 10,
    success_branch_step = 12,
    failure_exit_step = 13,
    store_body_step = 14,
    destination_increment_step = 16,
    stored_character_load_step = 17,
    loop_backedge_step = 21,
    return_value_step = 22
  };
  enum {
    source_offset_local = 1,
    destination_offset_local = 3,
    length_local = 4,
    index_local = 5,
    character_local = 6
  };
  const Bytecodes::Code shape[] = {
    Bytecodes::_iconst_0, Bytecodes::_istore, Bytecodes::_iload, Bytecodes::_iload,
    Bytecodes::_if_icmpge, Bytecodes::_aload_0, Bytecodes::_iload_1, Bytecodes::_iinc,
    src_bytes ? Bytecodes::_invokestatic : Bytecodes::_caload,
    Bytecodes::_istore, Bytecodes::_iload, Bytecodes::_sipush,
    ascii ? Bytecodes::_if_icmplt : Bytecodes::_if_icmple,
    Bytecodes::_goto, Bytecodes::_aload_2, Bytecodes::_iload_3, Bytecodes::_iinc,
    Bytecodes::_iload, Bytecodes::_i2b, Bytecodes::_bastore, Bytecodes::_iinc,
    Bytecodes::_goto, Bytecodes::_iload, Bytecodes::_ireturn
  };
  int bcis[ARRAY_SIZE(shape)];
  int destinations[ARRAY_SIZE(shape)];
  ciBytecodeStream stream(target);
  for (int step = 0; step < static_cast<int>(ARRAY_SIZE(shape)); ++step) {
    Bytecodes::Code code = stream.next();
    if (code != shape[step] || stream.is_wide()) {
      return -1;
    }
    bcis[step] = stream.cur_bci();
    destinations[step] = -1;
    if (code == Bytecodes::_iload || code == Bytecodes::_istore) {
      int local = step == length_load_step ? length_local :
                  (step == character_store_step || step == compared_character_load_step ||
                   step == stored_character_load_step) ? character_local : index_local;
      if (stream.get_index() != local) {
        return -1;
      }
    } else if (code == Bytecodes::_iinc) {
      int local = step == source_increment_step ? source_offset_local :
                  step == destination_increment_step ? destination_offset_local : index_local;
      if (stream.get_index() != local || stream.cur_bcp()[2] != 1) {
        return -1;
      }
    } else if (code == Bytecodes::_sipush) {
      if ((short)Bytes::get_Java_u2(stream.cur_bcp() + 1) != (ascii ? 128 : 255)) {
        return -1;
      }
    } else if (step == loop_exit_step || step == success_branch_step ||
               step == failure_exit_step || step == loop_backedge_step) {
      destinations[step] = stream.get_dest();
    }
  }
  if (stream.next() != ciBytecodeStream::EOBC() || bcis[success_branch_step] != success_bci ||
      destinations[loop_exit_step] != bcis[return_value_step] ||
      destinations[failure_exit_step] != bcis[return_value_step] ||
      destinations[success_branch_step] != bcis[store_body_step] ||
      destinations[loop_backedge_step] != bcis[loop_header_step]) {
    return -1;
  }
  return bcis[loop_exit_step];
}

bool JeandleIntrinsicLowering::lower_inlinee() {
  const ciMethod* target = _interp->_method;
  const vmIntrinsics::ID id = target->intrinsic_id();
  switch (id) {
    case vmIntrinsics::_isDigit:
    case vmIntrinsics::_isLowerCase:
    case vmIntrinsics::_isUpperCase:
    case vmIntrinsics::_isWhitespace:
      break;
    default:
      return false;
  }
  if (target->is_static() || target->is_synchronized() ||
      !target->check_intrinsic_candidate() ||
      !_interp->is_intrinsic_enabled(id)) {
    return false;
  }

  assert(_interp->_parse_context.is_inlinee() && !_interp->is_osr(), "inlinee entry required");
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Value* ch = _interp->_llvm_func->getArg(1);
  if (id != vmIntrinsics::_isDigit) {
    ch = b.CreateAnd(ch, b.getInt32(0xffff));
  }
  llvm::BasicBlock* fast = llvm::BasicBlock::Create(*_interp->_context, "character_intrinsic", _interp->_llvm_func);
  llvm::BasicBlock* fallback = llvm::BasicBlock::Create(*_interp->_context, "character_bytecodes", _interp->_llvm_func);
  b.CreateCondBr(b.CreateICmpULE(ch, b.getInt32(255)), fast, fallback);
  b.SetInsertPoint(fast);
  _interp->return_current(lower_character_predicate(id, ch));

  // The caller has checked the receiver before dispatch. Unsupported inputs
  // enter the original bytecodes with unchanged locals and an empty stack;
  // no synthetic invoke state or method-entry deoptimization is needed.
  b.SetInsertPoint(fallback);
  _interp->_block_builder->entry_block()->set_tail_llvm_block(fallback);
  return true;
}

llvm::Value* JeandleIntrinsicLowering::lower_character_predicate(vmIntrinsics::ID id, llvm::Value* ch) {
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  if (id == vmIntrinsics::_isDigit) {
    llvm::Value* digit = b.CreateICmpULE(b.CreateSub(ch, b.getInt32('0')), b.getInt32('9' - '0'));
    return b.CreateZExt(digit, b.getInt32Ty());
  }

  // One compact immutable property byte lets related predicates share a
  // load after inlining, while constant characters still fold in LLVM.
  const char* name = "jeandle.latin1_properties";
  llvm::GlobalVariable* table = _interp->_module.getGlobalVariable(name);
  if (table == nullptr) {
    uint8_t properties[256];
    for (unsigned c = 0; c < 256; ++c) {
      const bool lower = (c >= 'a' && c <= 'z') || (c >= 0xdf && c <= 0xf6) ||
                         (c >= 0xf8) || c == 0xaa || c == 0xb5 || c == 0xba;
      const bool upper = (c >= 'A' && c <= 'Z') || (c >= 0xc0 && c <= 0xd6) ||
                         (c >= 0xd8 && c <= 0xde);
      const bool space = (c >= 9 && c <= 13) || (c >= 0x1c && c <= 0x20);
      properties[c] = (lower ? 1 : 0) | (upper ? 2 : 0) | (space ? 4 : 0);
    }
    llvm::Constant* data = llvm::ConstantDataArray::get(b.getContext(), properties);
    // ODR linkage coalesces identical tables imported by the inline driver.
    table = new llvm::GlobalVariable(_interp->_module, data->getType(), true,
                llvm::GlobalValue::LinkOnceODRLinkage, data, name);
    table->setUnnamedAddr(llvm::GlobalValue::UnnamedAddr::Global);
    table->setDSOLocal(true);
    table->setAlignment(llvm::Align(16));
  }
  unsigned mask;
  switch (id) {
    case vmIntrinsics::_isLowerCase:  mask = 1; break;
    case vmIntrinsics::_isUpperCase:  mask = 2; break;
    case vmIntrinsics::_isWhitespace: mask = 4; break;
    default: ShouldNotReachHere();
  }
  llvm::Value* cell = b.CreateInBoundsGEP(table->getValueType(), table,
                        {b.getInt64(0), b.CreateZExt(ch, b.getInt64Ty())});
  llvm::Value* flags = b.CreateLoad(b.getInt8Ty(), cell);
  llvm::Value* result = b.CreateICmpNE(b.CreateAnd(flags, b.getInt8(mask)), b.getInt8(0));
  return b.CreateZExt(result, b.getInt32Ty());
}

bool JeandleIntrinsicLowering::lower_character_intrinsic(vmIntrinsics::ID id) {
  const bool predicate = !_target->is_static();
  const bool digit = id == vmIntrinsics::_isDigit;
  const bool scan = id == vmIntrinsics::_countPositives;
  const char* op = scan ? "jeandle.count_positives" : "jeandle.encode_array";
  if (!digit && _interp->too_many_traps(_interp->_method, _interp->_bytecodes.cur_bci(),
                                      Deoptimization::Reason_intrinsic)) {
    return false;
  }
  if (!predicate) {
    llvm::Function* function = _interp->_module.getFunction(op);
    llvm::Function* arraylength = _interp->_module.getFunction("jeandle.arraylength");
    if (function == nullptr || function->isDeclaration() || arraylength == nullptr || arraylength->isDeclaration()) {
      return false;
    }
  }

  ciSignature* sig = _target->signature();
  const int nargs = sig->count();
  llvm::SmallVector<llvm::Value*, 7> args;
  for (int i = 0; i < nargs; ++i) {
    args.push_back(_interp->_jvm->peek_value(nargs - i - 1).value());
  }

  bool check_first_scan_byte = scan;
  bool short_encoding_prefix = false;
  // Profiles dominated by longer calls and unavailable profiles keep the
  // original path, including a constant count of one exposed by LLVM inlining.
  bool single_encoding_character = false;
  const char* singleton_profile_reason = "no mature profile";
  uint64_t singleton_calls = 0;
  uint64_t singleton_visits = 0;
  if (!predicate && UseInterpreter && !_interp->is_osr()) {
    ciMethod* target = const_cast<ciMethod*>(_target);
    JeandleProfile profile(target);
    if (profile.is_mature()) {
      int bci = character_success_branch(target, id);
      singleton_profile_reason = "unrecognized success branch";
      if (bci >= 0) {
        JeandleProfile::BranchCounts counts = profile.branch_at(bci);
        // The shared target profile is only a profitability hint. LLVM can
        // apply it after inlining exposes constant offsets and local arrays.
        // Leave a conservative cost margin below the eight-character window.
        short_encoding_prefix = !scan && counts.valid && counts.not_taken > 0 &&
                2 * static_cast<uint64_t>(counts.taken) < 15 * static_cast<uint64_t>(counts.not_taken);
        if (!scan) {
          int exit_bci = character_loop_exit_branch(target, id, bci);
          singleton_profile_reason = "unrecognized encoding loop";
          if (exit_bci >= 0) {
            JeandleProfile::BranchCounts exits = profile.branch_at(exit_bci);
            singleton_profile_reason = "invalid branch counts";
            if (counts.valid && exits.valid) {
              singleton_calls = static_cast<uint64_t>(exits.taken) + counts.not_taken;
              singleton_visits = static_cast<uint64_t>(counts.taken) + counts.not_taken;
              // Shared counters guide profitability only. The emitted path
              // still checks count == 1, and all other lengths remain valid.
              single_encoding_character = singleton_calls > 0 &&
                      singleton_visits <= singleton_calls + singleton_calls / 16;
              singleton_profile_reason = "completed-call profile";
            }
          }
        }
        if (scan && counts.valid && counts.taken > 0 && counts.not_taken == 0) {
          // The stub also handles a negative first byte. Avoid a redundant
          // load/branch when the mature profile has only observed positives.
          check_first_scan_byte = false;
          log_debug(jeandle)("scan_profile: bci=%d positives=%u negatives=%u; use stub",
                             bci, counts.taken, counts.not_taken);
        } else if (!scan && counts.valid && counts.not_taken > 0 &&
                   counts.taken == 0 &&
                   !_interp->too_many_traps(target, bci, Deoptimization::Reason_unstable_if)) {
          // Keep ordinary invocation/inlining so the bytecode parser can use
          // its existing unstable-if trap state and specialize short prefixes.
          log_debug(jeandle)("encoding_profile: %s.%s bci=%d successes=%u failures=%u; use bytecodes",
                             target->holder()->name()->as_utf8(), target->name()->as_utf8(),
                             bci, counts.taken, counts.not_taken);
          return false;
        }
      }
    }
  }
  if (!predicate && !scan) {
    log_debug(jeandle)("encoding_singleton_profile: %s.%s caller=%s.%s@%d calls=" UINT64_FORMAT
                       " visits=" UINT64_FORMAT " reason=%s; %s",
                       _target->holder()->name()->as_utf8(), _target->name()->as_utf8(),
                       _interp->_method->holder()->name()->as_utf8(), _interp->_method->name()->as_utf8(),
                       _interp->_bytecodes.cur_bci(),
                       singleton_calls, singleton_visits, singleton_profile_reason,
                       single_encoding_character ? "use singleton" : "use original");
  }

  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::BasicBlock* slow = nullptr;
  auto guard = [&](llvm::Value* failure) {
    if (slow == nullptr) {
      slow = llvm::BasicBlock::Create(*_interp->_context, "character_fallback", _interp->_llvm_func);
    }
    generate_guard(failure, slow, PROB_MIN);
  };
  llvm::Value* result;
  llvm::BasicBlock* done = nullptr;
  llvm::BasicBlock* empty = nullptr;
  llvm::BasicBlock* rejected = nullptr;
  llvm::BasicBlock* single = nullptr;
  if (predicate) {
    llvm::Value* ch = args[0];
    if (!digit) {
      // The property tables index (char) ch, including wrapped int inputs.
      ch = b.CreateAnd(ch, b.getInt32(0xffff));
      guard(b.CreateICmpUGT(ch, b.getInt32(255)));
    }
    result = lower_character_predicate(id, ch);
  } else {
    llvm::Value* count = args[scan ? 2 : 4];
    done = llvm::BasicBlock::Create(*_interp->_context, "character_done", _interp->_llvm_func);
    llvm::BasicBlock* nonempty = llvm::BasicBlock::Create(*_interp->_context, "character_nonempty", _interp->_llvm_func);
    empty = b.GetInsertBlock();
    llvm::Value* no_access = scan ? b.CreateICmpEQ(count, b.getInt32(0))
                                 : b.CreateICmpSLE(count, b.getInt32(0));
    b.CreateCondBr(no_access, done, nonempty);
    b.SetInsertPoint(nonempty);
    if (scan) {
      guard(b.CreateICmpSLT(count, b.getInt32(0)));
    }
    auto array_length = [&](llvm::Value* array, bool utf16_bytes) {
      guard(b.CreateIsNull(array));
      llvm::Value* length = _interp->call_java_op("jeandle.arraylength", {array});
      if (utf16_bytes) {
        length = b.CreateLShr(length, b.getInt32(1));
      }
      return length;
    };
    auto range = [&](llvm::Value* length, llvm::Value* offset) {
      guard(b.CreateICmpSLT(offset, b.getInt32(0)));
      llvm::Value* limit = b.CreateAdd(b.CreateZExt(offset, b.getInt64Ty()), b.CreateZExt(count, b.getInt64Ty()));
      guard(b.CreateICmpUGT(limit, b.CreateZExt(length, b.getInt64Ty())));
    };
    const bool src_bytes = id == vmIntrinsics::_encodeByteISOArray;
    llvm::Value* src_length = array_length(args[0], src_bytes);
    if (!scan) {
      // The bytecodes read the first source character before inspecting the
      // destination or the rest of the range. An unmappable character returns
      // zero even when those later arguments would be invalid.
      guard(b.CreateICmpUGE(args[1], src_length));
      llvm::Value* first;
      if (src_bytes) {
        llvm::CallInst* loaded = _interp->call_java_op("jeandle.string_getchar", {args[0], args[1]});
        loaded->setDoesNotThrow();
        const CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ};
        annotate_call(loaded, attrs);
        apply_memory_attr(loaded, attrs);
        first = loaded;
      } else {
        llvm::Value* data = array_element0_pointer(args[0], T_CHAR, "character_source");
        llvm::Value* address = b.CreateGEP(b.getInt16Ty(), data, b.CreateZExt(args[1], b.getInt64Ty()));
        llvm::LoadInst* loaded = b.CreateAlignedLoad(b.getInt16Ty(), address, llvm::Align(2));
        loaded->setAtomic(llvm::AtomicOrdering::Unordered);
        first = loaded;
      }
      rejected = b.GetInsertBlock();
      llvm::BasicBlock* encodable = llvm::BasicBlock::Create(*_interp->_context, "character_encodable", _interp->_llvm_func);
      b.CreateCondBr(b.CreateICmpUGT(first, b.getInt16(id == vmIntrinsics::_encodeAsciiArray ? 127 : 255)), done, encodable);
      b.SetInsertPoint(encodable);

      if (single_encoding_character) {
        // One character needs only the already validated source value. Reading
        // it before the byte store also permits overlapping same-array ranges.
        llvm::BasicBlock* one = llvm::BasicBlock::Create(*_interp->_context, "character_single", _interp->_llvm_func);
        llvm::BasicBlock* bulk = llvm::BasicBlock::Create(*_interp->_context, "character_bulk", _interp->_llvm_func);
        b.CreateCondBr(b.CreateICmpEQ(count, b.getInt32(1)), one, bulk);
        b.SetInsertPoint(one);
        guard(b.CreateICmpUGE(args[3], array_length(args[2], false)));
        llvm::Value* data = array_element0_pointer(args[2], T_BYTE, "character_destination");
        llvm::Value* address = b.CreateGEP(b.getInt8Ty(), data, b.CreateZExt(args[3], b.getInt64Ty()));
        llvm::StoreInst* stored = b.CreateAlignedStore(b.CreateTrunc(first, b.getInt8Ty()), address, llvm::Align(1));
        stored->setAtomic(llvm::AtomicOrdering::Unordered);
        single = b.GetInsertBlock();
        b.CreateBr(done);
        b.SetInsertPoint(bulk);
      }
    }
    range(src_length, args[1]);
    if (check_first_scan_byte) {
      // Validate the whole range before this early return: off + count may
      // overflow in the bytecodes, in which case the loop need not enter.
      llvm::Value* data = array_element0_pointer(args[0], T_BYTE, "character_source");
      llvm::Value* address = b.CreateGEP(b.getInt8Ty(), data, b.CreateZExt(args[1], b.getInt64Ty()));
      llvm::LoadInst* first = b.CreateAlignedLoad(b.getInt8Ty(), address, llvm::Align(1));
      first->setAtomic(llvm::AtomicOrdering::Unordered);
      rejected = b.GetInsertBlock();
      llvm::BasicBlock* positive = llvm::BasicBlock::Create(*_interp->_context, "character_positive", _interp->_llvm_func);
      b.CreateCondBr(b.CreateICmpSLT(first, b.getInt8(0)), done, positive);
      b.SetInsertPoint(positive);
    }
    if (!scan) {
      range(array_length(args[2], false), args[3]);
      if (src_bytes) {
        // Keep the generic alias guard small for surrounding loop optimizations.
        // Known same-array copies can use the intrinsic when their byte ranges
        // are disjoint; overlapping width-changing copies must execute in order.
        if (args[0] != args[2]) {
          guard(b.CreateICmpEQ(args[0], args[2]));
        } else {
          llvm::Value* src_begin = b.CreateShl(b.CreateZExt(args[1], b.getInt64Ty()), 1);
          llvm::Value* src_end = b.CreateAdd(src_begin, b.CreateShl(b.CreateZExt(count, b.getInt64Ty()), 1));
          llvm::Value* dst_begin = b.CreateZExt(args[3], b.getInt64Ty());
          llvm::Value* dst_end = b.CreateAdd(dst_begin, b.CreateZExt(count, b.getInt64Ty()));
          llvm::Value* overlap = b.CreateAnd(b.CreateICmpULT(src_begin, dst_end),
                                           b.CreateICmpULT(dst_begin, src_end));
          guard(overlap);
        }
      }
      args.push_back(b.getInt1(src_bytes));
      args.push_back(b.getInt1(id == vmIntrinsics::_encodeAsciiArray));
    }
    const CallSiteAttributeMetadata attrs = {CTRL_NONE, static_cast<uint16_t>(MEM_READ | (scan ? 0 : MEM_WRITE))};
    llvm::CallBase* call = _interp->call_java_op(op, args);
    call->setDoesNotThrow();
    if (short_encoding_prefix) {
      call->setMetadata("jeandle.character.short-prefix", llvm::MDNode::get(*_interp->_context, {}));
    }
    annotate_call(call, attrs);
    apply_memory_attr(call, attrs);
    result = call;
  }

  // Deoptimization must see the original invoke arguments before any stores.
  if (slow != nullptr) {
    _interp->uncommon_trap(Deoptimization::Reason_intrinsic, Deoptimization::Action_maybe_recompile, slow);
  }
  for (int i = nargs - 1; i >= 0; --i) {
    _interp->_jvm->pop(JeandleType::actual2computational(sig->type_at(i)->basic_type()));
  }
  if (predicate) {
    _interp->_jvm->apop();
  }
  if (done != nullptr) {
    llvm::BasicBlock* last = b.GetInsertBlock();
    b.CreateBr(done);
    b.SetInsertPoint(done);
    llvm::PHINode* merged = b.CreatePHI(b.getInt32Ty(), 2 + (rejected != nullptr) + (single != nullptr), "character_result");
    merged->addIncoming(b.getInt32(0), empty);
    if (rejected != nullptr) {
      merged->addIncoming(b.getInt32(0), rejected);
    }
    if (single != nullptr) {
      merged->addIncoming(b.getInt32(1), single);
    }
    merged->addIncoming(result, last);
    result = merged;
  }
  _interp->_jvm->ipush(result);
  _interp->_block->set_tail_llvm_block(b.GetInsertBlock());
  return true;
}
