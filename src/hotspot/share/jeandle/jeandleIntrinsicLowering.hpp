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

#ifndef SHARE_JEANDLE_INTRINSIC_LOWERING_HPP
#define SHARE_JEANDLE_INTRINSIC_LOWERING_HPP

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/ADT/SmallVector.h"
#include "llvm/IR/IRBuilder.h"
#include "llvm/IR/InstrTypes.h"
#include "llvm/IR/Instruction.h"
#include "llvm/IR/Instructions.h"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "classfile/vmIntrinsics.hpp"
#include "memory/allocation.hpp"

#define PROB_UNLIKELY_MAG(N)    (1e- ## N ## f)
#define PROB_MIN                PROB_UNLIKELY_MAG(6)
#define PROB_FAIR               (0.5f)

class JeandleAbstractInterpreter;
class ciField;
class ciInstanceKlass;
class ciKlass;
class ciMethod;
class ciObject;
class ciSignature;
class ciType;

// =============================================================================
// Control-flow facts for a lowered intrinsic call site. Combined into
// CallSiteAttributeMetadata::control_flags with bitwise OR.
// =============================================================================
enum JeandleControlFlag : uint8_t {
  CTRL_NONE                 = 0,
  // The lowering can transfer control to uncommon_trap / deopt.
  CTRL_MAY_DEOPT            = 1u << 0,
  // The call may throw a Java exception and needs invoke-style exception
  // continuation handling.
  CTRL_NEEDS_EXCEPTION_EDGE = 1u << 1,
  // A Java exception from the call must deoptimize and reexecute the
  // intrinsic bytecode instead of being merged into the caller's exception
  // state (C2's deoptimize_on_exception contract).
  CTRL_DEOPT_ON_EXCEPTION    = 1u << 2,
};

// =============================================================================
// Memory-effect facts for a lowered intrinsic call site. Combined into
// CallSiteAttributeMetadata::memory_flags with bitwise OR and translated into
// LLVM call-site memory attributes where safe.
// =============================================================================
enum JeandleMemoryFlag : uint16_t {
  MEM_NONE              = 0,
  MEM_READ              = 1u << 0,
  MEM_WRITE             = 1u << 1,
  MEM_NEEDS_GC_STATE    = 1u << 2,
  // Retain unknown memory effects for calls that observe changing external state.
  MEM_OBSERVES_EXTERNAL_STATE = 1u << 3,
};

// =============================================================================
// CallSiteAttributeMetadata — IR-level call-site facts. Narrowly focused on
// attributes that affect LLVM IR lowering (deopt bundles, exception edges,
// GC visibility, memory effects).
// =============================================================================
struct CallSiteAttributeMetadata {
  uint8_t  control_flags;   // bitmask of JeandleControlFlag
  uint16_t memory_flags;    // bitmask of JeandleMemoryFlag

  bool may_deopt()               const { return (control_flags & CTRL_MAY_DEOPT) != 0; }
  bool needs_exception_edge()    const { return (control_flags & CTRL_NEEDS_EXCEPTION_EDGE) != 0; }
  bool deoptimize_on_exception() const { return (control_flags & CTRL_DEOPT_ON_EXCEPTION) != 0; }
  bool reads_memory()            const { return (memory_flags  & MEM_READ) != 0; }
  bool writes_memory()           const { return (memory_flags  & MEM_WRITE) != 0; }
  bool needs_gc_state()          const { return (memory_flags  & MEM_NEEDS_GC_STATE) != 0; }
  bool observes_external_state() const {
    return (memory_flags & MEM_OBSERVES_EXTERNAL_STATE) != 0;
  }
  bool attach_deopt_bundle()     const {
    return may_deopt() || deoptimize_on_exception() ||
           needs_gc_state() || needs_exception_edge();
  }
  bool gc_leaf_by_flags()        const {
    return !needs_gc_state() && !may_deopt() &&
           !needs_exception_edge() && !deoptimize_on_exception();
  }
};

// =============================================================================
// Unsafe memory access facts shared by the plain, volatile, ordered, and
// unaligned families.
// =============================================================================
enum class UnsafeAccessKind {
  Relaxed,
  Opaque,
  Acquire,
  Release,
  Volatile
};

struct UnsafeAccessDesc {
  BasicType type;
  bool is_store;
  UnsafeAccessKind kind;
  bool unaligned;
};

enum class UnsafeAtomicKind {
  CompareAndSet,
  CompareAndExchange,
  GetAndAdd,
  GetAndSet
};

