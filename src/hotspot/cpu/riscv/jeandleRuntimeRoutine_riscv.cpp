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
#include "jeandle/jeandleRuntimeRoutine.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "runtime/interfaceSupport.inline.hpp"
#include "utilities/debug.hpp"

#define __ masm->

// When a Jeandle compiled method throwing an exception, patch its return address to exceptional_return blob.
JRT_LEAF(void, JeandleRuntimeRoutine::install_exceptional_return(oopDesc* exception, JavaThread* current))
  assert(oopDesc::is_oop(exception), "must be a valid oop");
  RegisterMap r_map(current,
                    RegisterMap::UpdateMap::skip,
                    RegisterMap::ProcessFrames::include,
                    RegisterMap::WalkContinuation::skip);
  frame exception_frame = current->last_frame().sender(&r_map);
  CodeBlob* exception_code = exception_frame.cb();
  guarantee(exception_code != nullptr && exception_code->is_compiled_by_jeandle(),
            "install_exceptional_return must be jumped from jeandle compiled method");

  intptr_t* sender_sp = exception_frame.unextended_sp() + exception_code->frame_size();

  address* return_address = (address*)(sender_sp - 1);

  current->set_exception_pc(*return_address);
  current->set_exception_oop(exception);

  // Change the return address to exceptional return blob.
  *return_address = _routine_entry[_exceptional_return];
JRT_END

// When a Jeandle C routine throwing an exception, patch its return address to exceptional_return blob.
JRT_LEAF(void, JeandleRuntimeRoutine::install_exceptional_return_for_call_vm())
  JavaThread* current = JavaThread::current();
  assert(oopDesc::is_oop(current->pending_exception()), "must be a valid oop");
  frame routine_frame = current->last_frame();
  CodeBlob* routine_code = routine_frame.cb();
  guarantee(routine_code != nullptr, "routine_code must not be null");

  intptr_t* routine_sp = routine_frame.unextended_sp() + routine_code->frame_size();

  address* return_address = (address*)(routine_sp - 1);

  current->set_exception_pc(*return_address);
  current->set_exception_oop(current->pending_exception());
  current->clear_pending_exception();

  // Change the return address to exceptional return blob.
  *return_address = _routine_entry[_exceptional_return];
JRT_END

// When a Jeandle compiled method throwing an exception, its return address
// will be patched to this blob. Here we find the right exception handler,
// then jump to.
// The exception oop and the exception pc have been set by
// JeandleRuntimeRoutine::install_exceptional_return.
// On exit, we have exception oop in x10 and exception pc in x13.
void JeandleRuntimeRoutine::generate_exceptional_return() {

  // Allocate space for the code
  ResourceMark rm;
  // Setup code generation tools
  CodeBuffer buffer(_exceptional_return, 1024, 512);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  const Register retval = x10;

  // Results:
  const Register exception_oop = x10;
  const Register exception_pc  = x13;

  address start = __ pc();

  // Get the exception pc
  __ ld(exception_pc, Address(xthread, JavaThread::exception_pc_offset()));

  // Push the exception pc as return address. (for stack unwinding)
  __ push_reg(RegSet::of(exception_pc, fp), sp);

  address frame_complete = __ pc();

  {
    Label retaddr;
    __ set_last_Java_frame(sp, noreg, retaddr, t0);
    __ addi(c_rarg0, xthread, 0);
    __ la(t1, RuntimeAddress(CAST_FROM_FN_PTR(address, JeandleRuntimeRoutine::get_exception_handler)));
    __ jal(t1);
    __ bind(retaddr);
  }

  OopMapSet* oop_maps = new OopMapSet();

  oop_maps->add_gc_map(__ pc() - start, new OopMap(4 /* frame_size in slot_size(4 bytes) */, 0));

  __ reset_last_Java_frame(false);

  // Now the exception handler is in retval.
  __ mv(t1, retval);

  // Move the exception oop to x10. Exception handler will use this.
  __ ld(exception_oop, Address(xthread, JavaThread::exception_oop_offset()));

  // Clear the exception oop so GC no longer processes it as a root.
  __ sd(zr, Address(xthread, JavaThread::exception_oop_offset()));

  // For not confusing exception handler, clear the exception pc.
  __ sd(zr, Address(xthread, JavaThread::exception_pc_offset()));

  // Pop the exception pc to x13. Exception handler will use this.
  __ pop_reg(RegSet::of(exception_pc, fp), sp);

  // Jump to the exception handler.
  __ jal(t1);

  // Make sure all code is generated
  masm->flush();

  RuntimeStub* rs = RuntimeStub::new_runtime_stub(_exceptional_return,
                                                  &buffer,
                                                  frame_complete - start,
                                                  2 /* frame size */,
                                                  oop_maps,
                                                  false);

  _routine_entry[_exceptional_return] = rs->entry_point();
}

