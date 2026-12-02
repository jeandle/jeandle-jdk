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

#include "jeandle/jeandleRuntimeRoutine.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "asm/macroAssembler.hpp"
#include "asm/macroAssembler.inline.hpp"
#include "code/codeBlob.hpp"
#include "memory/resourceArea.hpp"
#include "oops/oopsHierarchy.hpp"
#include "runtime/frame.hpp"
#include "runtime/interfaceSupport.inline.hpp"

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
  guarantee(exception_code != nullptr && exception_code->is_compiled_by_jeandle(), "install_exceptional_return must be jumped from jeandle compiled method");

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
// On exit, we have exception oop in rax and exception pc in rdx.
void JeandleRuntimeRoutine::generate_exceptional_return() {
  // Allocate space for the code
  ResourceMark rm;
  // Setup code generation tools
  CodeBuffer buffer(_exceptional_return, 1024, 512);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  address start = __ pc();

#ifdef ASSERT
  __ check_stack_alignment(rsp, "stack not aligned in Jeandle exceptional return");
#endif

  // Get the exception pc
  __ movptr(rax, Address(r15_thread, JavaThread::exception_pc_offset()));

  // Push the exception pc as return address. (for stack unwinding)
  __ push(rax);

  // rbp is an implicitly saved callee saved register (i.e., the calling
  // convention will save/restore it in the prolog/epilog).
  __ push(rbp);

  address frame_complete = __ pc();

  __ set_last_Java_frame(noreg, noreg, nullptr, rscratch1);

  __ mov(c_rarg0, r15_thread);
  __ call(RuntimeAddress(CAST_FROM_FN_PTR(address, JeandleRuntimeRoutine::get_exception_handler)));

  OopMapSet* oop_maps = new OopMapSet();

  oop_maps->add_gc_map(__ pc() - start, new OopMap(4 /* frame_size in slot_size(4 bytes) */, 0));

  __ reset_last_Java_frame(false);

  // Now the exception handler is in rax.
  __ mov(r10, rax);

  // Move the exception oop to rax. Exception handler will use this.
  __ movptr(rax, Address(r15_thread, JavaThread::exception_oop_offset()));

  // Clear the exception oop so GC no longer processes it as a root.
  __ movptr(Address(r15_thread, JavaThread::exception_oop_offset()), NULL_WORD);

  // For not confusing exception handler, clear the exception pc.
  __ movptr(Address(r15_thread, JavaThread::exception_pc_offset()), NULL_WORD);

  __ pop(rbp);

  // Pop the exception pc to rdx. Exception handler will use this.
  __ pop(rdx);

  // Jump to the exception handler.
  __ jmp(r10);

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
// At the entry of exception handler, we already have exception oop in rax and exception pc in rdx.
// What we need to do is to find the right landingpad according to the exception pc, then jump into it.
void JeandleRuntimeRoutine::generate_exception_handler() {
  // Allocate space for the code
  ResourceMark rm;
  // Setup code generation tools
  CodeBuffer buffer(_exception_handler, 1024, 512);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  address start = __ pc();

#ifdef ASSERT
  __ check_stack_alignment(rsp, "stack not aligned in Jeandle exceptional handler");
#endif

  // Push the exception pc as return address. (for stack unwinding)
  __ push(rdx);

  // rbp is an implicitly saved callee saved register (i.e., the calling
  // convention will save/restore it in the prolog/epilog).
  __ push(rbp);

  // Set exception oop and exception pc
  __ movptr(Address(r15_thread, JavaThread::exception_oop_offset()),rax);
  __ movptr(Address(r15_thread, JavaThread::exception_pc_offset()), rdx);

  address frame_complete = __ pc();

  __ set_last_Java_frame(noreg, noreg, nullptr, rscratch1);

  __ mov(c_rarg0, r15_thread);
  __ call(RuntimeAddress(CAST_FROM_FN_PTR(address, JeandleRuntimeRoutine::search_landingpad)));

  OopMapSet* oop_maps = new OopMapSet();

  oop_maps->add_gc_map(__ pc() - start, new OopMap(4 /* frame_size in slot_size(4 bytes) */, 0));

  __ reset_last_Java_frame(false);

  // Clear the exception pc.
  __ movptr(Address(r15_thread, JavaThread::exception_pc_offset()), NULL_WORD);

  __ pop(rbp);

  __ pop(rdx);

  // Jump to the landingpad.
  __ jmp(rax);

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

// Clear a variable number of HeapWords using the C calling convention.
// MacroAssembler::clear_mem implements C2's small-store, REP STOS, and
// vectorized strategies, but requires base/count in rdi/rcx.
void JeandleRuntimeRoutine::generate_zero_heap_words_stub() {
  ResourceMark rm;
  CodeBuffer buffer(_zero_heap_words_stub, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  address start = __ pc();

  assert(c_rarg0 == rdi && c_rarg1 == rsi, "unexpected C calling convention");

  // clear_mem requires the count in rcx. The public signature uses i32, so
  // movl also clears the upper count bits before 64-bit loop control.
  __ movl(rcx, c_rarg1);

  __ clear_mem(rdi, rcx, rax, xmm0, false,
               UseAVX > 2 ? k1 : knoreg);

  __ ret(0);
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _zero_heap_words_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_zero_heap_words_stub] = entry;
  _gc_leaf_routines.insert(entry);
}

// C ABI: (UTF16 source, Latin1 destination, i32 count) -> count or zero.
// SIMD blocks are committed only after validation. Dirty blocks preserve
// exactly the legal prefix before the first unencodable character.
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
  CodeBuffer buffer(name, 2048, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register dst = c_rarg1;
  const Register count = c_rarg2;
  // c_rarg3 stays distinct from count under both x64 calling conventions;
  // a fixed register choice would alias c_rarg2 on Windows.
  const Register original_count = c_rarg3;
  const int invalid_mask = ascii ? 0xff80 : 0xff00;
  const bool avx2 = UseAVX >= 2 && MaxVectorSize >= 32;
  const bool simd = avx2 || (UseSSE42Intrinsics && MaxVectorSize >= 16);
  Label vector16, vector8, commit8, dirty32, dirty16, dirty8, scalar, scalar_loop, success, failure, done;
  address start = __ pc();

  __ movl(original_count, count);
  if (avx2) {
    Label vector_loop;
    __ cmpl(count, 8);
    __ jcc(Assembler::less, scalar);
    __ movl(rax, invalid_mask);
    __ movdl(xmm3, rax);
    __ vpbroadcastw(xmm3, xmm3, Assembler::AVX_256bit);
    __ bind(vector_loop);
    __ cmpl(count, 32);
    __ jcc(Assembler::less, vector16);
    __ vmovdqu(xmm0, Address(src, 0));
    __ vmovdqu(xmm1, Address(src, 32));
    __ vpor(xmm2, xmm0, xmm1, Assembler::AVX_256bit);
    __ vptest(xmm2, xmm3, Assembler::AVX_256bit);
    __ jcc(Assembler::notZero, dirty32);
    __ vpackuswb(xmm0, xmm0, xmm1, Assembler::AVX_256bit);
    // Packing is local to 128-bit lanes; restore source character order.
    __ vpermq(xmm0, xmm0, 0xd8, Assembler::AVX_256bit);
    __ vmovdqu(Address(dst, 0), xmm0);
    __ addptr(src, 64);
    __ addptr(dst, 32);
    __ subl(count, 32);
    __ jmp(vector_loop);
    __ bind(vector16);
    __ cmpl(count, 16);
    __ jcc(Assembler::less, vector8);
    __ vmovdqu(xmm0, Address(src, 0));
    __ vptest(xmm0, xmm3, Assembler::AVX_256bit);
    __ jcc(Assembler::notZero, dirty16);
    __ vpackuswb(xmm0, xmm0, xmm0, Assembler::AVX_256bit);
    __ vpermq(xmm0, xmm0, 0xd8, Assembler::AVX_256bit);
    __ movdqu(Address(dst, 0), xmm0);
    __ addptr(src, 32);
    __ addptr(dst, 16);
    __ subl(count, 16);
  } else if (simd) {
    Label vector_loop;
    __ cmpl(count, 8);
    __ jcc(Assembler::less, scalar);
    __ movl(rax, invalid_mask | (static_cast<uint32_t>(invalid_mask) << 16));
    __ movdl(xmm3, rax);
    __ pshufd(xmm3, xmm3, 0);
    __ bind(vector_loop);
    __ cmpl(count, 16);
    __ jcc(Assembler::less, vector8);
    __ movdqu(xmm0, Address(src, 0));
    __ movdqu(xmm1, Address(src, 16));
    __ movdqu(xmm2, xmm0);
    __ por(xmm2, xmm1);
    __ ptest(xmm2, xmm3);
    __ jcc(Assembler::notZero, dirty16);
    __ packuswb(xmm0, xmm1);
    __ movdqu(Address(dst, 0), xmm0);
    __ addptr(src, 32);
    __ addptr(dst, 16);
    __ subl(count, 16);
    __ jmp(vector_loop);
  }

  if (simd) {
    __ bind(vector8);
    __ cmpl(count, 8);
    __ jcc(Assembler::less, scalar);
    __ movdqu(xmm0, Address(src, 0));
    if (UseAVX > 0) {
      __ vptest(xmm0, xmm3, Assembler::AVX_128bit);
    } else {
      __ ptest(xmm0, xmm3);
    }
    __ jcc(Assembler::notZero, dirty8);
    __ bind(commit8);
    // Commit exactly eight bytes only after validating all eight words.
    if (UseAVX > 0) {
      __ vpackuswb(xmm0, xmm0, xmm0, Assembler::AVX_128bit);
    } else {
      __ packuswb(xmm0, xmm0);
    }
    __ movq(Address(dst, 0), xmm0);
    __ addptr(src, 16);
    __ addptr(dst, 8);
    __ subl(count, 8);
    __ jmp(vector8);
  }

  __ bind(scalar);
  __ testl(count, count);
  __ jcc(Assembler::zero, success);
  // Keep the validity comparison and its branch within a decode block.
  __ align(16);
  __ bind(scalar_loop);
  __ load_unsigned_short(rax, Address(src, 0));
  __ cmpl(rax, ascii ? 127 : 255);
  __ jcc(Assembler::above, failure);
  __ movb(Address(dst, 0), rax);
  __ addptr(src, 2);
  __ addptr(dst, 1);
  __ subl(count, 1);
  __ jcc(Assembler::notZero, scalar_loop);
  __ bind(success);
  __ movl(rax, original_count);
  __ jmp(done);
  __ bind(failure);
  if (return_prefix) {
    __ movl(rax, original_count);
    __ subl(rax, count);
  } else {
    __ xorl(rax, rax);
  }
  __ bind(done);
  if (UseAVX > 0) {
    __ vzeroupper();
  }
  __ ret(0);

  // The first eight words are still in xmm0. Locate the first invalid word
  // and commit only the valid prefix without rereading it one word at a time.
  if (simd) {
    __ bind(dirty8);
    __ movdl(rax, xmm0);
    __ testl(rax, invalid_mask);
    __ jcc(Assembler::notZero, failure);
    if (UseAVX > 0) {
      __ vpand(xmm1, xmm0, xmm3, Assembler::AVX_128bit);
      __ vpxor(xmm2, xmm2, xmm2, Assembler::AVX_128bit);
      __ vpcmpeqw(xmm1, xmm1, xmm2, Assembler::AVX_128bit);
      __ vpmovmskb(rax, xmm1, Assembler::AVX_128bit);
      __ vpackuswb(xmm0, xmm0, xmm0, Assembler::AVX_128bit);
    } else {
      __ movdqu(xmm1, xmm0);
      __ pand(xmm1, xmm3);
      __ pxor(xmm2, xmm2);
      __ pcmpeqw(xmm1, xmm2);
      __ pmovmskb(rax, xmm1);
      __ packuswb(xmm0, xmm0);
    }
    __ notl(rax);
    __ andl(rax, 0xffff);
    __ bsfl(rax, rax);
    __ shrl(rax, 1);
    if (return_prefix) {
      __ subl(count, rax);
    }
    __ movq(r11, xmm0);
    Label prefix2, prefix1;
    __ testl(rax, 4);
    __ jcc(Assembler::zero, prefix2);
    __ movl(Address(dst, 0), r11);
    __ shrq(r11, 32);
    __ addptr(dst, 4);
    __ bind(prefix2);
    __ testl(rax, 2);
    __ jcc(Assembler::zero, prefix1);
    __ movw(Address(dst, 0), r11);
    __ shrq(r11, 16);
    __ addptr(dst, 2);
    __ bind(prefix1);
    __ testl(rax, 1);
    __ jcc(Assembler::zero, failure);
    __ movb(Address(dst, 0), r11);
    __ jmp(failure);
  }
  if (avx2) {
    __ bind(dirty32);
    __ vptest(xmm0, xmm3, Assembler::AVX_128bit);
    __ jcc(Assembler::notZero, dirty8);
    __ jmp(vector16);
  }
  if (simd) {
    __ bind(dirty16);
    if (UseAVX > 0) {
      __ vptest(xmm0, xmm3, Assembler::AVX_128bit);
    } else {
      __ ptest(xmm0, xmm3);
    }
    __ jcc(Assembler::notZero, dirty8);
    __ jmp(commit8);
  }
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      name, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[name] = entry;
  _gc_leaf_routines.insert(entry);
}

// Refine dirty blocks from their sign-bit mask so decoding resumes at the
// first negative byte without rescanning the positive lanes.
void JeandleRuntimeRoutine::generate_count_positives_stub() {
  ResourceMark rm;
  CodeBuffer buffer(_count_positives_stub, 1024, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register count = c_rarg1;
  const bool avx2 = UseAVX >= 2 && MaxVectorSize >= 32;
  const bool simd = UseSSE >= 2 && MaxVectorSize >= 16;
  Label vector16, scalar, loop4, tail2, tail1, dirty, dirty_word, dirty_avx, done;
  address start = __ pc();
  __ xorl(rax, rax);
  if (avx2) {
    Label loop32;
    __ cmpl(count, 32);
    __ jcc(Assembler::less, vector16);
    __ bind(loop32);
    __ vmovdqu(xmm0, Address(src));
    __ vpmovmskb(r10, xmm0, Assembler::AVX_256bit);
    __ testl(r10, r10);
    __ jcc(Assembler::notZero, dirty_avx);
    __ addptr(src, 32);
    __ subl(count, 32);
    __ addl(rax, 32);
    __ cmpl(count, 32);
    __ jcc(Assembler::greaterEqual, loop32);
    // Only paths that execute YMM instructions need upper-lane cleanup.
    __ vzeroupper();
  }
  __ bind(vector16);
  if (simd) {
    Label loop16;
    __ bind(loop16);
    __ cmpl(count, 16);
    __ jcc(Assembler::less, scalar);
    __ movdqu(xmm0, Address(src));
    __ pmovmskb(r10, xmm0);
    __ testl(r10, r10);
    __ jcc(Assembler::notZero, dirty);
    __ addptr(src, 16);
    __ subl(count, 16);
    __ addl(rax, 16);
    __ jmp(loop16);
  }
  __ bind(scalar);
  __ testl(count, count);
  __ jcc(Assembler::zero, done);
  __ cmpl(count, 4);
  __ jcc(Assembler::less, tail2);
  __ bind(loop4);
  __ movl(r10, Address(src));
  __ andl(r10, (int)0x80808080);
  __ jcc(Assembler::notZero, dirty_word);
  __ addptr(src, 4);
  __ subl(count, 4);
  __ addl(rax, 4);
  __ cmpl(count, 4);
  __ jcc(Assembler::greaterEqual, loop4);
  __ bind(tail2);
  __ testl(count, 2);
  __ jcc(Assembler::zero, tail1);
  __ movzwl(r10, Address(src));
  __ andl(r10, 0x8080);
  __ jcc(Assembler::notZero, dirty_word);
  __ addptr(src, 2);
  __ addl(rax, 2);
  __ bind(tail1);
  __ testl(count, 1);
  __ jcc(Assembler::zero, done);
  __ cmpb(Address(src), 0);
  __ jcc(Assembler::less, done);
  __ addl(rax, 1);
  __ bind(done);
  __ ret(0);
  __ bind(dirty_word);
  __ bsfl(r10, r10);
  __ shrl(r10, 3);
  __ addl(rax, r10);
  __ ret(0);
  if (simd) {
    __ bind(dirty);
    __ bsfl(r10, r10);
    __ addl(rax, r10);
    __ ret(0);
  }
  if (avx2) {
    __ bind(dirty_avx);
    __ bsfl(r10, r10);
    __ addl(rax, r10);
    __ vzeroupper();
    __ ret(0);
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
  CodeBuffer buffer(_string_inflate_stub, 2048, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);
  const Register src = c_rarg0;
  const Register dst = c_rarg1;
  const Register len = c_rarg2;
  // Scratch under both x64 calling conventions; never a C argument register.
  const Register tmp = r11;
  address start = __ pc();

  __ movl(len, len);
  __ byte_array_inflate(src, dst, len, xmm0, tmp,
                        VM_Version::supports_avx512vlbw() && VM_Version::supports_bmi2() ? k1 : knoreg);
  if (UseAVX > 0) {
    __ vzeroupper();
  }
  __ ret(0);
  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _string_inflate_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_string_inflate_stub] = entry;
  _gc_leaf_routines.insert(entry);
}

// C ABI (SysV): (byte[] src, i64 sp, i64 sl, byte[] dst, i64 dp, i64 isURL,
//     i64 isMIME) -> bytes written, the contract of
// StubRoutines::base64_decodeBlock. The arrays address element 0 and isMIME
// is the seventh argument, on the stack.
//
// Two kernels share one scalar tail. CPUs with AVX-512 VBMI run the shared
// stub's decoder (256-byte and 64-byte blocks, a masked final fragment); the
// others run the shared stub's AVX2 loop with a 32-character threshold. MIME
// input is not rejected up front: a block that holds a separator fails the
// validation and falls to the scalar tail, which stops at the first
// character it cannot decode, as the shared stub does for the whole input.
// The reported count is therefore unchanged while lines of at least 64 (VBMI)
// or 32 (AVX2) characters decode with the vector kernel.
//
// Java sizes the destination of decode(byte[]) with decodedOutLength, which
// counts every character for the other schemes but only the decoded
// characters of MIME input. The kernels therefore never store past the bytes
// they report for MIME input: the final AVX-512 fragment is masked and the
// AVX2 loop stores the 24 decoded bytes of a vector instead of the 32 bytes
// of the register. Non-MIME input keeps the AVX2 wide store, whose 8 extra
// bytes lie inside the destination and are overwritten by the following
// vector or the scalar tail. The AVX2 kernel leaves the atom holding
// terminal padding to the Java decoder. The lookup tables are generated
// under UseBASE64Intrinsics before this routine.

// The AVX-512 decoder needs BMI2 for bzhiq on top of VBMI and BW.
static bool base64_decode_vbmi_supported() {
  return VM_Version::supports_avx512_vbmi() && VM_Version::supports_avx512bw()
      && VM_Version::supports_bmi2();
}

bool JeandleRuntimeRoutine::base64_decode_stub_selected() {
#if defined(_WIN64)
  // The kernels read their seventh argument with the SysV ABI.
  return false;
#else
  return UseBASE64Intrinsics && (VM_Version::supports_avx2() || base64_decode_vbmi_supported());
#endif
}

void JeandleRuntimeRoutine::generate_base64_decode_stub() {
  if (!base64_decode_stub_selected()) {
    return;
  }

  ResourceMark rm;
  CodeBuffer buffer(_base64_decode_stub, 4096, 64);
  MacroAssembler* masm = new MacroAssembler(&buffer);

  const Register source = c_rarg0;
  const Register start_offset = c_rarg1;
  const Register end_offset = c_rarg2;
  const Register dest = c_rarg3;
  const Register dp = c_rarg4;
  const Register isURL = c_rarg5;
  const Register isMIME = rbx;
  const Register length = r14;

  Label L_lastChunk, L_forceLoop, L_bottomLoop, L_exit, L_decode;

  address start = __ pc();

  __ enter();
  // Save callee-saved registers before using them
  __ push(r13);
  __ push(r14);
  __ push(r15);
  __ push(rbx);

  __ movl(isMIME, Address(rbp, 2 * wordSize));
  __ movl(length, end_offset);
  __ subl(length, start_offset);
  __ push(dest);          // Saved for the return value

  // An empty input decodes nothing; the check also keeps the MIME probe below
  // from reading a character.
  __ cmpl(length, 0);
  __ jcc(Assembler::lessEqual, L_lastChunk);

  // A MIME call may start on a separator, which the Java decoder skips
  // afterwards. When the first character cannot start an atom nothing is
  // decoded; skip the vector setup in that case.
  __ cmpl(isMIME, 0);
  __ jcc(Assembler::equal, L_decode);
  __ movl(rax, isURL);
  __ shll(rax, 8);
  __ lea(r11, ExternalAddress(StubRoutines::x86::base64_decoding_table_addr()));
  __ addptr(r11, rax);
  __ load_unsigned_byte(rax, Address(source, start_offset, Address::times_1, 0));
  __ load_signed_byte(rax, Address(r11, rax));
  __ testl(rax, rax);
  __ jcc(Assembler::negative, L_exit);
  __ bind(L_decode);

  if (base64_decode_vbmi_supported()) {
    // Algorithm adapted from http://0x80.pl/notesen/2016-01-17-avx512-b64-base64.html
    // and its follow-ups by Wojciech Muła.
    const XMMRegister lookup_lo = xmm5;
    const XMMRegister lookup_hi = xmm6;
    const XMMRegister errorvec = xmm7;
    const XMMRegister pack16_op = xmm9;
    const XMMRegister pack32_op = xmm8;
    const XMMRegister input0 = xmm3;
    const XMMRegister input1 = xmm20;
    const XMMRegister input2 = xmm21;
    const XMMRegister input3 = xmm19;
    const XMMRegister join01 = xmm12;
    const XMMRegister join12 = xmm11;
    const XMMRegister join23 = xmm10;
    const XMMRegister translated0 = xmm2;
    const XMMRegister translated1 = xmm1;
    const XMMRegister translated2 = xmm0;
    const XMMRegister translated3 = xmm4;
    const XMMRegister pack24bits = xmm4;

    const Register output_size = r13;
    const Register output_mask = r15;
    const KRegister input_mask = k1;

    const XMMRegister input_initial_valid_b64 = xmm0;
    const XMMRegister tmp = xmm10;
    const XMMRegister mask = xmm0;
    const XMMRegister invalid_b64 = xmm1;

    Label L_process256, L_process64, L_process64Loop, L_exit_vzero, L_tail, L_processdata;
    Label L_continue, L_finalBit, L_padding, L_donePadding, L_loadURL;

    __ cmpl(length, 31);     // 32-bytes is break-even for AVX-512
    __ jcc(Assembler::lessEqual, L_lastChunk);

    // Load lookup tables based on isURL
    __ cmpl(isURL, 0);
    __ jcc(Assembler::notZero, L_loadURL);

    __ evmovdquq(lookup_lo, ExternalAddress(StubRoutines::x86::base64_vbmi_lookup_lo_addr()), Assembler::AVX_512bit, r13);
    __ evmovdquq(lookup_hi, ExternalAddress(StubRoutines::x86::base64_vbmi_lookup_hi_addr()), Assembler::AVX_512bit, r13);

    __ bind(L_continue);

    __ movl(r15, 0x01400140);
    __ evpbroadcastd(pack16_op, r15, Assembler::AVX_512bit);

    __ movl(r15, 0x00011000);
    __ evpbroadcastd(pack32_op, r15, Assembler::AVX_512bit);

    // MIME lines rarely span 256 characters and a failed block costs a
    // full translation; start with 64-byte blocks instead.
    __ cmpl(isMIME, 0);
    __ jcc(Assembler::notZero, L_process64);

    __ cmpl(length, 0xff);
    __ jcc(Assembler::lessEqual, L_process64);

    // load masks required for decoding data
    __ bind(L_processdata);
    __ evmovdquq(join01, ExternalAddress(StubRoutines::x86::base64_vbmi_join_0_1_addr()), Assembler::AVX_512bit, r13);
    __ evmovdquq(join12, ExternalAddress(StubRoutines::x86::base64_vbmi_join_1_2_addr()), Assembler::AVX_512bit, r13);
    __ evmovdquq(join23, ExternalAddress(StubRoutines::x86::base64_vbmi_join_2_3_addr()), Assembler::AVX_512bit, r13);

    __ align32();
    __ bind(L_process256);
    // Grab input data
    __ evmovdquq(input0, Address(source, start_offset, Address::times_1, 0x00), Assembler::AVX_512bit);
    __ evmovdquq(input1, Address(source, start_offset, Address::times_1, 0x40), Assembler::AVX_512bit);
    __ evmovdquq(input2, Address(source, start_offset, Address::times_1, 0x80), Assembler::AVX_512bit);
    __ evmovdquq(input3, Address(source, start_offset, Address::times_1, 0xc0), Assembler::AVX_512bit);

    // Copy the low part of the lookup table into the destination of the permutation
    __ evmovdquq(translated0, lookup_lo, Assembler::AVX_512bit);
    __ evmovdquq(translated1, lookup_lo, Assembler::AVX_512bit);
    __ evmovdquq(translated2, lookup_lo, Assembler::AVX_512bit);
    __ evmovdquq(translated3, lookup_lo, Assembler::AVX_512bit);

    // Translate the base64 input into "decoded" bytes
    __ evpermt2b(translated0, input0, lookup_hi, Assembler::AVX_512bit);
    __ evpermt2b(translated1, input1, lookup_hi, Assembler::AVX_512bit);
    __ evpermt2b(translated2, input2, lookup_hi, Assembler::AVX_512bit);
    __ evpermt2b(translated3, input3, lookup_hi, Assembler::AVX_512bit);

    // OR all of the translations together to check for errors (high-order bit of byte set)
    __ vpternlogd(input0, 0xfe, input1, input2, Assembler::AVX_512bit);

    __ vpternlogd(input3, 0xfe, translated0, translated1, Assembler::AVX_512bit);
    __ vpternlogd(input0, 0xfe, translated2, translated3, Assembler::AVX_512bit);
    __ vpor(errorvec, input3, input0, Assembler::AVX_512bit);

    // Check if there was an error - if so, try 64-byte chunks
    __ evpmovb2m(k3, errorvec, Assembler::AVX_512bit);
    __ kortestql(k3, k3);
    __ jcc(Assembler::notZero, L_process64);

    // The merging and shuffling happens here
    // We multiply each byte pair [00dddddd | 00cccccc | 00bbbbbb | 00aaaaaa]
    // Multiply [00cccccc] by 2^6 added to [00dddddd] to get [0000cccc | ccdddddd]
    // The pack16_op is a vector of 0x01400140, so multiply D by 1 and C by 0x40
    __ vpmaddubsw(translated0, translated0, pack16_op, Assembler::AVX_512bit);
    __ vpmaddubsw(translated1, translated1, pack16_op, Assembler::AVX_512bit);
    __ vpmaddubsw(translated2, translated2, pack16_op, Assembler::AVX_512bit);
    __ vpmaddubsw(translated3, translated3, pack16_op, Assembler::AVX_512bit);

    // Now do the same with packed 16-bit values.
    // We start with [0000cccc | ccdddddd | 0000aaaa | aabbbbbb]
    // pack32_op is 0x00011000 (2^12, 1), so this multiplies [0000aaaa | aabbbbbb] by 2^12
    // and adds [0000cccc | ccdddddd] to yield [00000000 | aaaaaabb | bbbbcccc | ccdddddd]
    __ vpmaddwd(translated0, translated0, pack32_op, Assembler::AVX_512bit);
    __ vpmaddwd(translated1, translated1, pack32_op, Assembler::AVX_512bit);
    __ vpmaddwd(translated2, translated2, pack32_op, Assembler::AVX_512bit);
    __ vpmaddwd(translated3, translated3, pack32_op, Assembler::AVX_512bit);

    // The join vectors specify which byte from which vector goes into the outputs
    // One of every 4 bytes in the extended vector is zero, so we pack them into their
    // final positions in the register for storing (256 bytes in, 192 bytes out)
    __ evpermt2b(translated0, join01, translated1, Assembler::AVX_512bit);
    __ evpermt2b(translated1, join12, translated2, Assembler::AVX_512bit);
    __ evpermt2b(translated2, join23, translated3, Assembler::AVX_512bit);

    // Store result
    __ evmovdquq(Address(dest, dp, Address::times_1, 0x00), translated0, Assembler::AVX_512bit);
    __ evmovdquq(Address(dest, dp, Address::times_1, 0x40), translated1, Assembler::AVX_512bit);
    __ evmovdquq(Address(dest, dp, Address::times_1, 0x80), translated2, Assembler::AVX_512bit);

    __ addptr(source, 0x100);
    __ addptr(dest, 0xc0);
    __ subl(length, 0x100);
    __ cmpl(length, 64 * 4);
    __ jcc(Assembler::greaterEqual, L_process256);

    // At this point, we've decoded 64 * 4 * n bytes.
    // The remaining length will be <= 64 * 4 - 1.
    // UNLESS there was an error decoding the first 256-byte chunk.  In this
    // case, the length will be arbitrarily long.

    __ bind(L_process64);

    __ evmovdquq(pack24bits, ExternalAddress(StubRoutines::x86::base64_vbmi_pack_vec_addr()), Assembler::AVX_512bit, r13);

    __ cmpl(length, 63);
    __ jcc(Assembler::lessEqual, L_finalBit);

    __ mov64(rax, 0x0000ffffffffffff);
    __ kmovql(k2, rax);

    __ align32();
    __ bind(L_process64Loop);

    // Handle first 64-byte block

    __ evmovdquq(input0, Address(source, start_offset), Assembler::AVX_512bit);
    __ evmovdquq(translated0, lookup_lo, Assembler::AVX_512bit);
    __ evpermt2b(translated0, input0, lookup_hi, Assembler::AVX_512bit);

    __ vpor(errorvec, translated0, input0, Assembler::AVX_512bit);

    // A block with a separator or padding is left to the scalar tail, which
    // stops at the first character it cannot decode.
    __ evpmovb2m(k3, errorvec, Assembler::AVX_512bit);
    __ kortestql(k3, k3);
    __ jcc(Assembler::notZero, L_tail);

    // Pack output register, selecting correct byte ordering
    __ vpmaddubsw(translated0, translated0, pack16_op, Assembler::AVX_512bit);
    __ vpmaddwd(translated0, translated0, pack32_op, Assembler::AVX_512bit);
    __ vpermb(translated0, pack24bits, translated0, Assembler::AVX_512bit);

    __ evmovdqub(Address(dest, dp), k2, translated0, true, Assembler::AVX_512bit);

    __ subl(length, 64);
    __ addptr(source, 64);
    __ addptr(dest, 48);

    __ cmpl(length, 64);
    __ jcc(Assembler::greaterEqual, L_process64Loop);

    __ cmpl(length, 0);
    __ jcc(Assembler::lessEqual, L_exit_vzero);

    __ bind(L_finalBit);
    // Now have 4 to 63 bytes left to decode. A shorter fragment is padding
    // or an invalid character only; stripping its padding would underflow
    // the store mask, so it is left to the scalar tail, which writes nothing.
    __ cmpl(length, 4);
    __ jcc(Assembler::less, L_tail);

    __ movq(rax, -1);
    __ bzhiq(rax, rax, length);    // Input mask in rax

    __ movl(output_size, length);
    __ shrl(output_size, 2);   // Find (len / 4) * 3 (output length)
    __ lea(output_size, Address(output_size, output_size, Address::times_2, 0));
    // output_size in r13

    // Strip pad characters, if any, and adjust length and mask
    __ addq(length, start_offset);
    __ cmpb(Address(source, length, Address::times_1, -1), '=');
    __ jcc(Assembler::equal, L_padding);

    __ bind(L_donePadding);
    __ subq(length, start_offset);

    // Output size is (64 - output_size), output mask is (all 1s >> output_size).
    __ kmovql(input_mask, rax);
    __ movq(output_mask, -1);
    __ bzhiq(output_mask, output_mask, output_size);

    // Load initial input with all valid base64 characters.  Will be used
    // in merging source bytes to avoid masking when determining if an error occurred.
    __ movl(rax, 0x61616161);
    __ evpbroadcastd(input_initial_valid_b64, rax, Assembler::AVX_512bit);

    // A register containing all invalid base64 decoded values
    __ movl(rax, 0x80808080);
    __ evpbroadcastd(invalid_b64, rax, Assembler::AVX_512bit);

    // Load only the bytes from source, merging into our "fully-valid" register
    __ evmovdqub(input_initial_valid_b64, input_mask, Address(source, start_offset, Address::times_1, 0x0), true, Assembler::AVX_512bit);

    // Decode all bytes within our merged input
    __ evmovdquq(tmp, lookup_lo, Assembler::AVX_512bit);
    __ evpermt2b(tmp, input_initial_valid_b64, lookup_hi, Assembler::AVX_512bit);
    __ evporq(mask, tmp, input_initial_valid_b64, Assembler::AVX_512bit);

    // Check for error.  Compare (decoded | initial) to all invalid.
    // If any bytes have their high-order bit set, then we have an error.
    __ evptestmb(k2, mask, invalid_b64, Assembler::AVX_512bit);
    __ kortestql(k2, k2);

    // If we have an error, use the brute force loop to decode what we can (4-byte chunks).
    __ jcc(Assembler::notZero, L_tail);

    // Shuffle output bytes
    __ vpmaddubsw(tmp, tmp, pack16_op, Assembler::AVX_512bit);
    __ vpmaddwd(tmp, tmp, pack32_op, Assembler::AVX_512bit);

    __ vpermb(tmp, pack24bits, tmp, Assembler::AVX_512bit);
    __ kmovql(k1, output_mask);
    __ evmovdqub(Address(dest, dp), k1, tmp, true, Assembler::AVX_512bit);

    __ addptr(dest, output_size);

    __ bind(L_exit_vzero);
    __ vzeroupper();
    __ jmp(L_exit);

    __ bind(L_tail);
    __ vzeroupper();
    __ jmp(L_lastChunk);

    __ bind(L_loadURL);
    __ evmovdquq(lookup_lo, ExternalAddress(StubRoutines::x86::base64_vbmi_lookup_lo_url_addr()), Assembler::AVX_512bit, r13);
    __ evmovdquq(lookup_hi, ExternalAddress(StubRoutines::x86::base64_vbmi_lookup_hi_url_addr()), Assembler::AVX_512bit, r13);
    __ jmp(L_continue);

    __ bind(L_padding);
    __ decrementq(output_size, 1);
    __ shrq(rax, 1);

    __ cmpb(Address(source, length, Address::times_1, -2), '=');
    __ jcc(Assembler::notEqual, L_donePadding);

    __ decrementq(output_size, 1);
    __ shrq(rax, 1);
    __ jmp(L_donePadding);
  } else {
    // Algorithm adapted from https://arxiv.org/abs/1704.00605, "Faster Base64
    // Encoding and Decoding using AVX2 Instructions".  URL modifications added.

    Label L_tailProc, L_topLoop, L_enterLoop, L_storeLast, L_noPadding;
    const Register tables = r13;

    // Check for buffer too small (for algorithm)
    __ subl(length, 0x20);
    __ jcc(Assembler::less, L_tailProc);

    // Leave an atom containing terminal padding for the Java decoder.
    __ lea(rax, Address(source, start_offset, Address::times_1));
    __ cmpb(Address(rax, length, Address::times_1, 31), '=');
    __ jcc(Assembler::notEqual, L_noPadding);
    __ subl(length, 4);
    __ jcc(Assembler::less, L_tailProc);
    __ bind(L_noPadding);

    __ shll(isURL, 2);

    // Set up constants
    __ lea(tables, ExternalAddress(StubRoutines::x86::base64_AVX2_decode_tables_addr()));
    __ vpbroadcastd(xmm4, Address(tables, isURL, Address::times_1), Assembler::AVX_256bit);  // 2F or 5F
    __ vpbroadcastd(xmm10, Address(tables, isURL, Address::times_1, 0x08), Assembler::AVX_256bit);  // -1 or -4
    __ vmovdqu(xmm12, Address(tables, 0x10));  // permute
    __ vmovdqu(xmm13, Address(tables, 0x30)); // shuffle
    __ vpbroadcastd(xmm7, Address(tables, 0x50), Assembler::AVX_256bit);  // merge
    __ vpbroadcastd(xmm6, Address(tables, 0x54), Assembler::AVX_256bit);  // merge mult

    __ lea(tables, ExternalAddress(StubRoutines::x86::base64_AVX2_decode_LUT_tables_addr()));
    __ shll(isURL, 4);
    __ vmovdqu(xmm11, Address(tables, isURL, Address::times_1, 0x00));  // lut_lo
    __ vmovdqu(xmm8, Address(tables, isURL, Address::times_1, 0x20)); // lut_roll
    __ shrl(isURL, 6);  // restore isURL
    __ vmovdqu(xmm9, Address(tables, 0x80));  // lut_hi
    __ jmp(L_enterLoop);

    __ align32();
    __ bind(L_topLoop);
    // Add in the offset value (roll) to get 6-bit out values
    __ vpaddb(xmm0, xmm0, xmm2, Assembler::AVX_256bit);
    // Merge and permute the output bits into appropriate output byte lanes
    __ vpmaddubsw(xmm0, xmm0, xmm7, Assembler::AVX_256bit);
    __ vpmaddwd(xmm0, xmm0, xmm6, Assembler::AVX_256bit);
    __ vpshufb(xmm0, xmm0, xmm13, Assembler::AVX_256bit);
    __ vpermd(xmm0, xmm12, xmm0, Assembler::AVX_256bit);
    // The final vector produces exactly 24 bytes, and so does every vector
    // of MIME input: its destination has no room beyond the decoded
    // characters, and a separator in the next vector leaves nothing to
    // overwrite the 8 bytes a wide store adds.
    __ subl(length, 0x20);
    __ jcc(Assembler::less, L_storeLast);
    __ cmpl(isMIME, 0);
    __ jcc(Assembler::notZero, L_storeLast);
    __ vmovdqu(Address(dest, dp, Address::times_1, 0), xmm0);
    __ addptr(source, 0x20);
    __ addptr(dest, 0x18);

    __ bind(L_enterLoop);

    // Load in encoded string (32 bytes)
    __ vmovdqu(xmm2, Address(source, start_offset, Address::times_1, 0x0));
    // Extract the high nibble for indexing into the lut tables.  High 4 bits are don't care.
    __ vpsrld(xmm1, xmm2, 0x4, Assembler::AVX_256bit);
    __ vpand(xmm1, xmm4, xmm1, Assembler::AVX_256bit);
    // Extract the low nibble. 5F/2F will isolate the low-order 4 bits.  High 4 bits are don't care.
    __ vpand(xmm3, xmm2, xmm4, Assembler::AVX_256bit);
    // Check for special-case (0x2F or 0x5F (URL))
    __ vpcmpeqb(xmm0, xmm4, xmm2, Assembler::AVX_256bit);
    // Get the bitset based on the low nibble.  vpshufb uses low-order 4 bits only.
    __ vpshufb(xmm3, xmm11, xmm3, Assembler::AVX_256bit);
    // Get the bit value of the high nibble
    __ vpshufb(xmm5, xmm9, xmm1, Assembler::AVX_256bit);
    // Make sure 2F / 5F shows as valid
    __ vpandn(xmm3, xmm0, xmm3, Assembler::AVX_256bit);
    // Make adjustment for roll index.  For non-URL, this is a no-op,
    // for URL, this adjusts by -4.  This is to properly index the
    // roll value for 2F / 5F.
    __ vpand(xmm0, xmm0, xmm10, Assembler::AVX_256bit);
    // If the and of the two is non-zero, we have an invalid input character
    __ vptest(xmm3, xmm5);
    // Extract the "roll" value - value to add to the input to get 6-bit out value
    __ vpaddb(xmm0, xmm0, xmm1, Assembler::AVX_256bit); // Handle 2F / 5F
    __ vpshufb(xmm0, xmm8, xmm0, Assembler::AVX_256bit);
    // A vector with a separator fails the validation and is left to the
    // scalar tail, which stops at the first character it cannot decode.
    __ jcc(Assembler::equal, L_topLoop);
    __ jmp(L_tailProc);

    __ bind(L_storeLast);
    __ movdqu(Address(dest, dp, Address::times_1, 0), xmm0);
    __ vextracti128(xmm0, xmm0, 1);
    __ movq(Address(dest, dp, Address::times_1, 16), xmm0);
    __ addptr(source, 0x20);
    __ addptr(dest, 0x18);
    // MIME input with another complete vector to follow.
    __ cmpl(length, 0);
    __ jcc(Assembler::greaterEqual, L_enterLoop);

    __ bind(L_tailProc);

    __ addl(length, 0x20);

    __ vzeroupper();
  }

  // Use non-AVX code to decode 4-byte chunks into 3 bytes of output. r11
  // holds the decoding table; r13 (tables), rdx (end offset) and r9 (isURL)
  // are free by now.

  const Register decode_table = r11;
  const Register byte1 = r13;
  const Register byte2 = r15;
  const Register byte3 = rdx;
  const Register byte4 = r9;

  __ bind(L_lastChunk);

  __ shrl(length, 2);    // Multiple of 4 bytes only - length is # 4-byte chunks
  __ cmpl(length, 0);
  __ jcc(Assembler::lessEqual, L_exit);

  __ shll(isURL, 8);    // index into decode table based on isURL
  __ lea(decode_table, ExternalAddress(StubRoutines::x86::base64_decoding_table_addr()));
  __ addptr(decode_table, isURL);
  __ jmp(L_bottomLoop);

  __ align32();
  __ bind(L_forceLoop);
  __ shll(byte1, 18);
  __ shll(byte2, 12);
  __ shll(byte3, 6);
  __ orl(byte1, byte2);
  __ orl(byte1, byte3);
  __ orl(byte1, byte4);

  __ addptr(source, 4);

  __ movb(Address(dest, dp, Address::times_1, 2), byte1);
  __ shrl(byte1, 8);
  __ movb(Address(dest, dp, Address::times_1, 1), byte1);
  __ shrl(byte1, 8);
  __ movb(Address(dest, dp, Address::times_1, 0), byte1);

  __ addptr(dest, 3);
  __ decrementl(length, 1);
  __ jcc(Assembler::zero, L_exit);

  __ bind(L_bottomLoop);
  __ load_unsigned_byte(byte1, Address(source, start_offset, Address::times_1, 0x00));
  __ load_unsigned_byte(byte2, Address(source, start_offset, Address::times_1, 0x01));
  __ load_signed_byte(byte1, Address(decode_table, byte1));
  __ load_signed_byte(byte2, Address(decode_table, byte2));
  __ load_unsigned_byte(byte3, Address(source, start_offset, Address::times_1, 0x02));
  __ load_unsigned_byte(byte4, Address(source, start_offset, Address::times_1, 0x03));
  __ load_signed_byte(byte3, Address(decode_table, byte3));
  __ load_signed_byte(byte4, Address(decode_table, byte4));

  __ mov(rax, byte1);
  __ orl(rax, byte2);
  __ orl(rax, byte3);
  __ orl(rax, byte4);
  __ jcc(Assembler::positive, L_forceLoop);

  __ bind(L_exit);
  __ pop(rax);             // Get original dest value
  __ subptr(dest, rax);      // Number of bytes converted
  __ movptr(rax, dest);
  __ pop(rbx);
  __ pop(r15);
  __ pop(r14);
  __ pop(r13);
  __ leave();
  __ ret(0);

  masm->flush();

  RuntimeStub* stub = RuntimeStub::new_runtime_stub(
      _base64_decode_stub, &buffer, (int)(__ pc() - start),
      0 /* frame size */, nullptr /* oop maps */, false);
  address entry = stub->entry_point();
  _routine_entry[_base64_decode_stub] = entry;
  _gc_leaf_routines.insert(entry);
}