struct UnsafeAtomicDesc {
  BasicType type;
  UnsafeAtomicKind operation;
  UnsafeAccessKind ordering;
  bool weak;
};

// =============================================================================
// JeandleRuntimeCalleeFn — function pointer type for runtime stub resolvers.
// Each resolver materializes the stub/SharedRuntime FunctionCallee in the
// given LLVM module.
// =============================================================================
using JeandleRuntimeCalleeFn = llvm::FunctionCallee (*)(llvm::Module&);

// =============================================================================
// Call-site IR annotation helpers.
// =============================================================================

// Stamp the gc-leaf-function attribute on a call site when the call-site
// metadata or runtime entry indicates a leaf call.
void annotate_call(llvm::CallBase* call,
                   const CallSiteAttributeMetadata& attrs,
                   bool is_gc_leaf_entry = false);

// Translate memory flags into LLVM call-site memory attributes. Only applied
// when the call is safe from LLVM's reordering perspective (no GC-state, no
// deopt, no exception edge).
void apply_memory_attr(llvm::CallBase* call,
                       const CallSiteAttributeMetadata& attrs);

class JeandleIntrinsicLowering : public StackObj {
 public:
  static unsigned string_comparison_batch(bool equality);

  explicit JeandleIntrinsicLowering(JeandleAbstractInterpreter* interp);

  // Lower the given intrinsic. Returns true on success, false if the intrinsic
  // cannot be lowered (caller should fall back to normal invoke).
  bool lower(vmIntrinsics::ID id, const ciMethod* target);

  // Emit a guarded method-entry fast path, retaining the inlinee bytecodes
  // for inputs outside the intrinsic's supported domain.
  bool lower_inlinee();

  // Is this intrinsic ID one that Jeandle knows how to lower?
  static bool is_supported(vmIntrinsics::ID id);

  // Populate desc for an Unsafe memory access intrinsic. Returns false for IDs
  // that are not currently classified.
  static bool classify_unsafe_memory_access(vmIntrinsics::ID id,
                                            UnsafeAccessDesc& desc);
  static bool classify_unsafe_atomic(vmIntrinsics::ID id,
                                     UnsafeAtomicDesc& desc);

 private:
  JeandleAbstractInterpreter* _interp;
  const ciMethod* _target;

  // Arch-specific CPU feature checks. Defined in cpu/<arch>/jeandleIntrinsicLowering_<arch>.cpp.
  static bool cpu_supports_rounding();          // floor/ceil/rint
  static bool cpu_supports_popcount();          // bitCount_i/bitCount_l
  static bool cpu_supports_bit_shuffle();       // compress/expand bit shuffle
  static bool cpu_supports_spin_wait();         // onSpinWait
  // Byte limit of the inline 128-bit vector tier for vectorizedMismatch.
  // A value of 0 disables the tier (values below the 16-byte scalar tier
  // limit also fall back to the stub); see the per-cpu definitions for the
  // platform rationale.
  static uint64_t vectorized_mismatch_medium_path_limit();
  static bool cpu_supports_cache_writeback();   // Unsafe writeback family

  // ========================================================================
  // Shared emit helpers
  // ========================================================================

  // Lower one Unsafe memory access after classification. Returns false when
  // the call must use the ordinary Java fallback.
  bool lower_unsafe_memory_access(vmIntrinsics::ID id);
  bool lower_unsafe_copy_memory();
  bool lower_unsafe_atomic(vmIntrinsics::ID id);
  llvm::Value* emit_unsafe_atomic(llvm::Value* address,
                                  llvm::Value* offset,
                                  llvm::Value* expected,
                                  llvm::Value* value,
                                  const UnsafeAtomicDesc& desc);

  llvm::Value* emit_unsafe_direct_atomic(llvm::Value* address,
                                         llvm::Value* expected,
                                         llvm::Value* value,
                                         const UnsafeAtomicDesc& desc,
                                         uint64_t alignment);
  llvm::Value* emit_unsafe_odd_short_atomic(llvm::Value* address,
                                           llvm::Value* expected,
                                           llvm::Value* value,
                                           const UnsafeAtomicDesc& desc);

  // Compute the address for an Unsafe base/offset pair. Object bases produce
  // a Java-heap GEP; a null primitive base produces a native pointer.
  llvm::Value* compute_unsafe_address(llvm::Value* base,
                                      llvm::Value* offset);