// Exception handler for Jeandle compiled method.
// At the entry of exception handler, we already have exception oop in x10 and exception pc in x13.
// What we need to do is to find the right landingpad according to the exception pc, then jump into it.
void JeandleRuntimeRoutine::generate_exception_handler() {
  // Allocate space for the code
  ResourceMark rm;
  // Setup code generation tools
  CodeBuffer buffer(_exception_handler, 1024, 512);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  const Register retval = x10;

  // incoming parameters
  const Register exception_oop = x10;
  const Register exception_pc  = x13;

  address start = __ pc();

  // Push the exception pc as return address. (for stack unwinding)
  __ push_reg(RegSet::of(exception_pc, fp), sp);

  // Set exception oop and exception pc
  __ sd(exception_oop, Address(xthread, JavaThread::exception_oop_offset()));
  __ sd(exception_pc, Address(xthread, JavaThread::exception_pc_offset()));

  address frame_complete = __ pc();

  {
    Label retaddr;
    __ set_last_Java_frame(sp, noreg, retaddr, t0);
    __ addi(c_rarg0, xthread, 0);
    __ la(t1, RuntimeAddress(CAST_FROM_FN_PTR(address, JeandleRuntimeRoutine::search_landingpad)));
    __ jal(t1);
    __ bind(retaddr);
  }

  OopMapSet* oop_maps = new OopMapSet();

  oop_maps->add_gc_map(__ pc() - start, new OopMap(4 /* frame_size in slot_size(4 bytes) */, 0));

  __ reset_last_Java_frame(false);

  // Clear the exception pc.
  __ sd(zr, Address(xthread, JavaThread::exception_pc_offset()));

  // Pop the frame pointer and the exception pc.
  __ pop_reg(RegSet::of(exception_pc, fp), sp);

  // Jump to the landingpad.
  __ jal(retval);

  // Make sure all code is generated
  masm->flush();

  RuntimeStub* rs = RuntimeStub::new_runtime_stub(_exception_handler,
                                                  &buffer,
                                                  frame_complete - start,
                                                  2 /* frame size */,
                                                  oop_maps,
                                                  false);

  _routine_entry[_exception_handler] = rs->entry_point();
}

void JeandleRuntimeRoutine::generate_deopt_blob() {
  _routine_entry[_deopt_blob] = SharedRuntime::deopt_blob()->unpack();
}

// Clear a variable number of HeapWords using the C calling convention:
//   x10: HeapWord-aligned base
//   x11: i32 HeapWord count
//
// Unlike C2's zero_blocks stub, this routine also clears the tail because an
// LLVM call cannot consume adjusted argument registers after returning.
void JeandleRuntimeRoutine::generate_zero_heap_words_stub() {
  ResourceMark rm;
  CodeBuffer buffer(_zero_heap_words_stub, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  const Register base = c_rarg0;
  const Register cnt = c_rarg1;
  const Register tmp1 = t0;
  const Register tmp2 = t1;

  address start = __ pc();

  // The C ABI argument is i32. Clear the unspecified upper bits before using
  // the count in 64-bit address arithmetic and loop control.
  __ zero_extend(cnt, cnt, 32);

  if (UseRVV && !UseBlockZeroing) {
    // Keep RVV registers local to the leaf stub, as in C2's clear_array_v.
    Label loop;
    __ vsetvli(tmp1, cnt, Assembler::e64, Assembler::m4);
    __ vxor_vv(v4, v4, v4);
    __ bind(loop);
    __ vsetvli(tmp1, cnt, Assembler::e64, Assembler::m4);
    __ vse64_v(v4, base);
    __ sub(cnt, cnt, tmp1);
    __ shadd(base, tmp1, base, tmp2, LogBytesPerWord);
    __ bnez(cnt, loop);
  } else {
    Label done;

    if (UseBlockZeroing) {
      // Ensure count >= 2*CacheLineSize so that it still deserves a cbo.zero
      // after alignment.
      Label small;
      int low_limit = MAX2(2 * CacheLineSize, BlockZeroingLowLimit) / wordSize;
      __ mv(tmp1, low_limit);
      __ blt(cnt, tmp1, small);
      __ zero_dcache_blocks(base, cnt, tmp1, tmp2);
      __ bind(small);
    }

    {
      // Clear the remaining blocks.
      Label loop;
      __ mv(tmp1, MacroAssembler::zero_words_block_size);
      __ blt(cnt, tmp1, done);
      __ bind(loop);
      for (int i = 0; i < MacroAssembler::zero_words_block_size; i++) {
        __ sd(zr, Address(base, i * wordSize));
      }
      __ add(base, base, MacroAssembler::zero_words_block_size * wordSize);
      __ sub(cnt, cnt, MacroAssembler::zero_words_block_size);
      __ bge(cnt, tmp1, loop);
      __ bind(done);
    }

    // Unlike C2's zero_blocks stub, clear the tail here as well because the C
    // ABI call cannot return the adjusted base and count in its arguments.
    for (int i = MacroAssembler::zero_words_block_size >> 1; i > 1; i >>= 1) {
      Label l;
      __ test_bit(tmp1, cnt, exact_log2(i));
      __ beqz(tmp1, l);
      for (int j = 0; j < i; j++) {
        __ sd(zr, Address(base, j * wordSize));
      }
      __ addi(base, base, i * wordSize);
      __ bind(l);
    }
    {
      Label l;
      __ test_bit(tmp1, cnt, 0);
      __ beqz(tmp1, l);
      __ sd(zr, Address(base, 0));
      __ bind(l);
    }
  }

  __ ret();
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _zero_heap_words_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_zero_heap_words_stub] = entry;
  _gc_leaf_routines.insert(entry);
}

// C ABI: (UTF16 source, Latin1 destination, i32 count) -> count or zero.
void JeandleRuntimeRoutine::generate_string_compress_stub() {
  generate_character_encoding_stub(_string_compress_stub, false, false);
}

void JeandleRuntimeRoutine::generate_encode_iso_array_stub() {
  generate_character_encoding_stub(_encode_iso_array_stub, false, true);
}

void JeandleRuntimeRoutine::generate_encode_ascii_array_stub() {
  generate_character_encoding_stub(_encode_ascii_array_stub, true, true);
}