  // Emit a runtime guard for an Unsafe condition that cannot be proven at
  // compile time. The failing edge deoptimizes with Reason_intrinsic; the
  // caller continues on the passing edge. Returns false when the condition is
  // statically failing or this call site has already trapped too often.
  bool guard_unsafe_condition(llvm::Value* condition, const char* name);

  // Lower a primitive access whose base may be either null (native memory)
  // or a non-null Java object. The runtime branch keeps each provenance in
  // its own address space instead of collapsing both into a generic pointer.
  void lower_unsafe_mixed_primitive_access(llvm::Value* base,
                                           llvm::Value* offset,
                                           llvm::Value* value,
                                           const UnsafeAccessDesc& desc,
                                           uint64_t alignment);

  bool lower_native_time_func(llvm::FunctionCallee callee);

  // Central call-site emission: builds deopt bundle, emits call or invoke,
  // applies GC-leaf and memory annotations.
  llvm::CallBase* emit_callsite(llvm::FunctionCallee callee,
                                llvm::CallingConv::ID cc,
                                llvm::ArrayRef<llvm::Value*> args,
                                const CallSiteAttributeMetadata& attrs,
                                bool is_gc_leaf_entry = false);

  // Emit a llvm.* builtin. Pops all Java args from the JVM stack (from signature),
  // appends extra_args, creates the intrinsic call, and pushes the result.
  bool emit_llvm_builtin(llvm::Intrinsic::ID llvm_id,
                          llvm::ArrayRef<llvm::Value*> extra_args = {});

  // ========================================================================
  // Pattern helpers — reusable lowering patterns shared by multiple intrinsics
  // ========================================================================

  // Call an already-resolved libm runtime callee (a *_callee function from
  // JeandleRuntimeRoutine) with the given double arguments: C calling
  // convention, no control-flow or memory side effects, GC-leaf. Shared by
  // the one-argument dual-path intrinsics and lower_pow's guarded dpow call.
  llvm::CallBase* emit_libm_call(JeandleRuntimeCalleeFn fn,
                                 llvm::ArrayRef<llvm::Value*> args);

  // Dual-path libm (dsin, dcos, dtan, dlog, dlog10, dexp):
  //   JeandleUseHotspotIntrinsics=true  -> try stub -> try SharedRuntime -> llvm builtin
  //   JeandleUseHotspotIntrinsics=false -> llvm builtin only
  // Pops the single double argument and pushes the double result; the
  // llvm-builtin fallback pops the full Java signature itself.
  bool lower_dual_path_libm(llvm::Intrinsic::ID llvm_id,
                            const char* stub_name,
                            JeandleRuntimeCalleeFn stub_fn,
                            const char* shared_name,
                            JeandleRuntimeCalleeFn shared_fn);

  // JavaOp-based intrinsic: resolve the named JavaOp, pop args, call, push result.
  bool lower_java_op(const char* java_op_name,
                     const CallSiteAttributeMetadata& attrs);

  // Helper functions to inline natives
  llvm::BasicBlock* generate_guard(llvm::Value* test, llvm::BasicBlock* slow_bb, float true_prob);
  llvm::BasicBlock* generate_slow_guard(llvm::Value* test, llvm::BasicBlock* slow_bb);
  llvm::BasicBlock* generate_fair_guard(llvm::Value* test, llvm::BasicBlock* slow_bb);
  llvm::BasicBlock* generate_virtual_guard(llvm::Value* obj_klass,
                                           llvm::BasicBlock* slow_region = nullptr);
  llvm::BasicBlock* generate_access_flags_guard(llvm::Value* klass,
                                                int modifier_mask,
                                                int modifier_bits,
                                                llvm::BasicBlock* region);
  void generate_negative_guard(llvm::Value* index, llvm::BasicBlock* slow_bb);
  void generate_limit_guard(llvm::Value* offset, llvm::Value* copy_length,
                            llvm::Value* array_length, llvm::BasicBlock* slow_bb);
  llvm::BasicBlock* generate_non_array_guard(llvm::Value* klass, llvm::BasicBlock* region_bb) {
    return generate_array_guard_common(klass, region_bb, false, true);
  }
  llvm::BasicBlock* generate_array_guard(llvm::Value* klass, llvm::BasicBlock* region_bb) {
    return generate_array_guard_common(klass, region_bb, false, false);
  }
  llvm::BasicBlock* generate_objArray_guard(llvm::Value* klass, llvm::BasicBlock* region_bb) {
    return generate_array_guard_common(klass, region_bb, true, false);
  }
  llvm::BasicBlock* generate_non_objArray_guard(llvm::Value* klass, llvm::BasicBlock* region_bb) {
    return generate_array_guard_common(klass, region_bb, true, true);
  }
  llvm::BasicBlock* generate_array_guard_common(llvm::Value* klass, llvm::BasicBlock* region_bb,
                                                bool obj_array, bool not_array);