void JeandleRuntimeRoutine::generate_character_encoding_stub(const char* name, bool ascii, bool return_prefix) {
  ResourceMark rm;
  CodeBuffer buffer(name, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register dst = c_rarg1;
  const Register count = c_rarg2;
  const Register original_count = c_rarg3;
  Label success, failure, done;
  address start = __ pc();

  __ zero_extend(count, count, 32);
  __ mv(original_count, count);
  __ beqz(count, success);
  if (UseRVV) {
    Label vector_loop;
    __ mv(t1, ascii ? 127 : 255);
    __ bind(vector_loop);
    __ vsetvli(t0, count, Assembler::e16, Assembler::m2);
    __ vle16_v(v2, src);
    __ vmsgtu_vx(v1, v2, t1);
    __ vfirst_m(t2, v1);
    // Commit only the active lanes before the first invalid character.
    __ vmsbf_m(v0, v1);
    __ vsetvli(t0, count, Assembler::e8);
    __ vncvt_x_x_w(v1, v2, Assembler::v0_t);
    __ vse8_v(v1, dst, Assembler::v0_t);
    if (return_prefix) {
      Label valid;
      __ bltz(t2, valid);
      __ sub(count, count, t2);
      __ j(failure);
      __ bind(valid);
    } else {
      __ bgez(t2, failure);
    }
    __ sub(count, count, t0);
    __ add(dst, dst, t0);
    __ shadd(src, t0, src, t2, 1);
    __ bnez(count, vector_loop);
  } else {
    Label scalar_loop;
    __ mv(t1, ascii ? 127 : 255);
    __ bind(scalar_loop);
    __ lhu(t0, Address(src));
    __ bltu(t1, t0, failure);
    __ sb(t0, Address(dst));
    __ addi(src, src, 2);
    __ addi(dst, dst, 1);
    __ addi(count, count, -1);
    __ bnez(count, scalar_loop);
  }
  __ bind(success);
  __ mv(c_rarg0, original_count);
  __ j(done);
  __ bind(failure);
  if (return_prefix) {
    __ sub(c_rarg0, original_count, count);
  } else {
    __ mv(c_rarg0, zr);
  }
  __ bind(done);
  __ ret();
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      name, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[name] = entry;
  _gc_leaf_routines.insert(entry);
}

void JeandleRuntimeRoutine::generate_count_positives_stub() {
  ResourceMark rm;
  CodeBuffer buffer(_count_positives_stub, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register count = c_rarg1;
  address start = __ pc();
  Label negative, done;
  __ zero_extend(count, count, 32);
  __ mv(t3, zr);
  __ beqz(count, done);
  if (UseRVV) {
    Label loop;
    __ bind(loop);
    __ vsetvli(t0, count, Assembler::e8);
    __ vle8_v(v1, src);
    __ vmslt_vx(v0, v1, zr);
    __ vfirst_m(t1, v0);
    __ bgez(t1, negative);
    __ add(t3, t3, t0);
    __ add(src, src, t0);
    __ sub(count, count, t0);
    __ bnez(count, loop);
  } else {
    Label loop;
    __ bind(loop);
    __ lb(t0, Address(src));
    __ bltz(t0, done);
    __ addi(t3, t3, 1);
    __ addi(src, src, 1);
    __ addi(count, count, -1);
    __ bnez(count, loop);
  }
  __ bind(done);
  __ mv(c_rarg0, t3);
  __ ret();
  if (UseRVV) {
    __ bind(negative);
    __ add(t3, t3, t1);
    __ j(done);
  }
  masm->flush();
  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _count_positives_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_count_positives_stub] = entry;
  _gc_leaf_routines.insert(entry);
}

// C ABI: (Latin1 source, UTF16 destination, i32 count) -> void.
void JeandleRuntimeRoutine::generate_string_inflate_stub() {
  ResourceMark rm;
  CodeBuffer buffer(_string_inflate_stub, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register dst = c_rarg1;
  const Register count = c_rarg2;
  Label done;
  address start = __ pc();

  __ zero_extend(count, count, 32);
  __ beqz(count, done);
  if (UseRVV) {
    Label vector_loop;
    __ bind(vector_loop);
    __ vsetvli(t1, count, Assembler::e8, Assembler::m2);
    __ vle8_v(v6, src);
    __ vsetvli(t0, count, Assembler::e16, Assembler::m4);
    __ vzext_vf2(v4, v6);
    __ vse16_v(v4, dst);
    __ sub(count, count, t1);
    __ add(src, src, t1);
    __ shadd(dst, t1, dst, t0, 1);
    __ bnez(count, vector_loop);
  } else {
    Label scalar_loop;
    __ bind(scalar_loop);
    __ lbu(t0, Address(src));
    __ sh(t0, Address(dst));
    __ addi(src, src, 1);
    __ addi(dst, dst, 2);
    __ addi(count, count, -1);
    __ bnez(count, scalar_loop);
  }
  __ bind(done);
  __ ret();
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _string_inflate_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_string_inflate_stub] = entry;
  _gc_leaf_routines.insert(entry);
}

// Base64 decoding keeps using the shared StubRoutines::base64_decodeBlock.
bool JeandleRuntimeRoutine::base64_decode_stub_selected() { return false; }

void JeandleRuntimeRoutine::generate_base64_decode_stub() {}