  // ========================================================================
  // Per-intrinsic handlers
  // ========================================================================
  bool lower_bit_count(vmIntrinsics::ID id);
  bool lower_count_zeros(vmIntrinsics::ID id, llvm::Intrinsic::ID llvm_id);

  // Integer/Long.compress/expand. Arch-specific emission (x86: BMI2
  // PEXT/PDEP). aarch64/riscv have no lowering: cpu_supports_bit_shuffle()
  // declines there, is_supported() returns false, and the call falls back
  // to a normal invoke of the inlinable Java implementation.
  bool lower_bit_shuffle(vmIntrinsics::ID id);   // arch-specific

  bool lower_reverse_bytes_narrow(vmIntrinsics::ID id);
  bool lower_llvm_bitcast();
  bool lower_fp_to_bits_canonical(vmIntrinsics::ID id);
  bool lower_fp_range_check(vmIntrinsics::ID id);
  bool lower_signum(vmIntrinsics::ID id);
  bool lower_round(vmIntrinsics::ID id);
  bool lower_pow();
  bool lower_float16_convert(vmIntrinsics::ID id);
  bool lower_llvm_fence(vmIntrinsics::ID id);
  bool lower_preconditions_check_index(BasicType bt);
  bool lower_spin_wait_hint();       // arch-specific
  bool lower_writeback0();           // arch-specific
  bool lower_writeback_sync(vmIntrinsics::ID id); // arch-specific
  bool lower_big_integer(vmIntrinsics::ID id);
  llvm::CallBase* emit_big_integer_stub(JeandleRuntimeCalleeFn callee,
                                        llvm::ArrayRef<llvm::Value*> args);
  bool lower_compare_unsigned(vmIntrinsics::ID id);
  llvm::Value* klass_value_for_mirror(llvm::Value* mirror) const;
  bool lower_class_cast();
  bool lower_caller_class();
  bool lower_class_is_assignable_from();
  bool lower_class_boolean_query(vmIntrinsics::ID id);
  bool lower_class_flags_query(vmIntrinsics::ID id);
  bool lower_class_is_instance();
  bool lower_class_get_superclass();
  bool lower_exact_arith(vmIntrinsics::ID id, llvm::Intrinsic::ID overflow_id);
  bool lower_divide_unsigned(vmIntrinsics::ID id);
  bool lower_remainder_unsigned(vmIntrinsics::ID id);
  bool lower_multiply_high(vmIntrinsics::ID id);
  bool lower_update_crc32();
  bool lower_update_checksum(vmIntrinsics::ID id);
  bool lower_base64(vmIntrinsics::ID id);
  bool lower_digestBase_implCompress(vmIntrinsics::ID id);
  bool lower_digestBase_implCompressMB();

  // ---- shared stub-intrinsic helpers ----
  llvm::CallBase* emit_crypto_stub(JeandleRuntimeCalleeFn callee,
                                   llvm::ArrayRef<llvm::Value*> args);
  // HotSpot leaf stubs access only memory reachable from their pointer
  // arguments (read, plus write when `writes`) and VM-owned constant tables
  // that IR cannot name. Input and output buffers may alias, so no argument
  // is marked noalias.
  static void set_stub_memory_effects(llvm::CallBase* call, bool writes);
  // Descriptor for one Java parameter slot in expect_signature.
  enum class SigKind { ByteArray, IntArray, LongArray, Int, Long, Boolean, Object };
  // Validate that sig's parameters match `params` in arity and per-slot
  // kinds, and that the return basic type is `ret`. Array kinds also require
  // the exact array element signature name ("[B"/"[I"/"[J"); a T_ILLEGAL
  // return skips the return-type check. Returns false on any mismatch.
  bool expect_signature(const ciSignature* sig, llvm::ArrayRef<SigKind> params,
                        BasicType ret);
  // Resolve a class by binary name relative to the intrinsic target holder.
  // Returns nullptr unless the class is loaded; guarded fast paths must
  // close when it is not (mirrors C2's predicate klass check).
  ciInstanceKlass* resolve_loaded_instance_klass(const char* klass_name);
  // Find a non-static field by name/signature (searches superclasses);
  // nullptr when unresolvable.
  ciField* find_instance_field(ciInstanceKlass* holder, const char* name,
                               const char* signature);
  // Pointer to the first element of an array (header + base offset).
  llvm::Value* array_element0_pointer(llvm::Value* array, BasicType elem_type,
                                      const char* name = "");
  // Pointer to array element data at the given byte offset.
  llvm::Value* array_data_pointer(llvm::Value* array, BasicType elem_type,
                                  llvm::Value* byte_offset,
                                  const char* name = "");
  // Load a reference-typed instance field, decoding compressed oops.
  llvm::Value* load_instance_object_field(llvm::Value* obj, ciField* field,
                                          const char* name = "");
  // Klass* constant as a C-heap pointer value for jeandle.instanceof guards.
  llvm::Value* klass_constant_pointer(ciKlass* klass);
  // Emit the fallback Java call for a guarded intrinsic in the block the
  // builder is currently parked at, branch to merge_bb, and PHI-merge the
  // i32 results of the guarded stub paths with the call result. Returns the
  // PHI, or nullptr when emit_java_call recorded a compilation error (the
  // caller returns true so the error aborts the compilation). On success the
  // builder is left positioned at merge_bb with the tail block recorded, so
  // the caller must only ipush the result and emit no further IR of its own.
  llvm::Value* merge_with_java_fallback(llvm::ArrayRef<llvm::Value*> stub_results,
                                        llvm::ArrayRef<llvm::BasicBlock*> stub_blocks,
                                        llvm::BasicBlock* merge_bb,
                                        llvm::ArrayRef<llvm::Value*> java_args,
                                        bool has_receiver,
                                        const llvm::Twine& phi_name);
  // ---- crypto intrinsic handlers ----
  bool lower_aescrypt_block(vmIntrinsics::ID id);
  // Guarded AES block-cipher modes (CBC and ECB); the intrinsic id selects
  // the stub, its callee, the CBC r-vector argument and the encrypt/decrypt
  // direction, so one shared lowering covers all four intrinsics.
  bool lower_block_cipher_mode(vmIntrinsics::ID id);
  bool lower_counter_mode();
  bool lower_galois_counter_mode();
  bool lower_ghash_process_blocks();
  // ChaCha20 block keystream and Poly1305 multi-block MAC: direct stub
  // bridges with no receiver-type guard (the limb arrays are explicit
  // arguments and the ChaCha20 block is a static method).
  bool lower_chacha20_block();
  bool lower_poly1305_process_blocks();
  bool lower_new_array();
  bool lower_reflect_array_length();
  bool lower_unsafe_allocate_array();
  bool lower_unsafe_allocate_instance();
  bool lower_object_notify(vmIntrinsics::ID id);
  bool lower_object_size();
  bool lower_jvmti_notify(vmIntrinsics::ID id);
  bool lower_vectorized_mismatch();
  // ArraysSupport.vectorizedHashCode: forwards all five arguments to the
  // jeandle.vectorized_hashcode JavaOp after validating a constant basicType.
  bool lower_vectorized_hashcode();
  bool lower_arraycopy();
  // StringUTF16 trusted single-code-unit access. The byte[] backing stores
  // UTF16 values in the platform's native byte order.
  bool lower_string_char_access(bool is_store);
  bool lower_string_intrinsic(vmIntrinsics::ID id);
  bool lower_character_intrinsic(vmIntrinsics::ID id);
  llvm::Value* lower_character_predicate(vmIntrinsics::ID id, llvm::Value* ch);
  bool lower_arrays_copy_of(bool is_copy_of_range);
  bool lower_object_clone();
  void emit_clone_copy(llvm::Value* src_base,
                       llvm::Value* dst_base,
                       llvm::Value* size_bytes,
                       bool is_array);
  void copy_clone_payload(llvm::Value* obj, llvm::Value* alloc_obj,
                           llvm::Value* obj_size, bool is_array);
  bool lower_arrayequals(BasicType element_type);
  llvm::Value* emit_vectorized_mismatch_small(llvm::Value* a_addr,
                                              llvm::Value* b_addr,
                                              llvm::Value* byte_length,
                                              llvm::Value* scale);
  llvm::Value* emit_vectorized_mismatch_medium(llvm::Value* a_addr,
                                               llvm::Value* b_addr,
                                               llvm::Value* byte_length,
                                               llvm::Value* scale,
                                               uint64_t medium_path_limit);
  bool lower_hash_code(vmIntrinsics::ID id);
};

#endif // SHARE_JEANDLE_INTRINSIC_LOWERING_HPP
