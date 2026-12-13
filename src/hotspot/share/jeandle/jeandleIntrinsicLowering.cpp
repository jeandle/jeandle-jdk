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
#include "llvm/ADT/FloatingPointMode.h"
#include "llvm/Analysis/ConstantFolding.h"
#include "llvm/Analysis/ValueTracking.h"
#include "llvm/IR/Jeandle/Attributes.h"
#include "llvm/IR/Jeandle/MemoryBarrier.h"
#include "llvm/IR/Jeandle/GCStrategy.h"
#include "llvm/IR/Jeandle/JavaType.h"
#include "llvm/IR/Jeandle/Metadata.h"
#include "llvm/IR/CFG.h"
#include "llvm/IR/Constants.h"
#include "llvm/IR/DerivedTypes.h"
#include "llvm/IR/MDBuilder.h"
#include "llvm/Support/KnownBits.h"
#include "llvm/Support/ModRef.h"

#include "jeandle/jeandleAbstractInterpreter.hpp"
#include "jeandle/jeandleCompilation.hpp"
#include "jeandle/jeandleRuntimeRoutine.hpp"
#include "jeandle/jeandleType.hpp"
#include "jeandle/jeandleUtils.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciEnv.hpp"
#include "ci/ciField.hpp"
#include "ci/ciInstance.hpp"
#include "ci/ciInstanceKlass.hpp"
#include "ci/ciKlass.hpp"
#include "ci/ciMethod.hpp"
#include "ci/ciSignature.hpp"
#include "ci/ciSymbol.hpp"
#include "ci/ciTypeArrayKlass.hpp"
#include "classfile/vmClasses.hpp"
#include "classfile/javaClasses.hpp"
#include "classfile/vmIntrinsics.hpp"
#include "interpreter/bytecodes.hpp"
#include "jeandle/jeandle_globals.hpp"
#include "logging/log.hpp"
#include "oops/arrayOop.hpp"
#include "oops/klass.hpp"
#include "oops/klass.inline.hpp"
#include "oops/klassVtable.hpp"
#include "oops/method.hpp"
#if INCLUDE_JVMTI
#include "prims/jvmtiThreadState.hpp"
#endif
#include "runtime/deoptimization.hpp"
#include "runtime/globals.hpp"
#include "runtime/vm_version.hpp"
#include "utilities/globalDefinitions.hpp"

#include <cstddef>
#include <cstring>

// =============================================================================
// Call-site IR annotation helpers (migrated from JeandleIntrinsicIRSemantics)
// =============================================================================

void annotate_call(llvm::CallBase* call,
                   const CallSiteAttributeMetadata& attrs,
                   bool is_gc_leaf_entry) {
  if (attrs.gc_leaf_by_flags() || is_gc_leaf_entry) {
    llvm::LLVMContext& ctx = call->getContext();
    call->addFnAttr(llvm::Attribute::get(ctx, "gc-leaf-function"));
  }
}

void apply_memory_attr(llvm::CallBase* call, const CallSiteAttributeMetadata& attrs) {
  if (attrs.needs_gc_state() || attrs.may_deopt() || attrs.needs_exception_edge() ||
      attrs.observes_external_state()) {
    return;
  }
  const bool reads = attrs.reads_memory();
  const bool writes = attrs.writes_memory();
  if (!reads && !writes) {
    call->setDoesNotAccessMemory();   // memory(none)
  } else if (reads && !writes) {
    call->setOnlyReadsMemory();        // memory(read)
  } else if (!reads && writes) {
    call->setOnlyWritesMemory();       // memory(write)
  }
}

// Native word width of the platform stub ABI. jeandleRuntimeRoutine.hpp
// declares integer arguments with BitsPerWord, so conversions from Java ints
// target that exact type rather than a data-layout pointer width; a mismatch
// between the two would be caught by the IR builder at the call site.
static llvm::IntegerType* native_word_type(llvm::LLVMContext& context) {
  return llvm::IntegerType::get(context, BitsPerWord);
}

// Branch weights for crypto-intrinsic guards: the stub edge is hot, every
// guard-miss edge is cold. C2 marks all crypto predicate failure edges
// PROB_MIN (1e-6, LibraryCallKit inline_*_predicate guards); with
// generate_guard's scale of 1e6 that ratio is expressed as 999999 : 1.
static llvm::MDNode* guard_miss_weights(llvm::LLVMContext& context) {
  constexpr uint32_t BranchWeightScale = 1000000;
  constexpr uint32_t MissWeight = 1;
  return llvm::MDBuilder(context).createBranchWeights(BranchWeightScale - MissWeight,
                                                      MissWeight);
}

// =============================================================================
// JeandleIntrinsicLowering — construction
// =============================================================================

JeandleIntrinsicLowering::JeandleIntrinsicLowering(JeandleAbstractInterpreter* interp)
  : _interp(interp), _target(nullptr) {}

// =============================================================================
// is_supported — simple switch
// =============================================================================

bool JeandleIntrinsicLowering::is_supported(vmIntrinsics::ID id) {
  UnsafeAtomicDesc atomic;
  if (classify_unsafe_atomic(id, atomic)) {
    return atomic.type != T_LONG || VM_Version::supports_cx8();
  }
  // TODO: Add plain Unsafe.getInt/putInt lowering for ScopedValue cache misses,
  // preserving both heap-relative and null-base native-address semantics.
  // CPU feature-dependent intrinsics — arch-specific checks
  switch (id) {
    case vmIntrinsics::_floor:
    case vmIntrinsics::_ceil:
    case vmIntrinsics::_rint:
      return cpu_supports_rounding();

    case vmIntrinsics::_bitCount_i:
    case vmIntrinsics::_bitCount_l:
      return cpu_supports_popcount();

    // Integer/Long.compress/expand lower to BMI2 PEXT/PDEP (see
    // lower_bit_shuffle). There is no dedicated VM flag gate for these IDs
    // in vmIntrinsics::disabled_by_jvm_flags(). C2 gates the
    // CompressBits/ExpandBits match rules on the raw hardware feature bit
    // (VM_Version::supports_bmi2() in Matcher::match_rule_supported) and
    // does not read UseBMI2Instructions; Jeandle instead keys on the flag,
    // deliberately: apply_vm_flag_feature_overrides() strips the LLVM
    // "bmi2" target feature whenever the flag is off, so honoring the same
    // flag here keeps the gate and the emitted intrinsic consistent. With
    // -XX:-UseBMI2Instructions the call falls back to the normal invoke,
    // whose inlinable Java body implements the exact same bit semantics.
    case vmIntrinsics::_compress_i:
    case vmIntrinsics::_compress_l:
    case vmIntrinsics::_expand_i:
    case vmIntrinsics::_expand_l:
      return cpu_supports_bit_shuffle();

    case vmIntrinsics::_onSpinWait:
      return cpu_supports_spin_wait();

    case vmIntrinsics::_vectorizedMismatch:
      return UseVectorizedMismatchIntrinsic;

    // The platform flag already encodes the vector capability C2 requires
    // (x86: UseAVX >= 2, aarch64: NEON); riscv keeps it off and takes the
    // Java fallback.
    case vmIntrinsics::_vectorizedHashCode:
      return UseVectorizedHashCodeIntrinsic;

    // floatToFloat16/float16ToFloat: gated on the same
    // VM_Version::supports_float16() predicate that turns on the template
    // interpreter's hardware entries (and gates C1/C2's intrinsic versions
    // upstream). Keeping the compiled-code gate identical to the
    // interpreter's keeps NaN semantics consistent across tiers: with
    // hardware support every tier quiets signaling NaNs the same way (see
    // lower_float16_convert); without it every tier runs the pure-Java
    // implementations.
    case vmIntrinsics::_floatToFloat16:
    case vmIntrinsics::_float16ToFloat:
      return VM_Version::supports_float16();

    case vmIntrinsics::_writeback0:
    case vmIntrinsics::_writebackPreSync0:
    case vmIntrinsics::_writebackPostSync0:
      return cpu_supports_cache_writeback();

    default: break;
  }

  // Always-supported intrinsics — no CPU feature dependency.
  //
  // Flag gating for every ID in this switch is enforced by
  // vmIntrinsics::is_disabled_by_flags(), which try_lower_intrinsic() runs
  // unconditionally after is_supported() returns true (-XX:-InlineNatives,
  // -XX:-InlineMathNatives, per-intrinsic flags, and DisableIntrinsic all
  // act there); the per-case comments below only name the flags involved.
  switch (id) {
    // math
    case vmIntrinsics::_dabs:
    case vmIntrinsics::_fabs:
    case vmIntrinsics::_dsqrt:
    case vmIntrinsics::_dsqrt_strict:
    case vmIntrinsics::_iabs:
    case vmIntrinsics::_labs:
    case vmIntrinsics::_dsin:
    case vmIntrinsics::_dcos:
    case vmIntrinsics::_dtan:
    case vmIntrinsics::_dlog:
    case vmIntrinsics::_dlog10:
    case vmIntrinsics::_dexp:

    // Math.atan2 (_datan2) is deliberately absent from this list: HotSpot has
    // no runtime entry for it (no StubRoutines::datan2, no
    // SharedRuntime::datan2) and C2's LibraryCallKit rejects it too, so
    // Jeandle does not intrinsify it either. Math.atan2 goes through the
    // normally-inlined pure-Java FdLibm.Atan2 chain, which is bit-identical
    // to what the interpreter runs.

    // Math.pow: no CPU gating. The dual-path lowering picks the platform's
    // dpow entry at lowering time (StubRoutines::dpow where the libm stubs
    // were generated, else SharedRuntime::dpow, else llvm.pow), so no
    // feature check applies here. Gated by InlineMathNatives.
    case vmIntrinsics::_dpow:

    // Math.copySign: llvm.copysign is exactly the IEEE copySign operation
    // the javadoc specifies -- the sign bit of the second operand is copied
    // verbatim (even when that operand is a NaN or a signed zero) and the
    // first operand's payload bits, NaN payloads included, pass through
    // untouched. It lowers to a bit-level sign move on every target Jeandle
    // supports, never a libcall. Gated by InlineMathNatives &&
    // UseCopySignIntrinsic.
    case vmIntrinsics::_dcopySign:
    case vmIntrinsics::_fcopySign:

    // Math.signum: compare/select IR valid on every target Jeandle supports
    // (see lower_signum). Gated by InlineMathNatives && UseSignumIntrinsic.
    case vmIntrinsics::_dsignum:
    case vmIntrinsics::_fsignum:

    // Math.round(float/double) implement the integer significand algorithm
    // of java.lang.Math.round with a saturating-cast fallback (see
    // lower_round); neither requires SSE4.1, matching C2's always-supported
    // Op_RoundF/Op_RoundD on x86-64. Opt-out uses DisableIntrinsic.
    case vmIntrinsics::_roundF:
    case vmIntrinsics::_roundD:

    // min/max: no CPU gating needed. llvm.smin/smax always lower to a
    // compare+select/cmov sequence and llvm.minimum/maximum always lower to
    // a NaN/signed-zero-correct sequence on every target Jeandle supports;
    // neither ever falls back to a libcall the way llvm.floor/ceil/rint can.
    // Math and StrictMath share the same vmIntrinsics ID space and identical
    // javadoc-specified semantics here (strictfp has no effect on min/max),
    // so one lowering covers both.
    case vmIntrinsics::_min:
    case vmIntrinsics::_max:
    case vmIntrinsics::_min_strict:
    case vmIntrinsics::_max_strict:
    case vmIntrinsics::_minF:
    case vmIntrinsics::_maxF:
    case vmIntrinsics::_minD:
    case vmIntrinsics::_maxD:
    case vmIntrinsics::_minF_strict:
    case vmIntrinsics::_maxF_strict:
    case vmIntrinsics::_minD_strict:
    case vmIntrinsics::_maxD_strict:

    // fmaD/fmaF: no separate cpu_supports_fma() gate needed: unlike
    // rounding/popcount, is_disabled_by_flags() already requires UseFMA for
    // these two IDs (see the note above this switch).
    // (apply_vm_flag_feature_overrides() also strips the LLVM "fma" target
    // feature when UseFMA is off, so even a hypothetical direct call here
    // would still lower correctly, just via a libcall instead of hardware.)
    case vmIntrinsics::_fmaD:
    case vmIntrinsics::_fmaF:

    // getClass
    case vmIntrinsics::_getClass:
    case vmIntrinsics::_getCallerClass:

    // System time queries
    case vmIntrinsics::_currentTimeMillis:
    case vmIntrinsics::_nanoTime:

    // Class queries (the same family as C2's inline_native_Class_query)
    case vmIntrinsics::_isInstance:
    case vmIntrinsics::_getModifiers:
    case vmIntrinsics::_isArray:
    case vmIntrinsics::_isPrimitive:
    case vmIntrinsics::_isInterface:
    case vmIntrinsics::_isHidden:
    case vmIntrinsics::_getSuperclass:
    case vmIntrinsics::_getClassAccessFlags:
    case vmIntrinsics::_Class_cast:
    case vmIntrinsics::_isAssignableFrom:

    // Thread and ScopedValue native handles.
    case vmIntrinsics::_currentCarrierThread:
    case vmIntrinsics::_setCurrentThread:
    case vmIntrinsics::_scopedValueCache:
    case vmIntrinsics::_setScopedValueCache:
    case vmIntrinsics::_currentThread:

#if INCLUDE_JVMTI
    case vmIntrinsics::_notifyJvmtiVThreadStart:
    case vmIntrinsics::_notifyJvmtiVThreadEnd:
    case vmIntrinsics::_notifyJvmtiVThreadMount:
    case vmIntrinsics::_notifyJvmtiVThreadUnmount:
    case vmIntrinsics::_notifyJvmtiVThreadHideFrames:
#endif
    case vmIntrinsics::_getObjectSize:

    // Reference*
    case vmIntrinsics::_Reference_get:
    case vmIntrinsics::_Reference_refersTo0:
    case vmIntrinsics::_PhantomReference_refersTo0:

    // newArray
    case vmIntrinsics::_newArray:
    case vmIntrinsics::_getLength:
    case vmIntrinsics::_allocateUninitializedArray:

    // Unsafe.allocateInstance
    case vmIntrinsics::_allocateInstance:

    // Unsafe plain, volatile, ordered, and unaligned memory access
    case vmIntrinsics::_getReference:
    case vmIntrinsics::_getBoolean:
    case vmIntrinsics::_getByte:
    case vmIntrinsics::_getShort:
    case vmIntrinsics::_getChar:
    case vmIntrinsics::_getInt:
    case vmIntrinsics::_getLong:
    case vmIntrinsics::_getFloat:
    case vmIntrinsics::_getDouble:
    case vmIntrinsics::_putReference:
    case vmIntrinsics::_putBoolean:
    case vmIntrinsics::_putByte:
    case vmIntrinsics::_putShort:
    case vmIntrinsics::_putChar:
    case vmIntrinsics::_putInt:
    case vmIntrinsics::_putLong:
    case vmIntrinsics::_putFloat:
    case vmIntrinsics::_putDouble:

    case vmIntrinsics::_getShortUnaligned:
    case vmIntrinsics::_getCharUnaligned:
    case vmIntrinsics::_getIntUnaligned:
    case vmIntrinsics::_getLongUnaligned:
    case vmIntrinsics::_putShortUnaligned:
    case vmIntrinsics::_putCharUnaligned:
    case vmIntrinsics::_putIntUnaligned:
    case vmIntrinsics::_putLongUnaligned:

    case vmIntrinsics::_getReferenceVolatile:
    case vmIntrinsics::_getBooleanVolatile:
    case vmIntrinsics::_getByteVolatile:
    case vmIntrinsics::_getShortVolatile:
    case vmIntrinsics::_getCharVolatile:
    case vmIntrinsics::_getIntVolatile:
    case vmIntrinsics::_getLongVolatile:
    case vmIntrinsics::_getFloatVolatile:
    case vmIntrinsics::_getDoubleVolatile:
    case vmIntrinsics::_putReferenceVolatile:
    case vmIntrinsics::_putBooleanVolatile:
    case vmIntrinsics::_putByteVolatile:
    case vmIntrinsics::_putShortVolatile:
    case vmIntrinsics::_putCharVolatile:
    case vmIntrinsics::_putIntVolatile:
    case vmIntrinsics::_putLongVolatile:
    case vmIntrinsics::_putFloatVolatile:
    case vmIntrinsics::_putDoubleVolatile:

    case vmIntrinsics::_getReferenceAcquire:
    case vmIntrinsics::_getBooleanAcquire:
    case vmIntrinsics::_getByteAcquire:
    case vmIntrinsics::_getShortAcquire:
    case vmIntrinsics::_getCharAcquire:
    case vmIntrinsics::_getIntAcquire:
    case vmIntrinsics::_getLongAcquire:
    case vmIntrinsics::_getFloatAcquire:
    case vmIntrinsics::_getDoubleAcquire:
    case vmIntrinsics::_putReferenceRelease:
    case vmIntrinsics::_putBooleanRelease:
    case vmIntrinsics::_putByteRelease:
    case vmIntrinsics::_putShortRelease:
    case vmIntrinsics::_putCharRelease:
    case vmIntrinsics::_putIntRelease:
    case vmIntrinsics::_putLongRelease:
    case vmIntrinsics::_putFloatRelease:
    case vmIntrinsics::_putDoubleRelease:

    case vmIntrinsics::_getReferenceOpaque:
    case vmIntrinsics::_getBooleanOpaque:
    case vmIntrinsics::_getByteOpaque:
    case vmIntrinsics::_getShortOpaque:
    case vmIntrinsics::_getCharOpaque:
    case vmIntrinsics::_getIntOpaque:
    case vmIntrinsics::_getLongOpaque:
    case vmIntrinsics::_getFloatOpaque:
    case vmIntrinsics::_getDoubleOpaque:
    case vmIntrinsics::_putReferenceOpaque:
    case vmIntrinsics::_putBooleanOpaque:
    case vmIntrinsics::_putByteOpaque:
    case vmIntrinsics::_putShortOpaque:
    case vmIntrinsics::_putCharOpaque:
    case vmIntrinsics::_putIntOpaque:
    case vmIntrinsics::_putLongOpaque:
    case vmIntrinsics::_putFloatOpaque:
    case vmIntrinsics::_putDoubleOpaque:

    // Object monitor notifications.
    case vmIntrinsics::_notify:
    case vmIntrinsics::_notifyAll:

    // bitcast
    case vmIntrinsics::_floatToRawIntBits:
    case vmIntrinsics::_intBitsToFloat:
    case vmIntrinsics::_doubleToRawLongBits:
    case vmIntrinsics::_longBitsToDouble:

    // floatToIntBits/doubleToLongBits: no CPU gating needed, same bucket as
    // the other InlineMathNatives-only intrinsics above (min/max/fma) --
    // disabled_by_jvm_flags() only checks InlineMathNatives for these two IDs,
    // no hardware feature check. The NaN-canonicalizing compare+select this
    // lowers to (see lower_fp_to_bits_canonical) is always legal IR.
    case vmIntrinsics::_floatToIntBits:
    case vmIntrinsics::_doubleToLongBits:

    // floating-point range checks
    case vmIntrinsics::_floatIsFinite:
    case vmIntrinsics::_floatIsInfinite:
    case vmIntrinsics::_doubleIsFinite:
    case vmIntrinsics::_doubleIsInfinite:

    // fence
    case vmIntrinsics::_loadFence:
    case vmIntrinsics::_storeFence:
    case vmIntrinsics::_storeStoreFence:
    case vmIntrinsics::_fullFence:

    // Preconditions
    case vmIntrinsics::_Preconditions_checkIndex:
    case vmIntrinsics::_Preconditions_checkLongIndex:

    // compare unsigned
    case vmIntrinsics::_compareUnsigned_i:
    case vmIntrinsics::_compareUnsigned_l:

    // divide unsigned
    case vmIntrinsics::_divideUnsigned_i:
    case vmIntrinsics::_divideUnsigned_l:
    // unsigned remainder
    case vmIntrinsics::_remainderUnsigned_i:
    case vmIntrinsics::_remainderUnsigned_l:

    // count leading/trailing zeros
    // No CPU gating: LLVM lowers ctlz/cttz to native sequences on both x86-64
    // (bsr/bsf fallback when LZCNT/TZCNT are absent) and aarch64 (CLZ, RBIT+CLZ),
    // never to a libcall. Matches C2, which always intrinsifies these.
    case vmIntrinsics::_numberOfLeadingZeros_i:
    case vmIntrinsics::_numberOfLeadingZeros_l:
    case vmIntrinsics::_numberOfTrailingZeros_i:
    case vmIntrinsics::_numberOfTrailingZeros_l:

    // reverse: LLVM bitreverse has exact i32/i64 Java operand widths and
    // lowers to a target-appropriate instruction sequence.
    case vmIntrinsics::_reverse_i:
    case vmIntrinsics::_reverse_l:

    // reverseBytes: full-width variants are direct bswap; narrow variants need
    // explicit zero/sign-extension semantics.
    case vmIntrinsics::_reverseBytes_i:
    case vmIntrinsics::_reverseBytes_l:
    case vmIntrinsics::_reverseBytes_s:
    case vmIntrinsics::_reverseBytes_c:

    // Math.{add,subtract,multiply,increment,decrement,negate}Exact:
    // UseMathExactIntrinsics and InlineMathNatives are enforced by
    // vmIntrinsics::is_disabled_by_flags(), which the caller
    // (try_lower_intrinsic()) already invokes unconditionally after
    // is_supported() returns true, so no extra check is needed here.
    case vmIntrinsics::_addExactI:
    case vmIntrinsics::_addExactL:
    case vmIntrinsics::_subtractExactI:
    case vmIntrinsics::_subtractExactL:
    case vmIntrinsics::_multiplyExactI:
    case vmIntrinsics::_multiplyExactL:
    case vmIntrinsics::_incrementExactI:
    case vmIntrinsics::_incrementExactL:
    case vmIntrinsics::_decrementExactI:
    case vmIntrinsics::_decrementExactL:
    case vmIntrinsics::_negateExactI:
    case vmIntrinsics::_negateExactL:

    // Math.multiplyHigh/unsignedMultiplyHigh: no CPU gating and no dedicated
    // VM flag either (unlike e.g. CRC32/AES/FMA) -- disabled_by_jvm_flags()
    // doesn't gate these IDs at all. The widen-to-i128/multiply/shift IR
    // always lowers validly: plain integer multiply and shift on i128 are
    // legal on every target Jeandle supports.
    case vmIntrinsics::_multiplyHigh:
    case vmIntrinsics::_unsignedMultiplyHigh:

    // arraycopy
    case vmIntrinsics::_arraycopy:
    case vmIntrinsics::_copyMemory:
    case vmIntrinsics::_clone:
    case vmIntrinsics::_copyOf:
    case vmIntrinsics::_copyOfRange:
    // hash code
    case vmIntrinsics::_hashCode:
    case vmIntrinsics::_identityHashCode:

    case vmIntrinsics::_encodeISOArray:
    case vmIntrinsics::_encodeByteISOArray:
    case vmIntrinsics::_encodeAsciiArray:
    case vmIntrinsics::_countPositives:
    case vmIntrinsics::_isDigit:
    case vmIntrinsics::_isLowerCase:
    case vmIntrinsics::_isUpperCase:
    case vmIntrinsics::_isWhitespace:
      return true;

    // String operations over Latin1 and native-endian UTF16 arrays.
    case vmIntrinsics::_compareToL:
    case vmIntrinsics::_compareToU:
    case vmIntrinsics::_compareToLU:
    case vmIntrinsics::_compareToUL:
    case vmIntrinsics::_indexOfL:
    case vmIntrinsics::_indexOfU:
    case vmIntrinsics::_indexOfUL:
    case vmIntrinsics::_indexOfIL:
    case vmIntrinsics::_indexOfIU:
    case vmIntrinsics::_indexOfIUL:
    case vmIntrinsics::_indexOfL_char:
    case vmIntrinsics::_indexOfU_char:
    case vmIntrinsics::_equalsL:
    case vmIntrinsics::_equalsU:
    case vmIntrinsics::_toBytesStringU:
    case vmIntrinsics::_getCharsStringU:
    case vmIntrinsics::_compressStringC:
    case vmIntrinsics::_compressStringB:
    case vmIntrinsics::_inflateStringC:
    case vmIntrinsics::_inflateStringB:
      return true;

    // arrayequals
    case vmIntrinsics::_equalsB:
    case vmIntrinsics::_equalsC:
    case vmIntrinsics::_equalsZ:
    case vmIntrinsics::_equalsS:
    case vmIntrinsics::_equalsI:
    case vmIntrinsics::_equalsJ:
    case vmIntrinsics::_equalsF:
    case vmIntrinsics::_equalsD:
      return true;

    // Checksums and Base64 use conditionally generated platform stubs.
    case vmIntrinsics::_updateCRC32:
    case vmIntrinsics::_updateBytesCRC32:
    case vmIntrinsics::_updateByteBufferCRC32:
    case vmIntrinsics::_updateBytesCRC32C:
    case vmIntrinsics::_updateDirectByteBufferCRC32C:
    case vmIntrinsics::_updateBytesAdler32:
    case vmIntrinsics::_updateByteBufferAdler32:
    case vmIntrinsics::_base64_encodeBlock:
    case vmIntrinsics::_base64_decodeBlock:
      return true;

    // Single-block digest compression (MD5 and the SHA family).
    // Availability is checked again by the
    // lowering because platform stubs are generated conditionally.
    case vmIntrinsics::_md5_implCompress:
    case vmIntrinsics::_sha_implCompress:
    case vmIntrinsics::_sha2_implCompress:
    case vmIntrinsics::_sha5_implCompress:
    case vmIntrinsics::_sha3_implCompress:

    // Crypto and digest stub intrinsics. As with SHA, the lowering re-checks
    // availability: per-algorithm Use*Intrinsics flags via
    // vmIntrinsics::is_disabled_by_flags (called by try_lower_intrinsic) and
    // platform stub generation via JeandleRuntimeRoutine::find_routine_entry.
    case vmIntrinsics::_digestBase_implCompressMB:
    case vmIntrinsics::_aescrypt_encryptBlock:
    case vmIntrinsics::_aescrypt_decryptBlock:
    case vmIntrinsics::_cipherBlockChaining_encryptAESCrypt:
    case vmIntrinsics::_cipherBlockChaining_decryptAESCrypt:
    case vmIntrinsics::_electronicCodeBook_encryptAESCrypt:
    case vmIntrinsics::_electronicCodeBook_decryptAESCrypt:
    case vmIntrinsics::_counterMode_AESCrypt:
    case vmIntrinsics::_galoisCounterMode_AESCrypt:
    case vmIntrinsics::_ghash_processBlocks:
    case vmIntrinsics::_chacha20Block:
    case vmIntrinsics::_poly1305_processBlocks:
      return true;

    case vmIntrinsics::_multiplyToLen:
    case vmIntrinsics::_squareToLen:
    case vmIntrinsics::_mulAdd:
    case vmIntrinsics::_montgomeryMultiply:
    case vmIntrinsics::_montgomerySquare:
    case vmIntrinsics::_bigIntegerRightShiftWorker:
    case vmIntrinsics::_bigIntegerLeftShiftWorker:
      return true;

    // StringUTF16 trusted single-code-unit access
    case vmIntrinsics::_getCharStringU:
    case vmIntrinsics::_putCharStringU:
      return true;

    default:
      return false;
  }
}

bool JeandleIntrinsicLowering::classify_unsafe_atomic(
    vmIntrinsics::ID id, UnsafeAtomicDesc& desc) {
  switch (id) {
    case vmIntrinsics::_compareAndSetReference:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndSetByte:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndSetShort:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndSetInt:
      desc = {T_INT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndSetLong:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_weakCompareAndSetReferencePlain:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetReferenceAcquire:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Acquire, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetReferenceRelease:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Release, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetReference:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetBytePlain:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetByteAcquire:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Acquire, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetByteRelease:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Release, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetByte:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetShortPlain:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetShortAcquire:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Acquire, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetShortRelease:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Release, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetShort:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetIntPlain:
      desc = {T_INT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetIntAcquire:
      desc = {T_INT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Acquire, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetIntRelease:
      desc = {T_INT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Release, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetInt:
      desc = {T_INT, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetLongPlain:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetLongAcquire:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Acquire, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetLongRelease:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Release, true};
      return true;
    case vmIntrinsics::_weakCompareAndSetLong:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndSet,
               UnsafeAccessKind::Volatile, true};
      return true;
    case vmIntrinsics::_compareAndExchangeReference:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndExchangeReferenceAcquire:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_compareAndExchangeReferenceRelease:
      desc = {T_OBJECT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_compareAndExchangeByte:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndExchangeByteAcquire:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_compareAndExchangeByteRelease:
      desc = {T_BYTE, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_compareAndExchangeShort:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndExchangeShortAcquire:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_compareAndExchangeShortRelease:
      desc = {T_SHORT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_compareAndExchangeInt:
      desc = {T_INT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndExchangeIntAcquire:
      desc = {T_INT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_compareAndExchangeIntRelease:
      desc = {T_INT, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_compareAndExchangeLong:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_compareAndExchangeLongAcquire:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_compareAndExchangeLongRelease:
      desc = {T_LONG, UnsafeAtomicKind::CompareAndExchange,
               UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_getAndAddByte:
      desc = {T_BYTE, UnsafeAtomicKind::GetAndAdd,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndAddShort:
      desc = {T_SHORT, UnsafeAtomicKind::GetAndAdd,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndAddInt:
      desc = {T_INT, UnsafeAtomicKind::GetAndAdd,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndAddLong:
      desc = {T_LONG, UnsafeAtomicKind::GetAndAdd,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndSetReference:
      desc = {T_OBJECT, UnsafeAtomicKind::GetAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndSetByte:
      desc = {T_BYTE, UnsafeAtomicKind::GetAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndSetShort:
      desc = {T_SHORT, UnsafeAtomicKind::GetAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndSetInt:
      desc = {T_INT, UnsafeAtomicKind::GetAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getAndSetLong:
      desc = {T_LONG, UnsafeAtomicKind::GetAndSet,
               UnsafeAccessKind::Volatile, false};
      return true;
    default:
      return false;
  }
}

bool JeandleIntrinsicLowering::classify_unsafe_memory_access(
    vmIntrinsics::ID id, UnsafeAccessDesc& desc) {
  switch (id) {
    case vmIntrinsics::_getReference:
      desc = {T_OBJECT, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getBoolean:
      desc = {T_BOOLEAN, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getByte:
      desc = {T_BYTE, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getShort:
      desc = {T_SHORT, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getChar:
      desc = {T_CHAR, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getInt:
      desc = {T_INT, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getLong:
      desc = {T_LONG, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getFloat:
      desc = {T_FLOAT, false, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_getDouble:
      desc = {T_DOUBLE, false, UnsafeAccessKind::Relaxed, false};
      return true;

    case vmIntrinsics::_putReference:
      desc = {T_OBJECT, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putBoolean:
      desc = {T_BOOLEAN, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putByte:
      desc = {T_BYTE, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putShort:
      desc = {T_SHORT, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putChar:
      desc = {T_CHAR, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putInt:
      desc = {T_INT, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putLong:
      desc = {T_LONG, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putFloat:
      desc = {T_FLOAT, true, UnsafeAccessKind::Relaxed, false};
      return true;
    case vmIntrinsics::_putDouble:
      desc = {T_DOUBLE, true, UnsafeAccessKind::Relaxed, false};
      return true;

    case vmIntrinsics::_getShortUnaligned:
      desc = {T_SHORT, false, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_getCharUnaligned:
      desc = {T_CHAR, false, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_getIntUnaligned:
      desc = {T_INT, false, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_getLongUnaligned:
      desc = {T_LONG, false, UnsafeAccessKind::Relaxed, true};
      return true;

    case vmIntrinsics::_putShortUnaligned:
      desc = {T_SHORT, true, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_putCharUnaligned:
      desc = {T_CHAR, true, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_putIntUnaligned:
      desc = {T_INT, true, UnsafeAccessKind::Relaxed, true};
      return true;
    case vmIntrinsics::_putLongUnaligned:
      desc = {T_LONG, true, UnsafeAccessKind::Relaxed, true};
      return true;

    case vmIntrinsics::_getReferenceVolatile:
      desc = {T_OBJECT, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getBooleanVolatile:
      desc = {T_BOOLEAN, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getByteVolatile:
      desc = {T_BYTE, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getShortVolatile:
      desc = {T_SHORT, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getCharVolatile:
      desc = {T_CHAR, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getIntVolatile:
      desc = {T_INT, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getLongVolatile:
      desc = {T_LONG, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getFloatVolatile:
      desc = {T_FLOAT, false, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_getDoubleVolatile:
      desc = {T_DOUBLE, false, UnsafeAccessKind::Volatile, false};
      return true;

    case vmIntrinsics::_putReferenceVolatile:
      desc = {T_OBJECT, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putBooleanVolatile:
      desc = {T_BOOLEAN, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putByteVolatile:
      desc = {T_BYTE, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putShortVolatile:
      desc = {T_SHORT, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putCharVolatile:
      desc = {T_CHAR, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putIntVolatile:
      desc = {T_INT, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putLongVolatile:
      desc = {T_LONG, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putFloatVolatile:
      desc = {T_FLOAT, true, UnsafeAccessKind::Volatile, false};
      return true;
    case vmIntrinsics::_putDoubleVolatile:
      desc = {T_DOUBLE, true, UnsafeAccessKind::Volatile, false};
      return true;

    case vmIntrinsics::_getReferenceAcquire:
      desc = {T_OBJECT, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getBooleanAcquire:
      desc = {T_BOOLEAN, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getByteAcquire:
      desc = {T_BYTE, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getShortAcquire:
      desc = {T_SHORT, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getCharAcquire:
      desc = {T_CHAR, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getIntAcquire:
      desc = {T_INT, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getLongAcquire:
      desc = {T_LONG, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getFloatAcquire:
      desc = {T_FLOAT, false, UnsafeAccessKind::Acquire, false};
      return true;
    case vmIntrinsics::_getDoubleAcquire:
      desc = {T_DOUBLE, false, UnsafeAccessKind::Acquire, false};
      return true;

    case vmIntrinsics::_putReferenceRelease:
      desc = {T_OBJECT, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putBooleanRelease:
      desc = {T_BOOLEAN, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putByteRelease:
      desc = {T_BYTE, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putShortRelease:
      desc = {T_SHORT, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putCharRelease:
      desc = {T_CHAR, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putIntRelease:
      desc = {T_INT, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putLongRelease:
      desc = {T_LONG, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putFloatRelease:
      desc = {T_FLOAT, true, UnsafeAccessKind::Release, false};
      return true;
    case vmIntrinsics::_putDoubleRelease:
      desc = {T_DOUBLE, true, UnsafeAccessKind::Release, false};
      return true;

    case vmIntrinsics::_getReferenceOpaque:
      desc = {T_OBJECT, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getBooleanOpaque:
      desc = {T_BOOLEAN, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getByteOpaque:
      desc = {T_BYTE, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getShortOpaque:
      desc = {T_SHORT, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getCharOpaque:
      desc = {T_CHAR, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getIntOpaque:
      desc = {T_INT, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getLongOpaque:
      desc = {T_LONG, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getFloatOpaque:
      desc = {T_FLOAT, false, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_getDoubleOpaque:
      desc = {T_DOUBLE, false, UnsafeAccessKind::Opaque, false};
      return true;

    case vmIntrinsics::_putReferenceOpaque:
      desc = {T_OBJECT, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putBooleanOpaque:
      desc = {T_BOOLEAN, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putByteOpaque:
      desc = {T_BYTE, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putShortOpaque:
      desc = {T_SHORT, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putCharOpaque:
      desc = {T_CHAR, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putIntOpaque:
      desc = {T_INT, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putLongOpaque:
      desc = {T_LONG, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putFloatOpaque:
      desc = {T_FLOAT, true, UnsafeAccessKind::Opaque, false};
      return true;
    case vmIntrinsics::_putDoubleOpaque:
      desc = {T_DOUBLE, true, UnsafeAccessKind::Opaque, false};
      return true;

    default:
      return false;
  }
}

// =============================================================================
// lower — unified flat switch
// =============================================================================

bool JeandleIntrinsicLowering::lower(vmIntrinsics::ID id, const ciMethod* target) {
  _target = target;
  UnsafeAtomicDesc atomic;
  if (classify_unsafe_atomic(id, atomic)) {
    return lower_unsafe_atomic(id);
  }
  switch (id) {
    // Simple LLVM builtins (grouped by llvm intrinsic)
    case vmIntrinsics::_dabs:
    case vmIntrinsics::_fabs:
      return emit_llvm_builtin(llvm::Intrinsic::fabs);

    case vmIntrinsics::_dsqrt:
    case vmIntrinsics::_dsqrt_strict:
      return emit_llvm_builtin(llvm::Intrinsic::sqrt);

    case vmIntrinsics::_floor:
      return emit_llvm_builtin(llvm::Intrinsic::floor);
    case vmIntrinsics::_ceil:
      return emit_llvm_builtin(llvm::Intrinsic::ceil);
    case vmIntrinsics::_rint:
      // Math.rint is statically ties-to-even; llvm.rint follows the dynamic
      // FP rounding mode. Use llvm.roundeven (FRINTN / ROUNDSD with a static
      // nearest-even immediate), matching what C2's rmode_rint emits.
      return emit_llvm_builtin(llvm::Intrinsic::roundeven);

    case vmIntrinsics::_iabs:
    case vmIntrinsics::_labs:
      return emit_llvm_builtin(llvm::Intrinsic::abs,
                                {_interp->_ir_builder.getInt1(false)});

    // Math/StrictMath.min|max(int,int): plain two's-complement signed min/max,
    // identical for both classes.
    case vmIntrinsics::_min:
    case vmIntrinsics::_min_strict:
      return emit_llvm_builtin(llvm::Intrinsic::smin);
    case vmIntrinsics::_max:
    case vmIntrinsics::_max_strict:
      return emit_llvm_builtin(llvm::Intrinsic::smax);

    // Math/StrictMath.min|max(float|double,...): llvm.minimum/maximum
    // implement IEEE-754-2019 minimum/maximum (NaN propagates, -0.0 < +0.0),
    // matching the Math.{min,max} javadoc contract exactly.
    case vmIntrinsics::_minF:
    case vmIntrinsics::_minF_strict:
    case vmIntrinsics::_minD:
    case vmIntrinsics::_minD_strict:
      return emit_llvm_builtin(llvm::Intrinsic::minimum);
    case vmIntrinsics::_maxF:
    case vmIntrinsics::_maxF_strict:
    case vmIntrinsics::_maxD:
    case vmIntrinsics::_maxD_strict:
      return emit_llvm_builtin(llvm::Intrinsic::maximum);

    // Math.fma(float|double,...): llvm.fma is always a correctly-rounded
    // single-rounding fused multiply-add (never contracted like
    // llvm.fmuladd), matching the Math.fma javadoc contract.
    case vmIntrinsics::_fmaD:
    case vmIntrinsics::_fmaF:
      return emit_llvm_builtin(llvm::Intrinsic::fma);

    // Math.copySign: llvm.copysign is bit-identical to the IEEE copySign
    // operation the javadoc specifies -- the magnitude operand with the sign
    // bit of the sign operand, copied verbatim even when the sign operand is
    // a NaN or a signed zero, leaving NaN payloads of the magnitude operand
    // unmodified. The overloaded intrinsic selects its f32/f64 form from the
    // Java return type.
    case vmIntrinsics::_dcopySign:
    case vmIntrinsics::_fcopySign:
      return emit_llvm_builtin(llvm::Intrinsic::copysign);

    // Math.signum: single unordered compare + select + copysign
    // (see lower_signum).
    case vmIntrinsics::_dsignum:
    case vmIntrinsics::_fsignum:
      return lower_signum(id);

    // Math.round: exact ties toward +infinity and Java's saturating
    // fp->int conversion (see lower_round).
    case vmIntrinsics::_roundF:
    case vmIntrinsics::_roundD:
      return lower_round(id);

    case vmIntrinsics::_bitCount_i:
    case vmIntrinsics::_bitCount_l:
      return lower_bit_count(id);

    // Integer/Long.compress/expand: arch-specific BMI2 PEXT/PDEP emission.
    // lower_bit_shuffle only emits the intrinsic -- constant arguments
    // (including ones that only later passes reveal, e.g. behind selects or
    // inlined callers) are folded on the LLVM side by the X86 target's
    // instCombineIntrinsic hook (X86InstCombineIntrinsic.cpp), which is
    // active because the optimization pipeline is built with the
    // compilation TargetMachine; TestBitShuffle covers the fold paths.
    case vmIntrinsics::_compress_i:
    case vmIntrinsics::_compress_l:
    case vmIntrinsics::_expand_i:
    case vmIntrinsics::_expand_l:
      return lower_bit_shuffle(id);

    case vmIntrinsics::_numberOfLeadingZeros_i:
    case vmIntrinsics::_numberOfLeadingZeros_l:
      return lower_count_zeros(id, llvm::Intrinsic::ctlz);
    case vmIntrinsics::_numberOfTrailingZeros_i:
    case vmIntrinsics::_numberOfTrailingZeros_l:
      return lower_count_zeros(id, llvm::Intrinsic::cttz);

    case vmIntrinsics::_reverse_i:
    case vmIntrinsics::_reverse_l:
      return emit_llvm_builtin(llvm::Intrinsic::bitreverse);

    // Keep full-width variants as direct IR instead of relying on fallback
    // invoke inlining to recover llvm.bswap.
    case vmIntrinsics::_reverseBytes_i:
    case vmIntrinsics::_reverseBytes_l:
      return emit_llvm_builtin(llvm::Intrinsic::bswap);
    // char/short need a narrow swap plus zero/sign extension (see handler).
    case vmIntrinsics::_reverseBytes_c:
    case vmIntrinsics::_reverseBytes_s:
      return lower_reverse_bytes_narrow(id);

    // Dual-path libm (JeandleUseHotspotIntrinsics, default true). Selection
    // is runtime-first (see select_dual_path_libm_callee): the StubRoutines
    // libm entry when the platform generated one, else the always-linked
    // SharedRuntime fdlibm port; the llvm builtin is used only when the flag
    // opts out or no runtime entry is registered. The default makes compiled
    // Math.{sin,cos,tan,log,log10,exp} (and pow, see lower_pow) call the very
    // routines the interpreter's Math.* entries call, so compiled and
    // interpreted execution agree bit-for-bit on x86, where both sides use
    // the same StubRoutines entry. The LLVM path instead trades that
    // agreement for compile-time constant folding: llvm.* lowers to the host
    // libm, whose results can differ from the fdlibm port by 1-2 ulp, and
    // llvm.pow additionally returns 1.0 instead of the specified NaN for
    // pow(1.0, non-finite) and pow(-1.0, +-inf).
    case vmIntrinsics::_dsin:
      return lower_dual_path_libm(llvm::Intrinsic::sin,
                                  "StubRoutines_dsin",
                                  &JeandleRuntimeRoutine::StubRoutines_dsin_callee,
                                  "SharedRuntime_dsin",
                                  &JeandleRuntimeRoutine::SharedRuntime_dsin_callee);
    case vmIntrinsics::_dcos:
      return lower_dual_path_libm(llvm::Intrinsic::cos,
                                  "StubRoutines_dcos",
                                  &JeandleRuntimeRoutine::StubRoutines_dcos_callee,
                                  "SharedRuntime_dcos",
                                  &JeandleRuntimeRoutine::SharedRuntime_dcos_callee);
    case vmIntrinsics::_dtan:
      return lower_dual_path_libm(llvm::Intrinsic::tan,
                                  "StubRoutines_dtan",
                                  &JeandleRuntimeRoutine::StubRoutines_dtan_callee,
                                  "SharedRuntime_dtan",
                                  &JeandleRuntimeRoutine::SharedRuntime_dtan_callee);
    case vmIntrinsics::_dlog:
      return lower_dual_path_libm(llvm::Intrinsic::log,
                                  "StubRoutines_dlog",
                                  &JeandleRuntimeRoutine::StubRoutines_dlog_callee,
                                  "SharedRuntime_dlog",
                                  &JeandleRuntimeRoutine::SharedRuntime_dlog_callee);
    case vmIntrinsics::_dlog10:
      return lower_dual_path_libm(llvm::Intrinsic::log10,
                                  "StubRoutines_dlog10",
                                  &JeandleRuntimeRoutine::StubRoutines_dlog10_callee,
                                  "SharedRuntime_dlog10",
                                  &JeandleRuntimeRoutine::SharedRuntime_dlog10_callee);
    case vmIntrinsics::_dexp:
      return lower_dual_path_libm(llvm::Intrinsic::exp,
                                  "StubRoutines_dexp",
                                  &JeandleRuntimeRoutine::StubRoutines_dexp_callee,
                                  "SharedRuntime_dexp",
                                  &JeandleRuntimeRoutine::SharedRuntime_dexp_callee);
    // Math.pow: two-argument dual-path call with the guarded sqrt
    // specialization for a literal 0.5 exponent (see lower_pow); the exact
    // constant-exponent identities (2.0, +-0.0) are folded on the LLVM side.
    case vmIntrinsics::_dpow:
      return lower_pow();

    // getClass
    //
    // Exact receiver types are folded later by LLVM's ConstantFieldFolding
    // pass using the GetJavaMirror VM callback. This lowering keeps the
    // dynamic JavaOp so CFF can also see type information propagated by the
    // inline/PEA pipeline.
    //
    // TODO: Optimize the comparison between class pointers.
    case vmIntrinsics::_getClass:
      return lower_java_op("jeandle.get_class",
                           {CTRL_NONE, MEM_READ});

    case vmIntrinsics::_getCallerClass:
      return lower_caller_class();

    case vmIntrinsics::_currentTimeMillis:
      return lower_native_time_func(
          JeandleRuntimeRoutine::os_javaTimeMillis_callee(_interp->_module));
    case vmIntrinsics::_nanoTime:
      return lower_native_time_func(
          JeandleRuntimeRoutine::os_javaTimeNanos_callee(_interp->_module));

    // Thread.currentThread()
    case vmIntrinsics::_currentThread:
      // TODO: Exploit !changes_current_thread() on the compilation root to merge
      // repeated queries while preserving oop relocation across safepoints.
      return lower_java_op("jeandle.current_thread_obj",
                           {CTRL_NONE, MEM_READ});

    case vmIntrinsics::_currentCarrierThread:
      return lower_java_op("jeandle.current_carrier_thread_obj", {CTRL_NONE, MEM_READ});
    case vmIntrinsics::_scopedValueCache:
      return lower_java_op("jeandle.scoped_value_cache", {CTRL_NONE, MEM_READ});
    case vmIntrinsics::_setScopedValueCache:
      return lower_java_op("jeandle.set_scoped_value_cache", {CTRL_NONE, MEM_READ | MEM_WRITE});
    case vmIntrinsics::_setCurrentThread:
      if (!JeandleCompilation::current()->method()->changes_current_thread()) {
        return false;
      }
      return lower_java_op("jeandle.set_current_thread_obj", {CTRL_NONE, MEM_READ | MEM_WRITE});
#if INCLUDE_JVMTI
    case vmIntrinsics::_notifyJvmtiVThreadStart:
    case vmIntrinsics::_notifyJvmtiVThreadEnd:
    case vmIntrinsics::_notifyJvmtiVThreadMount:
    case vmIntrinsics::_notifyJvmtiVThreadUnmount:
    case vmIntrinsics::_notifyJvmtiVThreadHideFrames:
      return lower_jvmti_notify(id);
#endif
    case vmIntrinsics::_getObjectSize:
      return lower_object_size();

    // Class queries
    case vmIntrinsics::_isArray:
    case vmIntrinsics::_isPrimitive:
    case vmIntrinsics::_isInterface:
    case vmIntrinsics::_isHidden:
      return lower_class_boolean_query(id);
    case vmIntrinsics::_getModifiers:
    case vmIntrinsics::_getClassAccessFlags:
      return lower_class_flags_query(id);
    case vmIntrinsics::_isInstance:
      return lower_class_is_instance();
    case vmIntrinsics::_getSuperclass:
      return lower_class_get_superclass();
    case vmIntrinsics::_Class_cast:
      return lower_class_cast();
    case vmIntrinsics::_isAssignableFrom:
      return lower_class_is_assignable_from();

    // Reference*
    case vmIntrinsics::_Reference_get:
      return lower_java_op("jeandle.reference_get",
                           {CTRL_NONE, MEM_READ | MEM_WRITE});
    case vmIntrinsics::_Reference_refersTo0:
    case vmIntrinsics::_PhantomReference_refersTo0:
      return lower_java_op("jeandle.reference_refers_to",
                           {CTRL_NONE, MEM_READ | MEM_WRITE});

    case vmIntrinsics::_vectorizedMismatch:
      return lower_vectorized_mismatch();

    case vmIntrinsics::_vectorizedHashCode:
      return lower_vectorized_hashcode();

    // newArray
    case vmIntrinsics::_newArray:
      return lower_new_array();
    case vmIntrinsics::_getLength:
      return lower_reflect_array_length();
    case vmIntrinsics::_allocateUninitializedArray:
      return lower_unsafe_allocate_array();

    // Unsafe.allocateInstance
    case vmIntrinsics::_allocateInstance:
      return lower_unsafe_allocate_instance();

    // Unsafe plain, volatile, ordered, and unaligned memory access
    case vmIntrinsics::_getReference:
    case vmIntrinsics::_getBoolean:
    case vmIntrinsics::_getByte:
    case vmIntrinsics::_getShort:
    case vmIntrinsics::_getChar:
    case vmIntrinsics::_getInt:
    case vmIntrinsics::_getLong:
    case vmIntrinsics::_getFloat:
    case vmIntrinsics::_getDouble:
    case vmIntrinsics::_putReference:
    case vmIntrinsics::_putBoolean:
    case vmIntrinsics::_putByte:
    case vmIntrinsics::_putShort:
    case vmIntrinsics::_putChar:
    case vmIntrinsics::_putInt:
    case vmIntrinsics::_putLong:
    case vmIntrinsics::_putFloat:
    case vmIntrinsics::_putDouble:

    case vmIntrinsics::_getShortUnaligned:
    case vmIntrinsics::_getCharUnaligned:
    case vmIntrinsics::_getIntUnaligned:
    case vmIntrinsics::_getLongUnaligned:
    case vmIntrinsics::_putShortUnaligned:
    case vmIntrinsics::_putCharUnaligned:
    case vmIntrinsics::_putIntUnaligned:
    case vmIntrinsics::_putLongUnaligned:

    case vmIntrinsics::_getReferenceVolatile:
    case vmIntrinsics::_getBooleanVolatile:
    case vmIntrinsics::_getByteVolatile:
    case vmIntrinsics::_getShortVolatile:
    case vmIntrinsics::_getCharVolatile:
    case vmIntrinsics::_getIntVolatile:
    case vmIntrinsics::_getLongVolatile:
    case vmIntrinsics::_getFloatVolatile:
    case vmIntrinsics::_getDoubleVolatile:
    case vmIntrinsics::_putReferenceVolatile:
    case vmIntrinsics::_putBooleanVolatile:
    case vmIntrinsics::_putByteVolatile:
    case vmIntrinsics::_putShortVolatile:
    case vmIntrinsics::_putCharVolatile:
    case vmIntrinsics::_putIntVolatile:
    case vmIntrinsics::_putLongVolatile:
    case vmIntrinsics::_putFloatVolatile:
    case vmIntrinsics::_putDoubleVolatile:
    case vmIntrinsics::_getReferenceAcquire:
    case vmIntrinsics::_getBooleanAcquire:
    case vmIntrinsics::_getByteAcquire:
    case vmIntrinsics::_getShortAcquire:
    case vmIntrinsics::_getCharAcquire:
    case vmIntrinsics::_getIntAcquire:
    case vmIntrinsics::_getLongAcquire:
    case vmIntrinsics::_getFloatAcquire:
    case vmIntrinsics::_getDoubleAcquire:
    case vmIntrinsics::_putReferenceRelease:
    case vmIntrinsics::_putBooleanRelease:
    case vmIntrinsics::_putByteRelease:
    case vmIntrinsics::_putShortRelease:
    case vmIntrinsics::_putCharRelease:
    case vmIntrinsics::_putIntRelease:
    case vmIntrinsics::_putLongRelease:
    case vmIntrinsics::_putFloatRelease:
    case vmIntrinsics::_putDoubleRelease:
    case vmIntrinsics::_getReferenceOpaque:
    case vmIntrinsics::_getBooleanOpaque:
    case vmIntrinsics::_getByteOpaque:
    case vmIntrinsics::_getShortOpaque:
    case vmIntrinsics::_getCharOpaque:
    case vmIntrinsics::_getIntOpaque:
    case vmIntrinsics::_getLongOpaque:
    case vmIntrinsics::_getFloatOpaque:
    case vmIntrinsics::_getDoubleOpaque:
    case vmIntrinsics::_putReferenceOpaque:
    case vmIntrinsics::_putBooleanOpaque:
    case vmIntrinsics::_putByteOpaque:
    case vmIntrinsics::_putShortOpaque:
    case vmIntrinsics::_putCharOpaque:
    case vmIntrinsics::_putIntOpaque:
    case vmIntrinsics::_putLongOpaque:
    case vmIntrinsics::_putFloatOpaque:
    case vmIntrinsics::_putDoubleOpaque:
      return lower_unsafe_memory_access(id);

    case vmIntrinsics::_notify:
    case vmIntrinsics::_notifyAll:
      return lower_object_notify(id);

    // bitcast
    case vmIntrinsics::_floatToRawIntBits:
    case vmIntrinsics::_intBitsToFloat:
    case vmIntrinsics::_doubleToRawLongBits:
    case vmIntrinsics::_longBitsToDouble:
      return lower_llvm_bitcast();

    // floatToIntBits/doubleToLongBits
    case vmIntrinsics::_floatToIntBits:
    case vmIntrinsics::_doubleToLongBits:
      return lower_fp_to_bits_canonical(id);

    // floating-point range checks
    case vmIntrinsics::_floatIsFinite:
    case vmIntrinsics::_floatIsInfinite:
    case vmIntrinsics::_doubleIsFinite:
    case vmIntrinsics::_doubleIsInfinite:
      return lower_fp_range_check(id);

    // floatToFloat16/float16ToFloat
    case vmIntrinsics::_floatToFloat16:
    case vmIntrinsics::_float16ToFloat:
      return lower_float16_convert(id);

    // fence
    case vmIntrinsics::_loadFence:
    case vmIntrinsics::_storeFence:
    case vmIntrinsics::_storeStoreFence:
    case vmIntrinsics::_fullFence:
      return lower_llvm_fence(id);

    // onSpinWait
    case vmIntrinsics::_onSpinWait:
      return lower_spin_wait_hint();

    // writeback0
    case vmIntrinsics::_writeback0:
      return lower_writeback0();

    // writebackPreSync0 / writebackPostSync0
    case vmIntrinsics::_writebackPreSync0:
    case vmIntrinsics::_writebackPostSync0:
      return lower_writeback_sync(id);

    // Preconditions
    case vmIntrinsics::_Preconditions_checkIndex:
      return lower_preconditions_check_index(T_INT);
    case vmIntrinsics::_Preconditions_checkLongIndex:
      return lower_preconditions_check_index(T_LONG);

    // CompareUnsigned
    case vmIntrinsics::_compareUnsigned_i:
    case vmIntrinsics::_compareUnsigned_l:
      return lower_compare_unsigned(id);

    // divide unsigned
    case vmIntrinsics::_divideUnsigned_i:
    case vmIntrinsics::_divideUnsigned_l:
      return lower_divide_unsigned(id);
    // RemainderUnsigned
    case vmIntrinsics::_remainderUnsigned_i:
    case vmIntrinsics::_remainderUnsigned_l:
      return lower_remainder_unsigned(id);

    // addExact and the other exact-arithmetic intrinsics share the same
    // overflow-trap path implemented by lower_exact_arith.
    case vmIntrinsics::_addExactI:
    case vmIntrinsics::_addExactL:
      return lower_exact_arith(id, llvm::Intrinsic::sadd_with_overflow);

    // subtractExact/decrementExact/negateExact all reduce to
    // llvm.ssub.with.overflow (see lower_exact_arith).
    case vmIntrinsics::_subtractExactI:
    case vmIntrinsics::_subtractExactL:
    case vmIntrinsics::_decrementExactI:
    case vmIntrinsics::_decrementExactL:
    case vmIntrinsics::_negateExactI:
    case vmIntrinsics::_negateExactL:
      return lower_exact_arith(id, llvm::Intrinsic::ssub_with_overflow);

    case vmIntrinsics::_multiplyExactI:
    case vmIntrinsics::_multiplyExactL:
      return lower_exact_arith(id, llvm::Intrinsic::smul_with_overflow);

    case vmIntrinsics::_incrementExactI:
    case vmIntrinsics::_incrementExactL:
      return lower_exact_arith(id, llvm::Intrinsic::sadd_with_overflow);

    case vmIntrinsics::_multiplyHigh:
    case vmIntrinsics::_unsignedMultiplyHigh:
      return lower_multiply_high(id);

    // arraycopy
    case vmIntrinsics::_arraycopy:
      return lower_arraycopy();
    case vmIntrinsics::_copyMemory:
      return lower_unsafe_copy_memory();
    case vmIntrinsics::_clone:
      return lower_object_clone();
    case vmIntrinsics::_copyOf:
      return lower_arrays_copy_of(false);
    case vmIntrinsics::_copyOfRange:
      return lower_arrays_copy_of(true);

    case vmIntrinsics::_compareToL:
    case vmIntrinsics::_compareToU:
    case vmIntrinsics::_compareToLU:
    case vmIntrinsics::_compareToUL:
    case vmIntrinsics::_indexOfL:
    case vmIntrinsics::_indexOfU:
    case vmIntrinsics::_indexOfUL:
    case vmIntrinsics::_indexOfIL:
    case vmIntrinsics::_indexOfIU:
    case vmIntrinsics::_indexOfIUL:
    case vmIntrinsics::_indexOfL_char:
    case vmIntrinsics::_indexOfU_char:
    case vmIntrinsics::_equalsL:
    case vmIntrinsics::_equalsU:
    case vmIntrinsics::_toBytesStringU:
    case vmIntrinsics::_getCharsStringU:
    case vmIntrinsics::_compressStringC:
    case vmIntrinsics::_compressStringB:
    case vmIntrinsics::_inflateStringC:
    case vmIntrinsics::_inflateStringB:
      return lower_string_intrinsic(id);

    case vmIntrinsics::_encodeISOArray:
    case vmIntrinsics::_encodeByteISOArray:
    case vmIntrinsics::_encodeAsciiArray:
    case vmIntrinsics::_countPositives:
    case vmIntrinsics::_isDigit:
    case vmIntrinsics::_isLowerCase:
    case vmIntrinsics::_isUpperCase:
    case vmIntrinsics::_isWhitespace:
      return lower_character_intrinsic(id);

    // Arrays.equals
    case vmIntrinsics::_equalsB:
      return lower_arrayequals(T_BYTE);
    case vmIntrinsics::_equalsC:
      return lower_arrayequals(T_CHAR);
    case vmIntrinsics::_equalsZ:
      return lower_arrayequals(T_BOOLEAN);
    case vmIntrinsics::_equalsS:
      return lower_arrayequals(T_SHORT);
    case vmIntrinsics::_equalsI:
      return lower_arrayequals(T_INT);
    case vmIntrinsics::_equalsJ:
      return lower_arrayequals(T_LONG);
    case vmIntrinsics::_equalsF:
      return lower_arrayequals(T_FLOAT);
    case vmIntrinsics::_equalsD:
      return lower_arrayequals(T_DOUBLE);

    case vmIntrinsics::_updateCRC32:
      return lower_update_crc32();
    case vmIntrinsics::_updateBytesCRC32:
    case vmIntrinsics::_updateByteBufferCRC32:
    case vmIntrinsics::_updateBytesCRC32C:
    case vmIntrinsics::_updateDirectByteBufferCRC32C:
    case vmIntrinsics::_updateBytesAdler32:
    case vmIntrinsics::_updateByteBufferAdler32:
      return lower_update_checksum(id);

    case vmIntrinsics::_base64_encodeBlock:
    case vmIntrinsics::_base64_decodeBlock:
      return lower_base64(id);

    case vmIntrinsics::_md5_implCompress:
    case vmIntrinsics::_sha_implCompress:
    case vmIntrinsics::_sha2_implCompress:
    case vmIntrinsics::_sha5_implCompress:
    case vmIntrinsics::_sha3_implCompress:
      return lower_digestBase_implCompress(id);

    case vmIntrinsics::_multiplyToLen:
    case vmIntrinsics::_squareToLen:
    case vmIntrinsics::_mulAdd:
    case vmIntrinsics::_montgomeryMultiply:
    case vmIntrinsics::_montgomerySquare:
    case vmIntrinsics::_bigIntegerRightShiftWorker:
    case vmIntrinsics::_bigIntegerLeftShiftWorker:
      return lower_big_integer(id);

    // Multi-block digest compression (per-receiver-algorithm guarded).
    case vmIntrinsics::_digestBase_implCompressMB:
      return lower_digestBase_implCompressMB();

    // AESCrypt single-block encrypt/decrypt (unguarded stub bridge).
    case vmIntrinsics::_aescrypt_encryptBlock:
    case vmIntrinsics::_aescrypt_decryptBlock:
      return lower_aescrypt_block(id);

    // Guarded AES block-cipher modes (CBC and ECB).
    case vmIntrinsics::_cipherBlockChaining_encryptAESCrypt:
    case vmIntrinsics::_cipherBlockChaining_decryptAESCrypt:
    case vmIntrinsics::_electronicCodeBook_encryptAESCrypt:
    case vmIntrinsics::_electronicCodeBook_decryptAESCrypt:
      return lower_block_cipher_mode(id);

    // Counter-mode AES, guarded on the embedded cipher's runtime type.
    case vmIntrinsics::_counterMode_AESCrypt:
      return lower_counter_mode();

    // Combined AES-GCM crypt+GHASH, guarded on the gctr's embedded cipher.
    case vmIntrinsics::_galoisCounterMode_AESCrypt:
      return lower_galois_counter_mode();

    // GHASH multi-block MAC: direct stub bridge, no receiver-type guard.
    case vmIntrinsics::_ghash_processBlocks:
      return lower_ghash_process_blocks();

    // ChaCha20 block keystream: direct stub bridge, no receiver-type guard.
    case vmIntrinsics::_chacha20Block:
      return lower_chacha20_block();

    // Poly1305 multi-block MAC: direct stub bridge, no receiver-type guard.
    case vmIntrinsics::_poly1305_processBlocks:
      return lower_poly1305_process_blocks();

    // HashCode
    case vmIntrinsics::_identityHashCode:
    case vmIntrinsics::_hashCode:
      return lower_hash_code(id);

    // StringUTF16 trusted single-code-unit access.
    case vmIntrinsics::_getCharStringU:
      return lower_string_char_access(/*is_store=*/false);
    case vmIntrinsics::_putCharStringU:
      return lower_string_char_access(/*is_store=*/true);

    default:
      return false;
  }
}

// =============================================================================
// Unsafe memory access
// =============================================================================

static bool base_is_null_or_unknown(llvm::Value* base) {
  return llvm::isa<llvm::ConstantPointerNull>(base) ||
         llvm::isa<llvm::UndefValue>(base);
}

static bool base_is_statically_nullable(
    const llvm::Value* base, const llvm::DataLayout& data_layout) {
  // PoisonValue is a subclass of UndefValue, so this also rejects poison.
  if (llvm::isa<llvm::ConstantPointerNull>(base) ||
      llvm::isa<llvm::UndefValue>(base)) {
    return true;
  }

  llvm::SimplifyQuery query(data_layout);
  return !llvm::isKnownNonZero(base, query);
}

static llvm::AtomicOrdering llvm_ordering_for(UnsafeAccessKind kind) {
  switch (kind) {
    case UnsafeAccessKind::Relaxed:
      return llvm::AtomicOrdering::Unordered;
    case UnsafeAccessKind::Opaque:
      return llvm::AtomicOrdering::Monotonic;
    case UnsafeAccessKind::Acquire:
      return llvm::AtomicOrdering::Acquire;
    case UnsafeAccessKind::Release:
      return llvm::AtomicOrdering::Release;
    case UnsafeAccessKind::Volatile:
      return llvm::AtomicOrdering::SequentiallyConsistent;
  }
  return llvm::AtomicOrdering::Unordered;
}

static llvm::Type* unsafe_unaligned_combine_type(
    BasicType type, llvm::LLVMContext& context) {
  switch (type) {
    case T_SHORT:
    case T_CHAR:
      return llvm::Type::getInt16Ty(context);
    case T_FLOAT:
    case T_INT:
      return llvm::Type::getInt32Ty(context);
    case T_DOUBLE:
    case T_LONG:
      return llvm::Type::getInt64Ty(context);
    default:
      ShouldNotReachHere();
      return nullptr;
  }
}

static uint64_t unsafe_natural_alignment(BasicType type) {
  switch (type) {
    case T_BOOLEAN:
    case T_BYTE:
      return 1;
    case T_SHORT:
    case T_CHAR:
      return 2;
    case T_INT:
    case T_FLOAT:
      return 4;
    case T_LONG:
    case T_DOUBLE:
      return 8;
    default:
      ShouldNotReachHere();
      return 1;
  }
}

static unsigned int unsafe_known_trailing_zero_bits(
    llvm::Value* value, const llvm::DataLayout& data_layout) {
  if (!llvm::isa<llvm::IntegerType>(value->getType())) {
    return 0;
  }

  const llvm::KnownBits known = llvm::computeKnownBits(value, data_layout);
  return known.Zero.countTrailingOnes();
}

static uint64_t unsafe_proven_alignment(
    llvm::Value* base, llvm::Value* offset, BasicType type,
    const llvm::DataLayout& data_layout) {
  const uint64_t required = unsafe_natural_alignment(type);
  // Natural Unsafe accesses need at most 8-byte alignment; cap the shift to
  // avoid undefined behavior for a known-zero i64.
  const unsigned int trailing_zeros =
      MIN2(unsafe_known_trailing_zero_bits(offset, data_layout), 6U);
  const uint64_t offset_alignment =
      uint64_t(1) << trailing_zeros;

  // A null primitive base denotes a native address, so its alignment is the
  // alignment of the offset. A mixed base must also support the native case;
  // Java object alignment cannot improve that address.
  if (base_is_null_or_unknown(base)) {
    return MIN2(required, offset_alignment);
  }
  return MIN2(required,
              MIN2((uint64_t) MinObjAlignmentInBytes, offset_alignment));
}

static uint64_t unsafe_component_shift(unsigned int component_index,
                                       unsigned int component_count,
                                       unsigned int component_size) {
#ifdef VM_LITTLE_ENDIAN
  return (uint64_t) component_index * component_size * 8;
#else
  return (uint64_t) (component_count - 1 - component_index) *
         component_size * 8;
#endif
}

static llvm::Value* offset_is_aligned(llvm::IRBuilder<>& builder,
                                      llvm::Value* offset,
                                      uint64_t mask,
                                      const char* remainder_name,
                                      const char* predicate_name) {
  llvm::Value* remainder = builder.CreateAnd(
      offset, builder.getInt64(mask), remainder_name);
  return builder.CreateICmpEQ(
      remainder, builder.getInt64(0), predicate_name);
}

static llvm::Value* load_unaligned_components(
    llvm::IRBuilder<>& builder, llvm::Value* address,
    llvm::Type* component_type, unsigned int component_count,
    llvm::Type* combine_type, llvm::AtomicOrdering ordering,
    llvm::LLVMContext& context) {
  const unsigned int component_size =
      component_type->getIntegerBitWidth() / 8;

  if (component_count == 1 && component_type == combine_type) {
    llvm::LoadInst* load = builder.CreateLoad(
        component_type, address, "unsafe_unaligned_component_load");
    load->setAtomic(ordering);
    load->setAlignment(llvm::Align(component_size));
    return load;
  }

  llvm::Type* byte_type = llvm::Type::getInt8Ty(context);
  llvm::Value* result = llvm::ConstantInt::get(combine_type, 0);
  for (unsigned int i = 0; i < component_count; i++) {
    llvm::Value* component_address = builder.CreateGEP(
        byte_type, address, builder.getInt64(i * component_size),
        "unsafe_unaligned_component_addr");
    llvm::LoadInst* load = builder.CreateLoad(
        component_type, component_address, "unsafe_unaligned_component_load");
    load->setAtomic(ordering);
    load->setAlignment(llvm::Align(component_size));

    llvm::Value* component_value = load;
    if (component_type != combine_type) {
      component_value = builder.CreateZExt(
          load, combine_type, "unsafe_unaligned_component_value");
    }
    llvm::Value* shifted_value = builder.CreateShl(
        component_value,
        llvm::ConstantInt::get(
            combine_type,
            unsafe_component_shift(i, component_count, component_size)),
        "unsafe_unaligned_component_shift");
    result = builder.CreateOr(
        result, shifted_value, "unsafe_unaligned_component_result");
  }
  return result;
}

static void store_unaligned_components(
    llvm::IRBuilder<>& builder, llvm::Value* address, llvm::Value* value,
    llvm::Type* component_type, unsigned int component_count,
    llvm::AtomicOrdering ordering, llvm::LLVMContext& context) {
  const unsigned int component_size =
      component_type->getIntegerBitWidth() / 8;

  if (component_count == 1 && value->getType() == component_type) {
    llvm::StoreInst* store = builder.CreateStore(value, address);
    store->setAtomic(ordering);
    store->setAlignment(llvm::Align(component_size));
    return;
  }

  llvm::Type* byte_type = llvm::Type::getInt8Ty(context);
  for (unsigned int i = 0; i < component_count; i++) {
    llvm::Value* shifted_value = builder.CreateLShr(
        value,
        llvm::ConstantInt::get(
            value->getType(),
            unsafe_component_shift(i, component_count, component_size)),
        "unsafe_unaligned_component_shift");
    llvm::Value* component_value = builder.CreateTrunc(
        shifted_value, component_type, "unsafe_unaligned_component_value");
    llvm::Value* component_address = builder.CreateGEP(
        byte_type, address, builder.getInt64(i * component_size),
        "unsafe_unaligned_component_addr");
    llvm::StoreInst* store = builder.CreateStore(
        component_value, component_address);
    store->setAtomic(ordering);
    store->setAlignment(llvm::Align(component_size));
  }
}

static llvm::Value* load_unaligned_from_address(
    llvm::IRBuilder<>& builder, llvm::Value* address, llvm::Value* offset,
    BasicType type, llvm::AtomicOrdering ordering, bool is_unaligned,
    llvm::LLVMContext& context) {
  // On 64-bit targets that support unaligned accesses, one scalar load also
  // preserves the API's component atomicity. Hardware may split an unaligned
  // access only at a power-of-two cache-line or page boundary. If the offset
  // is aligned to the required component size, that boundary is aligned to the
  // same component size, so no component straddles the split.
#ifdef _LP64
  if (is_unaligned && UseUnalignedAccesses &&
      (type == T_SHORT || type == T_CHAR ||
       type == T_INT || type == T_LONG)) {
    llvm::Type* whole_type = unsafe_unaligned_combine_type(type, context);
    llvm::LoadInst* load = builder.CreateLoad(
        whole_type, address, "unsafe_unaligned_whole_load");
    // LLVM must keep this as one target memory operation; without volatile it
    // may narrow the load to the bits used by later instructions. This does
    // not add Java volatile ordering.
    load->setVolatile(true);
    load->setAlignment(llvm::Align(1));
    switch (type) {
      case T_SHORT:
        return builder.CreateSExt(
            load, JeandleType::java2llvm(type, context),
            "unsafe_unaligned_get");
      case T_CHAR:
        return builder.CreateZExt(
            load, JeandleType::java2llvm(type, context),
            "unsafe_unaligned_get");
      case T_INT:
      case T_LONG:
        return load;
      default:
        ShouldNotReachHere();
        return nullptr;
    }
  }
#endif

  llvm::Function* function = builder.GetInsertBlock()->getParent();
  llvm::BasicBlock* entry = builder.GetInsertBlock();
  llvm::Type* combine_type = unsafe_unaligned_combine_type(type, context);
  llvm::Type* i16 = llvm::Type::getInt16Ty(context);
  llvm::Type* i32 = llvm::Type::getInt32Ty(context);
  llvm::Type* i64 = llvm::Type::getInt64Ty(context);
  llvm::Type* i8 = llvm::Type::getInt8Ty(context);

  llvm::Value* result = nullptr;
  if (type == T_SHORT || type == T_CHAR) {
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_short_offset_even",
        "unsafe_unaligned_short_even");
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_merge", function);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(even_bb);
    llvm::Value* even_result = load_unaligned_components(
        builder, address, i16, 1, combine_type, ordering, context);
    llvm::BasicBlock* even_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    llvm::Value* odd_result = load_unaligned_components(
        builder, address, i8, 2, combine_type, ordering, context);
    llvm::BasicBlock* odd_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
    llvm::PHINode* phi = builder.CreatePHI(
        combine_type, 2, "unsafe_unaligned_short_value");
    phi->addIncoming(even_result, even_end);
    phi->addIncoming(odd_result, odd_end);
    result = phi;
  } else if (type == T_INT || type == T_FLOAT) {
    llvm::Value* aligned4 = offset_is_aligned(
        builder, offset, 3, "unsafe_unaligned_int_offset_aligned4",
        "unsafe_unaligned_int_aligned4");
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_int_offset_even",
        "unsafe_unaligned_int_even");
    llvm::BasicBlock* aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_aligned4", function);
    llvm::BasicBlock* check_even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_check_even", function);
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_merge", function);
    builder.CreateCondBr(aligned4, aligned4_bb, check_even_bb);
    builder.SetInsertPoint(check_even_bb);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(aligned4_bb);
    llvm::Value* aligned4_result = load_unaligned_components(
        builder, address, i32, 1, combine_type, ordering, context);
    llvm::BasicBlock* aligned4_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(even_bb);
    llvm::Value* even_result = load_unaligned_components(
        builder, address, i16, 2, combine_type, ordering, context);
    llvm::BasicBlock* even_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    llvm::Value* odd_result = load_unaligned_components(
        builder, address, i8, 4, combine_type, ordering, context);
    llvm::BasicBlock* odd_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
    llvm::PHINode* phi = builder.CreatePHI(
        combine_type, 3, "unsafe_unaligned_int_value");
    phi->addIncoming(aligned4_result, aligned4_end);
    phi->addIncoming(even_result, even_end);
    phi->addIncoming(odd_result, odd_end);
    result = phi;
  } else if (type == T_LONG || type == T_DOUBLE) {
    llvm::Value* aligned8 = offset_is_aligned(
        builder, offset, 7, "unsafe_unaligned_long_offset_aligned8",
        "unsafe_unaligned_long_aligned8");
    llvm::Value* aligned4 = offset_is_aligned(
        builder, offset, 3, "unsafe_unaligned_long_offset_aligned4",
        "unsafe_unaligned_long_aligned4");
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_long_offset_even",
        "unsafe_unaligned_long_even");
    llvm::BasicBlock* aligned8_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_aligned8", function);
    llvm::BasicBlock* check_aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_check_aligned4", function);
    llvm::BasicBlock* aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_aligned4", function);
    llvm::BasicBlock* check_even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_check_even", function);
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_merge", function);
    builder.CreateCondBr(aligned8, aligned8_bb, check_aligned4_bb);

    builder.SetInsertPoint(aligned8_bb);
    llvm::Value* aligned8_result = load_unaligned_components(
        builder, address, i64, 1, combine_type, ordering, context);
    llvm::BasicBlock* aligned8_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(check_aligned4_bb);
    builder.CreateCondBr(aligned4, aligned4_bb, check_even_bb);

    builder.SetInsertPoint(aligned4_bb);
    llvm::Value* aligned4_result = load_unaligned_components(
        builder, address, i32, 2, combine_type, ordering, context);
    llvm::BasicBlock* aligned4_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(check_even_bb);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(even_bb);
    llvm::Value* even_result = load_unaligned_components(
        builder, address, i16, 4, combine_type, ordering, context);
    llvm::BasicBlock* even_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    llvm::Value* odd_result = load_unaligned_components(
        builder, address, i8, 8, combine_type, ordering, context);
    llvm::BasicBlock* odd_end = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
    llvm::PHINode* phi = builder.CreatePHI(
        combine_type, 4, "unsafe_unaligned_long_value");
    phi->addIncoming(aligned8_result, aligned8_end);
    phi->addIncoming(aligned4_result, aligned4_end);
    phi->addIncoming(even_result, even_end);
    phi->addIncoming(odd_result, odd_end);
    result = phi;
  } else {
    ShouldNotReachHere();
    return nullptr;
  }

  switch (type) {
    case T_SHORT:
      return builder.CreateSExt(
          result, JeandleType::java2llvm(type, context),
          "unsafe_unaligned_get");
    case T_CHAR:
      return builder.CreateZExt(
          result, JeandleType::java2llvm(type, context),
          "unsafe_unaligned_get");
    case T_INT:
    case T_LONG:
      return result;
    case T_FLOAT:
      return builder.CreateBitCast(result,
                                   llvm::Type::getFloatTy(context),
                                   "unsafe_unaligned_get");
    case T_DOUBLE:
      return builder.CreateBitCast(result,
                                   llvm::Type::getDoubleTy(context),
                                   "unsafe_unaligned_get");
    default:
      ShouldNotReachHere();
      return nullptr;
  }
}

static void store_unaligned_to_address(
    llvm::IRBuilder<>& builder, llvm::Value* address, llvm::Value* offset,
    llvm::Value* value, BasicType type, llvm::AtomicOrdering ordering,
    bool is_unaligned, llvm::LLVMContext& context) {
  llvm::Function* function = builder.GetInsertBlock()->getParent();
  llvm::Type* combine_type = unsafe_unaligned_combine_type(type, context);
  llvm::Type* i16 = llvm::Type::getInt16Ty(context);
  llvm::Type* i32 = llvm::Type::getInt32Ty(context);
  llvm::Type* i64 = llvm::Type::getInt64Ty(context);
  llvm::Type* i8 = llvm::Type::getInt8Ty(context);

  if (type == T_SHORT || type == T_CHAR) {
    value = builder.CreateTrunc(value, combine_type, "unsafe_unaligned_value");
  } else if (type == T_FLOAT || type == T_DOUBLE) {
    value = builder.CreateBitCast(value, combine_type,
                                  "unsafe_unaligned_value");
  }

#ifdef _LP64
  if (is_unaligned && UseUnalignedAccesses &&
      (type == T_SHORT || type == T_CHAR ||
       type == T_INT || type == T_LONG)) {
    // The load boundary argument above also preserves component atomicity
    // here. Volatile keeps LLVM from narrowing or splitting this into
    // multiple target memory operations; it does not add Java volatile
    // ordering.
    llvm::StoreInst* store = builder.CreateStore(value, address);
    store->setVolatile(true);
    store->setAlignment(llvm::Align(1));
    return;
  }
#endif

  if (type == T_SHORT || type == T_CHAR) {
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_short_offset_even",
        "unsafe_unaligned_short_even");
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_short_merge", function);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(even_bb);
    store_unaligned_components(
        builder, address, value, i16, 1, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    store_unaligned_components(
        builder, address, value, i8, 2, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
  } else if (type == T_INT || type == T_FLOAT) {
    llvm::Value* aligned4 = offset_is_aligned(
        builder, offset, 3, "unsafe_unaligned_int_offset_aligned4",
        "unsafe_unaligned_int_aligned4");
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_int_offset_even",
        "unsafe_unaligned_int_even");
    llvm::BasicBlock* aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_aligned4", function);
    llvm::BasicBlock* check_even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_check_even", function);
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_int_merge", function);
    builder.CreateCondBr(aligned4, aligned4_bb, check_even_bb);
    builder.SetInsertPoint(check_even_bb);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(aligned4_bb);
    store_unaligned_components(
        builder, address, value, i32, 1, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(even_bb);
    store_unaligned_components(
        builder, address, value, i16, 2, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    store_unaligned_components(
        builder, address, value, i8, 4, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
  } else if (type == T_LONG || type == T_DOUBLE) {
    llvm::Value* aligned8 = offset_is_aligned(
        builder, offset, 7, "unsafe_unaligned_long_offset_aligned8",
        "unsafe_unaligned_long_aligned8");
    llvm::Value* aligned4 = offset_is_aligned(
        builder, offset, 3, "unsafe_unaligned_long_offset_aligned4",
        "unsafe_unaligned_long_aligned4");
    llvm::Value* even = offset_is_aligned(
        builder, offset, 1, "unsafe_unaligned_long_offset_even",
        "unsafe_unaligned_long_even");
    llvm::BasicBlock* aligned8_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_aligned8", function);
    llvm::BasicBlock* check_aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_check_aligned4", function);
    llvm::BasicBlock* aligned4_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_aligned4", function);
    llvm::BasicBlock* check_even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_check_even", function);
    llvm::BasicBlock* even_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_even", function);
    llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_odd", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_unaligned_long_merge", function);
    builder.CreateCondBr(aligned8, aligned8_bb, check_aligned4_bb);

    builder.SetInsertPoint(aligned8_bb);
    store_unaligned_components(
        builder, address, value, i64, 1, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(check_aligned4_bb);
    builder.CreateCondBr(aligned4, aligned4_bb, check_even_bb);

    builder.SetInsertPoint(aligned4_bb);
    store_unaligned_components(
        builder, address, value, i32, 2, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(check_even_bb);
    builder.CreateCondBr(even, even_bb, odd_bb);

    builder.SetInsertPoint(even_bb);
    store_unaligned_components(
        builder, address, value, i16, 4, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(odd_bb);
    store_unaligned_components(
        builder, address, value, i8, 8, ordering, context);
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
  } else {
    ShouldNotReachHere();
  }
}

static llvm::Value* load_unsafe_primitive_from_address(
    llvm::IRBuilder<>& builder, llvm::Value* address, llvm::Value* offset,
    BasicType type, llvm::AtomicOrdering ordering, uint64_t alignment,
    bool is_unaligned,
    llvm::LLVMContext& context) {
  if (alignment < unsafe_natural_alignment(type)) {
    assert(ordering == llvm::AtomicOrdering::Unordered,
           "unaligned Unsafe accesses stronger than plain use fallback");
    return load_unaligned_from_address(
        builder, address, offset, type, ordering, is_unaligned, context);
  }

  llvm::Type* raw_type;
  const char* name;
  switch (type) {
    case T_BOOLEAN:
    case T_BYTE:
      raw_type = llvm::Type::getInt8Ty(context);
      name = type == T_BOOLEAN ? "unsafe_get_boolean_raw" : "unsafe_get";
      break;
    case T_SHORT:
    case T_CHAR:
      raw_type = llvm::Type::getInt16Ty(context);
      name = "unsafe_get";
      break;
    default:
      raw_type = JeandleType::java2llvm(type, context);
      name = "unsafe_get";
      break;
  }

  llvm::LoadInst* load = builder.CreateLoad(raw_type, address, name);
  load->setAtomic(ordering);
  load->setAlignment(llvm::Align(alignment));

  switch (type) {
    case T_BOOLEAN:
      return builder.CreateZExt(
          builder.CreateICmpNE(load, builder.getInt8(0),
                               "unsafe_get_boolean_nonzero"),
          JeandleType::java2llvm(type, context), "unsafe_get_boolean");
    case T_BYTE:
      return builder.CreateSExt(
          load, JeandleType::java2llvm(type, context), "unsafe_get");
    case T_CHAR:
      return builder.CreateZExt(
          load, JeandleType::java2llvm(type, context), "unsafe_get");
    case T_SHORT:
      return builder.CreateSExt(
          load, JeandleType::java2llvm(type, context), "unsafe_get");
    default:
      return load;
  }
}

static void store_unsafe_primitive_to_address(
    llvm::IRBuilder<>& builder, llvm::Value* address, llvm::Value* offset,
    llvm::Value* value, BasicType type, llvm::AtomicOrdering ordering,
    uint64_t alignment, bool is_unaligned, llvm::LLVMContext& context) {
  if (alignment < unsafe_natural_alignment(type)) {
    assert(ordering == llvm::AtomicOrdering::Unordered,
           "unaligned Unsafe accesses stronger than plain use fallback");
    store_unaligned_to_address(
        builder, address, offset, value, type, ordering, is_unaligned,
        context);
    return;
  }

  switch (type) {
    case T_BOOLEAN: {
      value = builder.CreateTrunc(
          value, llvm::Type::getInt8Ty(context), "unsafe_put_boolean");
      value = builder.CreateAnd(value, builder.getInt8(1),
                                "unsafe_put_boolean_normalized");
      break;
    }
    case T_BYTE: {
      value = builder.CreateTrunc(
          value, llvm::Type::getInt8Ty(context), "unsafe_put");
      break;
    }
    case T_SHORT:
    case T_CHAR: {
      value = builder.CreateTrunc(
          value, llvm::Type::getInt16Ty(context), "unsafe_put");
      break;
    }
    default:
      break;
  }

  llvm::StoreInst* store = builder.CreateStore(value, address);
  // LLVM lowers a seq_cst store to xchg on x86, which is a read-modify-write
  // on the destination. C2 uses a release store plus a shared StoreLoad
  // barrier. Use the equivalent release-store + seq_cst-fence form so the
  // backend can use the cheaper barrier shape.
  store->setAtomic(ordering == llvm::AtomicOrdering::SequentiallyConsistent
                       ? llvm::AtomicOrdering::Release
                       : ordering);
  store->setAlignment(llvm::Align(alignment));
  if (ordering == llvm::AtomicOrdering::SequentiallyConsistent) {
    builder.CreateFence(llvm::AtomicOrdering::SequentiallyConsistent);
  }
}

llvm::Value* JeandleIntrinsicLowering::compute_unsafe_address(
    llvm::Value* base, llvm::Value* offset) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Type* byte_type = llvm::Type::getInt8Ty(context);
  llvm::Value* long_offset = builder.CreateIntCast(
      offset, llvm::Type::getInt64Ty(context), /*isSigned=*/true);

  if (base_is_null_or_unknown(base)) {
    return builder.CreateIntToPtr(
        long_offset, llvm::PointerType::get(context, 0), "unsafe_raw_addr");
  }

  // A non-inbounds GEP keeps an invalid Unsafe offset recoverable as an
  // implicit-exception/deoptimization site instead of introducing poison.
  return builder.CreateGEP(byte_type, base, long_offset, "unsafe_addr");
}

bool JeandleIntrinsicLowering::guard_unsafe_condition(
    llvm::Value* condition, const char* name) {
  if (llvm::ConstantInt* constant = llvm::dyn_cast<llvm::ConstantInt>(condition)) {
    if (constant->isZero()) {
      return true;
    }
    return false;
  }

  if (_interp->too_many_traps(_interp->_method,
                              _interp->_bytecodes.cur_bci(),
                              Deoptimization::Reason_intrinsic)) {
    return false;
  }

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Function* function = builder.GetInsertBlock()->getParent();
  llvm::BasicBlock* fail_block = llvm::BasicBlock::Create(
      context, llvm::Twine(name) + "_fail", function);

  _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                         Deoptimization::Action_maybe_recompile,
                         fail_block);
  generate_slow_guard(condition, fail_block);
  _interp->_block->set_tail_llvm_block(
      _interp->_ir_builder.GetInsertBlock());
  return true;
}

void JeandleIntrinsicLowering::lower_unsafe_mixed_primitive_access(
    llvm::Value* base, llvm::Value* offset, llvm::Value* value,
    const UnsafeAccessDesc& desc, uint64_t alignment) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Function* function = builder.GetInsertBlock()->getParent();
  llvm::Type* byte_type = llvm::Type::getInt8Ty(context);
  llvm::Value* long_offset = builder.CreateIntCast(
      offset, llvm::Type::getInt64Ty(context), /*isSigned=*/true);

  llvm::PointerType* base_type =
      llvm::cast<llvm::PointerType>(base->getType());
  llvm::Value* null_base = llvm::ConstantPointerNull::get(base_type);
  llvm::Value* is_null = builder.CreateICmpEQ(
      base, null_base, "unsafe_base_null");

  llvm::BasicBlock* native_bb = llvm::BasicBlock::Create(
      context, "unsafe_native_base", function);
  llvm::BasicBlock* heap_bb = llvm::BasicBlock::Create(
      context, "unsafe_java_heap_base", function);
  llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
      context, "unsafe_base_merge", function);
  builder.CreateCondBr(is_null, native_bb, heap_bb);

  const llvm::AtomicOrdering ordering = llvm_ordering_for(desc.kind);
  llvm::Value* native_result = nullptr;
  llvm::Value* heap_result = nullptr;

  builder.SetInsertPoint(native_bb);
  llvm::Value* native_address = builder.CreateIntToPtr(
      long_offset, llvm::PointerType::get(context, 0), "unsafe_raw_addr");
  if (desc.is_store) {
    store_unsafe_primitive_to_address(
        builder, native_address, offset, value, desc.type, ordering,
        alignment, desc.unaligned, context);
  } else {
    native_result = load_unsafe_primitive_from_address(
        builder, native_address, offset, desc.type, ordering, alignment,
        desc.unaligned, context);
  }
  llvm::BasicBlock* native_end = builder.GetInsertBlock();
  builder.CreateBr(merge_bb);

  builder.SetInsertPoint(heap_bb);
  llvm::Value* heap_address = builder.CreateGEP(
      byte_type, base, long_offset, "unsafe_addr");
  if (desc.is_store) {
    store_unsafe_primitive_to_address(
        builder, heap_address, offset, value, desc.type, ordering,
        alignment, desc.unaligned, context);
  } else {
    heap_result = load_unsafe_primitive_from_address(
        builder, heap_address, offset, desc.type, ordering, alignment,
        desc.unaligned, context);
  }
  llvm::BasicBlock* heap_end = builder.GetInsertBlock();
  builder.CreateBr(merge_bb);

  builder.SetInsertPoint(merge_bb);
  if (!desc.is_store) {
    llvm::PHINode* result = builder.CreatePHI(
        JeandleType::java2llvm(desc.type, context), 2, "unsafe_mixed_value");
    result->addIncoming(native_result, native_end);
    result->addIncoming(heap_result, heap_end);
    _interp->_jvm->push(desc.type, result);
  }

  _interp->_block->set_tail_llvm_block(merge_bb);
}

bool JeandleIntrinsicLowering::lower_unsafe_memory_access(
    vmIntrinsics::ID id) {
  UnsafeAccessDesc desc;
  if (!classify_unsafe_memory_access(id, desc)) {
    return false;
  }

  // Peek before popping so a reference access with a null base can return to
  // the ordinary Java call without reconstructing the operand stack.
  const size_t base_depth = desc.is_store ? 2 : 1;
  llvm::Value* base = _interp->_jvm->peek_value(base_depth).value();
  llvm::Value* offset = _interp->_jvm->peek_value(desc.is_store ? 1 : 0).value();

  // Mark the compilation before deciding whether this call must fall back.
  // Even the fallback invoke is an Unsafe access and must preserve the
  // compilation's unsafe-memory semantics.
  JeandleCompilation::current()->set_has_unsafe_access(true);

  const bool is_primitive = desc.type != T_OBJECT;
  const llvm::AtomicOrdering ordering = llvm_ordering_for(desc.kind);
  uint64_t alignment = is_primitive
      ? unsafe_proven_alignment(base, offset, desc.type,
                                _interp->_module.getDataLayout())
      : 0;

  if (desc.type == T_OBJECT &&
      base_is_statically_nullable(base, _interp->_module.getDataLayout())) {
    llvm::IRBuilder<>& builder = _interp->_ir_builder;
    llvm::PointerType* base_type =
        llvm::cast<llvm::PointerType>(base->getType());
    llvm::Value* null_base = llvm::ConstantPointerNull::get(base_type);
    llvm::Value* is_null = builder.CreateICmpEQ(
        base, null_base, "unsafe_reference_base_null");
    if (!guard_unsafe_condition(is_null, "unsafe_reference_null_guard")) {
      return false;
    }
  }

  if (desc.type == T_OBJECT && !desc.is_store) {
    // Reading java.lang.ref.Reference.referent through Unsafe requires the
    // G1 loaded-value SATB barrier and a CPUOrder fence. The generic load
    // below does not provide those semantics, so guard the rare referent case
    // and deoptimize to the Java implementation.
    ciKlass* reference_klass = ciEnv::current()->Reference_klass();
    if (reference_klass == nullptr) {
      return false;
    }

    llvm::IRBuilder<>& builder = _interp->_ir_builder;
    llvm::Value* is_reference = _interp->call_java_op(
        "jeandle.check_instanceof",
        {klass_constant_pointer(reference_klass), base});
    llvm::Value* is_referent_offset = builder.CreateICmpEQ(
        offset,
        builder.getInt64(java_lang_ref_Reference::referent_offset()),
        "unsafe_reference_referent_offset");
    llvm::Value* is_referent_access = builder.CreateAnd(
        is_reference, is_referent_offset,
        "unsafe_reference_referent_access");
    if (!guard_unsafe_condition(is_referent_access,
                                "unsafe_reference_referent_guard")) {
      return false;
    }
  }

  // Offset decomposition is safe for plain accesses, but it does not preserve
  // acquire/release/volatile/coherence semantics as one memory operation.
  // Use a runtime alignment guard when the offset is not statically known to
  // be aligned: the fast path emits the direct atomic access, while the cold
  // path deoptimizes and re-executes the Java Unsafe implementation.
  if (is_primitive && !desc.unaligned &&
      ordering != llvm::AtomicOrdering::Unordered &&
      alignment < unsafe_natural_alignment(desc.type)) {
    const uint64_t mask = unsafe_natural_alignment(desc.type) - 1;
    llvm::Value* aligned = offset_is_aligned(
        _interp->_ir_builder, offset, mask,
        "unsafe_alignment_remainder", "unsafe_alignment_guard");
    llvm::Value* unaligned = _interp->_ir_builder.CreateNot(
        aligned, "unsafe_alignment_unaligned");
    if (!guard_unsafe_condition(unaligned, "unsafe_alignment_guard")) {
      return false;
    }
    alignment = unsafe_natural_alignment(desc.type);
  }

  llvm::Value* value = desc.is_store ? _interp->_jvm->pop(desc.type) : nullptr;
  offset = _interp->_jvm->lpop();
  base = _interp->_jvm->apop();
  _interp->_jvm->apop(); // Unsafe receiver

  if (is_primitive && !base_is_null_or_unknown(base) &&
      base_is_statically_nullable(base, _interp->_module.getDataLayout())) {
    lower_unsafe_mixed_primitive_access(
        base, offset, value, desc, alignment);
    return true;
  }

  llvm::Value* address = compute_unsafe_address(base, offset);
  assert(address != nullptr, "reference null base was rejected before popping");

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Type* result_type = JeandleType::java2llvm(desc.type, context);

  if (is_primitive) {
    if (desc.is_store) {
      store_unsafe_primitive_to_address(
          builder, address, offset, value, desc.type, ordering, alignment,
          desc.unaligned, context);
    } else {
      _interp->_jvm->push(desc.type, load_unsafe_primitive_from_address(
          builder, address, offset, desc.type, ordering, alignment,
          desc.unaligned, context));
    }
    _interp->_block->set_tail_llvm_block(builder.GetInsertBlock());
    return true;
  }

  if (desc.is_store) {
    BasicType memory_type = desc.type;
    if (UseCompressedOops) {
      memory_type = T_NARROWOOP;
      value = builder.CreateAddrSpaceCast(
          value, JeandleType::java2llvm(memory_type, context));
    }
    _interp->store_to_address(address, value, memory_type, ordering);
  } else {
    BasicType memory_type = desc.type;
    if (UseCompressedOops) {
      memory_type = T_NARROWOOP;
    }
    llvm::Value* result = _interp->load_from_address(
        address, memory_type, ordering);
    if (llvm::Instruction* load = llvm::dyn_cast<llvm::Instruction>(result)) {
      load->setName("unsafe_get_ref_raw");
    }
    if (memory_type == T_NARROWOOP) {
      result = builder.CreateAddrSpaceCast(
          result, result_type, "unsafe_get_ref");
    }
    _interp->_jvm->push(desc.type, result);
  }

  return true;
}

bool JeandleIntrinsicLowering::lower_unsafe_copy_memory() {
  if (_target->is_static() || StubRoutines::unsafe_arraycopy() == nullptr) {
    return false;
  }

  JeandleCompilation::current()->set_has_unsafe_access(true);
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Value* size = builder.CreateIntCast(
      _interp->_jvm->lpop(), native_word_type(context), false);
  llvm::Value* dst_offset = _interp->_jvm->lpop();
  llvm::Value* dst = _interp->_jvm->apop();
  llvm::Value* src_offset = _interp->_jvm->lpop();
  llvm::Value* src = _interp->_jvm->apop();
  _interp->_jvm->apop(); // Unsafe receiver, checked by invoke().

  // Keep object identities visible to PEA until both bases are materialized.
  // The phase-1 body brackets only the protected leaf copy with the unsafe flag.
  // Expose null tests while high-level allocation non-null facts are available.
  llvm::Value* src_is_null = builder.CreateIsNull(src, "unsafe_copy_src_native");
  llvm::Value* dst_is_null = builder.CreateIsNull(dst, "unsafe_copy_dst_native");
  _interp->call_java_op("jeandle.unsafe_copy_memory",
                        {src, src_offset, dst, dst_offset, size, src_is_null, dst_is_null});
  return true;
}

// =============================================================================
// Unsafe atomic read-modify-write operations
// =============================================================================

llvm::Value* JeandleIntrinsicLowering::emit_unsafe_direct_atomic(
    llvm::Value* address, llvm::Value* expected, llvm::Value* value,
    const UnsafeAtomicDesc& desc, uint64_t alignment) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Type* storage_type = JeandleType::java2llvm(desc.type, context);
  if (desc.type == T_OBJECT) {
    if (UseCompressedOops) {
      storage_type = JeandleType::java2llvm(T_NARROWOOP, context);
    }
  } else {
    if (desc.type == T_BYTE) {
      storage_type = builder.getInt8Ty();
    } else if (desc.type == T_SHORT) {
      storage_type = builder.getInt16Ty();
    }
  }

  auto to_storage = [&](llvm::Value* operand) -> llvm::Value* {
    if (desc.type == T_OBJECT) {
      return builder.CreateAddrSpaceCast(operand, storage_type);
    }
    return builder.CreateIntCast(operand, storage_type, true);
  };
  value = to_storage(value);
  llvm::AtomicOrdering ordering = desc.ordering == UnsafeAccessKind::Relaxed
      ? llvm::AtomicOrdering::Monotonic : llvm_ordering_for(desc.ordering);
  llvm::Value* result;
  if (desc.operation == UnsafeAtomicKind::GetAndAdd ||
      desc.operation == UnsafeAtomicKind::GetAndSet) {
    llvm::AtomicRMWInst::BinOp op = desc.operation == UnsafeAtomicKind::GetAndAdd
        ? llvm::AtomicRMWInst::Add : llvm::AtomicRMWInst::Xchg;
    result = builder.CreateAtomicRMW(op, address, value,
                                     llvm::Align(alignment), ordering);
  } else {
    llvm::AtomicOrdering failure = ordering == llvm::AtomicOrdering::Release
        ? llvm::AtomicOrdering::Monotonic : ordering;
    llvm::AtomicCmpXchgInst* compare = builder.CreateAtomicCmpXchg(
        address, to_storage(expected), value, llvm::Align(alignment),
        ordering, failure);
    compare->setWeak(desc.weak);
    if (desc.operation == UnsafeAtomicKind::CompareAndSet) {
      return builder.CreateZExt(builder.CreateExtractValue(compare, 1),
                                 builder.getInt32Ty(), "unsafe_atomic_success");
    }
    result = builder.CreateExtractValue(compare, 0);
  }

  llvm::Type* result_type = JeandleType::java2llvm(desc.type, context);
  if (desc.type == T_OBJECT) {
    return builder.CreateAddrSpaceCast(result, result_type);
  }
  return builder.CreateIntCast(result, result_type, true, "unsafe_atomic_old");
}

// The only supported odd short position is byte 1 of a four-byte word.
// Its bit shift is 8 on both little- and big-endian targets.
llvm::Value* JeandleIntrinsicLowering::emit_unsafe_odd_short_atomic(
    llvm::Value* address, llvm::Value* expected, llvm::Value* value,
    const UnsafeAtomicDesc& desc) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Function* function = builder.GetInsertBlock()->getParent();
  const bool compare = desc.operation == UnsafeAtomicKind::CompareAndSet ||
                       desc.operation == UnsafeAtomicKind::CompareAndExchange;
  const bool boolean_result = desc.operation == UnsafeAtomicKind::CompareAndSet;
  llvm::AtomicOrdering ordering = desc.ordering == UnsafeAccessKind::Relaxed
      ? llvm::AtomicOrdering::Monotonic : llvm_ordering_for(desc.ordering);
  llvm::AtomicOrdering failure = ordering == llvm::AtomicOrdering::Release
      ? llvm::AtomicOrdering::Monotonic : ordering;

  // Preserve heap pointer provenance: the guarded odd address is one byte
  // after a naturally aligned word, without converting it to an integer.
  llvm::Value* word_address = builder.CreateGEP(
      builder.getInt8Ty(), address, builder.getInt64(-1), "unsafe_short_word_address");
  llvm::LoadInst* initial = builder.CreateAlignedLoad(
      builder.getInt32Ty(), word_address, llvm::Align(4), "unsafe_short_initial_word");
  // A mismatch can return directly from this load, so it needs failure ordering.
  initial->setAtomic(failure);
  llvm::Value* replacement = builder.CreateTrunc(value, builder.getInt16Ty());
  if (compare) {
    expected = builder.CreateTrunc(expected, builder.getInt16Ty());
  }
  llvm::BasicBlock* entry_bb = builder.GetInsertBlock();
  llvm::BasicBlock* loop_bb = llvm::BasicBlock::Create(context, "unsafe_short_loop", function);
  llvm::BasicBlock* update_bb = llvm::BasicBlock::Create(context, "unsafe_short_update", function);
  llvm::BasicBlock* done_bb = llvm::BasicBlock::Create(context, "unsafe_short_done", function);
  builder.CreateBr(loop_bb);

  builder.SetInsertPoint(loop_bb);
  llvm::PHINode* word = builder.CreatePHI(builder.getInt32Ty(), 2, "unsafe_short_word");
  word->addIncoming(initial, entry_bb);
  llvm::Value* old = builder.CreateTrunc(
      builder.CreateLShr(word, 8), builder.getInt16Ty(), "unsafe_short_old");
  if (compare) {
    builder.CreateCondBr(builder.CreateICmpEQ(old, expected), update_bb, done_bb);
  } else {
    builder.CreateBr(update_bb);
  }

  builder.SetInsertPoint(update_bb);
  llvm::Value* next = desc.operation == UnsafeAtomicKind::GetAndAdd
      ? builder.CreateAdd(old, replacement) : replacement;
  llvm::Value* masked = builder.CreateShl(builder.CreateZExt(next, builder.getInt32Ty()), 8);
  llvm::Value* new_word = builder.CreateOr(
      builder.CreateAnd(word, builder.getInt32(0xff0000ff)), masked);
  llvm::AtomicCmpXchgInst* cas = builder.CreateAtomicCmpXchg(
      word_address, word, new_word, llvm::Align(4), ordering, failure);
  cas->setWeak(desc.weak);
  llvm::Value* success = builder.CreateExtractValue(cas, 1);
  if (desc.weak) {
    builder.CreateBr(done_bb);
  } else {
    // A failed update can retry after a safepoint, with all original invocation
    // operands available for reexecution. No successful write crosses this poll.
    llvm::Value* witness = builder.CreateExtractValue(cas, 0, "unsafe_short_witness");
    llvm::BasicBlock* retry_bb = llvm::BasicBlock::Create(context, "unsafe_short_retry", function);
    builder.CreateCondBr(success, done_bb, retry_bb);
    builder.SetInsertPoint(retry_bb);
    {
      JeandlePreserveReexecuteState reexecute_scope(_interp);
      _interp->_should_reexecute = true;
      _interp->add_safepoint_poll();
    }
    word->addIncoming(witness, retry_bb);
    builder.CreateBr(loop_bb);
  }

  builder.SetInsertPoint(done_bb);
  if (boolean_result) {
    llvm::PHINode* result = builder.CreatePHI(builder.getInt1Ty(), 2);
    result->addIncoming(builder.getFalse(), loop_bb);
    result->addIncoming(success, update_bb);
    return builder.CreateZExt(result, builder.getInt32Ty(), "unsafe_atomic_success");
  }
  return builder.CreateSExt(old, builder.getInt32Ty(), "unsafe_atomic_old");
}

llvm::Value* JeandleIntrinsicLowering::emit_unsafe_atomic(
    llvm::Value* address, llvm::Value* offset, llvm::Value* expected,
    llvm::Value* value, const UnsafeAtomicDesc& desc) {
  uint64_t alignment = desc.type == T_OBJECT
      ? (UseCompressedOops ? 4 : 8) : unsafe_natural_alignment(desc.type);
  if (desc.type != T_SHORT ||
      unsafe_known_trailing_zero_bits(offset, _interp->_module.getDataLayout()) != 0) {
    return emit_unsafe_direct_atomic(address, expected, value, desc, alignment);
  }

  const llvm::KnownBits known = llvm::computeKnownBits(
      offset, _interp->_module.getDataLayout());
  if (known.One[0]) {
    return emit_unsafe_odd_short_atomic(address, expected, value, desc);
  }

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  llvm::Function* function = builder.GetInsertBlock()->getParent();
  llvm::Value* aligned = offset_is_aligned(
      builder, offset, 1, "unsafe_short_alignment", "unsafe_short_is_aligned");
  llvm::BasicBlock* aligned_bb = llvm::BasicBlock::Create(context, "unsafe_short_aligned", function);
  llvm::BasicBlock* odd_bb = llvm::BasicBlock::Create(context, "unsafe_short_odd", function);
  llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(context, "unsafe_short_merge", function);
  builder.CreateCondBr(aligned, aligned_bb, odd_bb);

  builder.SetInsertPoint(aligned_bb);
  llvm::Value* aligned_result = emit_unsafe_direct_atomic(address, expected, value, desc, alignment);
  builder.CreateBr(merge_bb);
  builder.SetInsertPoint(odd_bb);
  llvm::Value* odd_result = emit_unsafe_odd_short_atomic(address, expected, value, desc);
  llvm::BasicBlock* odd_tail = builder.GetInsertBlock();
  builder.CreateBr(merge_bb);
  builder.SetInsertPoint(merge_bb);
  llvm::PHINode* result = builder.CreatePHI(aligned_result->getType(), 2);
  result->addIncoming(aligned_result, aligned_bb);
  result->addIncoming(odd_result, odd_tail);
  return result;
}

bool JeandleIntrinsicLowering::lower_unsafe_atomic(vmIntrinsics::ID id) {
  UnsafeAtomicDesc desc;
  if (!classify_unsafe_atomic(id, desc)) {
    return false;
  }

  const bool compare = desc.operation == UnsafeAtomicKind::CompareAndSet ||
                       desc.operation == UnsafeAtomicKind::CompareAndExchange;
  llvm::Value* base = _interp->_jvm->peek_value(compare ? 3 : 2).value();
  llvm::Value* offset = _interp->_jvm->peek_value(compare ? 2 : 1).value();
  JeandleCompilation::current()->set_has_unsafe_access(true);

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& context = *_interp->_context;
  const bool reference = desc.type == T_OBJECT;
  if (reference &&
      base_is_statically_nullable(base, _interp->_module.getDataLayout())) {
    llvm::Value* is_null = builder.CreateIsNull(base, "unsafe_atomic_null_base");
    if (!guard_unsafe_condition(is_null, "unsafe_atomic_reference_guard")) {
      return false;
    }
  }

  BasicType alignment_type = reference
      ? (UseCompressedOops ? T_INT : T_LONG) : desc.type;
  uint64_t alignment = unsafe_natural_alignment(alignment_type);
  if (unsafe_proven_alignment(base, offset, alignment_type,
                              _interp->_module.getDataLayout()) < alignment) {
    llvm::Value* unsupported;
    if (desc.type == T_SHORT) {
      // Unsafe's short fallback rejects only updates spanning two words.
      unsupported = builder.CreateICmpEQ(
          builder.CreateAnd(offset, builder.getInt64(3)), builder.getInt64(3),
          "unsafe_atomic_crosses_word");
    } else {
      llvm::Value* aligned = offset_is_aligned(
          builder, offset, alignment - 1, "unsafe_atomic_alignment",
          "unsafe_atomic_is_aligned");
      unsupported = builder.CreateNot(aligned);
    }
    if (!guard_unsafe_condition(unsupported, "unsafe_atomic_alignment_guard")) {
      return false;
    }
  }

  // A short CAS retry may safepoint before any update succeeds. Keep the
  // complete invocation state, including both slots of the long offset.
  llvm::Value* value = _interp->_jvm->peek_value(0).value();
  llvm::Value* expected = compare ? _interp->_jvm->peek_value(1).value() : nullptr;

  llvm::Value* result;
  if (!reference && !base_is_null_or_unknown(base) &&
      base_is_statically_nullable(base, _interp->_module.getDataLayout())) {
    llvm::Function* function = builder.GetInsertBlock()->getParent();
    llvm::BasicBlock* native_bb = llvm::BasicBlock::Create(
        context, "unsafe_atomic_native", function);
    llvm::BasicBlock* heap_bb = llvm::BasicBlock::Create(
        context, "unsafe_atomic_heap", function);
    llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
        context, "unsafe_atomic_merge", function);
    builder.CreateCondBr(builder.CreateIsNull(base), native_bb, heap_bb);

    builder.SetInsertPoint(native_bb);
    llvm::Value* raw_address = builder.CreateIntToPtr(
        offset, llvm::PointerType::get(context, 0));
    llvm::Value* native_result = emit_unsafe_atomic(
        raw_address, offset, expected, value, desc);
    llvm::BasicBlock* native_tail = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(heap_bb);
    llvm::Value* heap_address = builder.CreateGEP(builder.getInt8Ty(), base, offset);
    llvm::Value* heap_result = emit_unsafe_atomic(
        heap_address, offset, expected, value, desc);
    llvm::BasicBlock* heap_tail = builder.GetInsertBlock();
    builder.CreateBr(merge_bb);

    builder.SetInsertPoint(merge_bb);
    llvm::PHINode* phi = builder.CreatePHI(native_result->getType(), 2);
    phi->addIncoming(native_result, native_tail);
    phi->addIncoming(heap_result, heap_tail);
    result = phi;
  } else {
    result = emit_unsafe_atomic(compute_unsafe_address(base, offset), offset,
                                expected, value, desc);
  }

  if (desc.operation == UnsafeAtomicKind::CompareAndSet &&
      (desc.type == T_BYTE || desc.type == T_SHORT)) {
    // The memory comparison uses low bits, but the boolean result also
    // compares the sign-extended witness with the original JVM int expected.
    llvm::Type* narrow_type = desc.type == T_BYTE
        ? builder.getInt8Ty() : builder.getInt16Ty();
    llvm::Value* canonical_expected = builder.CreateSExt(
        builder.CreateTrunc(expected, narrow_type), expected->getType());
    llvm::Value* is_canonical_expected = builder.CreateICmpEQ(
        expected, canonical_expected, "unsafe_atomic_is_canonical_expected");
    result = builder.CreateAnd(result, builder.CreateZExt(
        is_canonical_expected, result->getType()), "unsafe_atomic_canonical_success");
  }

  _interp->_jvm->pop(desc.type);
  if (compare) {
    _interp->_jvm->pop(desc.type);
  }
  _interp->_jvm->lpop();
  _interp->_jvm->apop();
  _interp->_jvm->apop(); // Unsafe receiver
  _interp->_jvm->push(desc.operation == UnsafeAtomicKind::CompareAndSet
                         ? T_BOOLEAN : desc.type, result);
  _interp->_block->set_tail_llvm_block(builder.GetInsertBlock());
  return true;
}

// =============================================================================
// Shared emit helpers
// =============================================================================

bool JeandleIntrinsicLowering::lower_native_time_func(llvm::FunctionCallee callee) {
  static constexpr CallSiteAttributeMetadata attrs = {
      CTRL_NONE, MEM_OBSERVES_EXTERNAL_STATE};
  llvm::CallBase* result = emit_callsite(
      callee, llvm::CallingConv::C, {}, attrs, /*is_gc_leaf_entry=*/true);
  _interp->_jvm->lpush(result);
  return true;
}

llvm::CallBase* JeandleIntrinsicLowering::emit_callsite(llvm::FunctionCallee callee,
                                                        llvm::CallingConv::ID cc,
                                                        llvm::ArrayRef<llvm::Value*> args,
                                                        const CallSiteAttributeMetadata& attrs,
                                                        bool is_gc_leaf_entry) {
  llvm::SmallVector<llvm::OperandBundleDef, 1> bundles;
  if (attrs.attach_deopt_bundle()) {
    bundles.push_back(_interp->create_current_deopt_bundle());
  }
  llvm::CallBase* site;
  if (attrs.needs_exception_edge()) {
    site = _interp->create_call_ex(callee, args, cc, bundles,
                                   attrs.deoptimize_on_exception());
  } else {
    site = _interp->create_call(callee, args, cc, bundles);
    site->setDoesNotThrow();
    apply_memory_attr(site, attrs);
  }
  annotate_call(site, attrs, is_gc_leaf_entry);
  if (_target != nullptr && site->getType()->isPointerTy()) {
    attach_java_klass_ret_attr(site,
                               _target->signature()->return_type(),
                               *_interp->_context);
  }
  return site;
}

// =============================================================================
// emit_llvm_builtin — emit a llvm.* intrinsic call
// =============================================================================

bool JeandleIntrinsicLowering::emit_llvm_builtin(llvm::Intrinsic::ID llvm_id,
                                                   llvm::ArrayRef<llvm::Value*> extra_args) {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  ciSignature* sig = _target->signature();
  const int java_arg_count = sig->count();
  assert(_target->is_static(), "emit_llvm_builtin only supports static methods");

  BasicType return_type = sig->return_type()->basic_type();

  // Compute computational types for JVM stack pops.
  llvm::SmallVector<BasicType, 4> pop_types(java_arg_count);
  for (int i = 0; i < java_arg_count; ++i) {
    pop_types[i] = JeandleType::actual2computational(sig->type_at(i)->basic_type());
  }

  // Pop Java args from the JVM stack in reverse order (LIFO).
  llvm::SmallVector<llvm::Value*, 4> args;
  args.reserve(java_arg_count + extra_args.size());
  args.resize(java_arg_count);
  for (int i = java_arg_count - 1; i >= 0; --i) {
    args[i] = _interp->_jvm->pop(pop_types[i]);
  }

  // Append any extra LLVM-level arguments (e.g., i1 false for llvm.abs/ctlz/cttz).
  args.append(extra_args.begin(), extra_args.end());

  llvm::CallInst* call = builder.CreateIntrinsic(
      JeandleType::java2llvm(return_type, ctx), llvm_id, args);

  _interp->_jvm->push(return_type, call);
  return true;
}

// =============================================================================
// lower_dual_path_libm — JeandleUseHotspotIntrinsics selection
// =============================================================================

// Resolve the runtime callee a dual-path libm lowering should call: the
// StubRoutines entry when its platform stub was generated, else the
// always-linked SharedRuntime port. Returns nullptr when
// JeandleUseHotspotIntrinsics is off or neither entry is registered, in
// which case the llvm builtin is used instead.
static JeandleRuntimeCalleeFn select_dual_path_libm_callee(
    const char* stub_name, JeandleRuntimeCalleeFn stub_fn,
    const char* shared_name, JeandleRuntimeCalleeFn shared_fn) {
  if (!JeandleUseHotspotIntrinsics) {
    return nullptr;
  }
  // Prefer the stub: it is the very entry the interpreter's Math.* entries
  // call (the fdlibm-derived ports on some platforms, the Intel LIBM
  // assembly stubs on x86), so compiled and interpreted results stay
  // bit-identical on platforms that generate it; SharedRuntime::d* is the
  // fdlibm port in C and matches the interpreter's fallback configuration.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) != nullptr) {
    return stub_fn;
  }
  if (JeandleRuntimeRoutine::find_routine_entry(shared_name) != nullptr) {
    return shared_fn;
  }
  return nullptr;
}

llvm::CallBase* JeandleIntrinsicLowering::emit_libm_call(
    JeandleRuntimeCalleeFn fn, llvm::ArrayRef<llvm::Value*> args) {
  static constexpr CallSiteAttributeMetadata libm_attrs = {CTRL_NONE, MEM_NONE};
  llvm::CallBase* call = emit_callsite(fn(_interp->_module), llvm::CallingConv::C, args,
                                       libm_attrs, /*is_gc_leaf_entry=*/true);
  // Selected libm entries terminate for every Java floating-point input.
  call->addFnAttr(llvm::Attribute::WillReturn);
  return call;
}

bool JeandleIntrinsicLowering::lower_dual_path_libm(
    llvm::Intrinsic::ID llvm_id,
    const char* stub_name, JeandleRuntimeCalleeFn stub_fn,
    const char* shared_name, JeandleRuntimeCalleeFn shared_fn) {
  JeandleRuntimeCalleeFn fn =
      select_dual_path_libm_callee(stub_name, stub_fn, shared_name, shared_fn);
  if (fn != nullptr) {
    _interp->_jvm->dpush(emit_libm_call(fn, {_interp->_jvm->dpop()}));
    return true;
  }
  // No runtime available, fall through to the LLVM builtin, which pops the
  // Java arguments from the target signature itself.
  return emit_llvm_builtin(llvm_id);
}

// ---- lower_pow ----
//
// Keep the selected runtime call visible to LLVM. LibmIdentityFolding
// specializes exact constant exponents and guarded fast paths after inlining,
// including exponents that are not yet constant in the frontend.
bool JeandleIntrinsicLowering::lower_pow() {
  JeandleRuntimeCalleeFn dpow_callee = select_dual_path_libm_callee(
      "StubRoutines_dpow", &JeandleRuntimeRoutine::StubRoutines_dpow_callee,
      "SharedRuntime_dpow", &JeandleRuntimeRoutine::SharedRuntime_dpow_callee);

  if (dpow_callee != nullptr) {
    // Pop the JVM-stack doubles in reverse order to preserve (base, exponent).
    llvm::Value* exponent = _interp->_jvm->dpop();
    llvm::Value* base = _interp->_jvm->dpop();
    _interp->_jvm->dpush(emit_libm_call(dpow_callee, {base, exponent}));
    return true;
  }
  return emit_llvm_builtin(llvm::Intrinsic::pow);
}

// =============================================================================
// BigInteger limb operations
// =============================================================================

llvm::CallBase* JeandleIntrinsicLowering::emit_big_integer_stub(
    JeandleRuntimeCalleeFn callee_fn, llvm::ArrayRef<llvm::Value*> args) {
  llvm::FunctionCallee callee = callee_fn(_interp->_module);
  llvm::SmallVector<llvm::Value*, 6> stub_args(args);
  for (unsigned i = 0; i < stub_args.size(); ++i) {
    if (stub_args[i]->getType()->isIntegerTy()) {
      // Assembler stubs can consume complete registers. Lengths and indices
      // are nonnegative; a multiplier limb retains its unsigned bit pattern.
      stub_args[i] = _interp->_ir_builder.CreateZExtOrTrunc(
          stub_args[i], callee.getFunctionType()->getParamType(i));
    }
  }
  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ | MEM_WRITE};
  return emit_callsite(callee, llvm::CallingConv::C, stub_args, attrs,
                       /*is_gc_leaf_entry=*/true);
}

bool JeandleIntrinsicLowering::lower_big_integer(vmIntrinsics::ID id) {
  const char* stub_name = nullptr;
  JeandleRuntimeCalleeFn callee_fn = nullptr;
  llvm::SmallVector<SigKind, 6> kinds;
  BasicType return_type = T_ARRAY;
  switch (id) {
    case vmIntrinsics::_multiplyToLen:
      stub_name = "StubRoutines_multiplyToLen";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_multiplyToLen_callee;
      kinds = {SigKind::IntArray, SigKind::Int, SigKind::IntArray, SigKind::Int, SigKind::IntArray};
      break;
    case vmIntrinsics::_squareToLen:
      stub_name = "StubRoutines_squareToLen";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_squareToLen_callee;
      kinds = {SigKind::IntArray, SigKind::Int, SigKind::IntArray, SigKind::Int};
      break;
    case vmIntrinsics::_mulAdd:
      stub_name = "StubRoutines_mulAdd";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_mulAdd_callee;
      kinds = {SigKind::IntArray, SigKind::IntArray, SigKind::Int, SigKind::Int, SigKind::Int};
      return_type = T_INT;
      break;
    case vmIntrinsics::_montgomeryMultiply:
      stub_name = "StubRoutines_montgomeryMultiply";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_montgomeryMultiply_callee;
      kinds = {SigKind::IntArray, SigKind::IntArray, SigKind::IntArray,
               SigKind::Int, SigKind::Long, SigKind::IntArray};
      break;
    case vmIntrinsics::_montgomerySquare:
      stub_name = "StubRoutines_montgomerySquare";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_montgomerySquare_callee;
      kinds = {SigKind::IntArray, SigKind::IntArray, SigKind::Int, SigKind::Long, SigKind::IntArray};
      break;
    case vmIntrinsics::_bigIntegerRightShiftWorker:
    case vmIntrinsics::_bigIntegerLeftShiftWorker:
      if (id == vmIntrinsics::_bigIntegerRightShiftWorker) {
        stub_name = "StubRoutines_bigIntegerRightShift";
        callee_fn = &JeandleRuntimeRoutine::StubRoutines_bigIntegerRightShift_callee;
      } else {
        stub_name = "StubRoutines_bigIntegerLeftShift";
        callee_fn = &JeandleRuntimeRoutine::StubRoutines_bigIntegerLeftShift_callee;
      }
      kinds = {SigKind::IntArray, SigKind::IntArray, SigKind::Int, SigKind::Int, SigKind::Int};
      return_type = T_VOID;
      break;
    default:
      return false;
  }
  ciSignature* sig = _target->signature();
  if (!_target->is_static() || !expect_signature(sig, kinds, return_type) ||
      JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }
  if (id == vmIntrinsics::_mulAdd) {
    // Only this wrapper establishes the array and offset preconditions of
    // the leaf stub. Other callers must retain the complete Java body.
    const ciMethod* caller = _interp->_method;
    if (strcmp(caller->holder()->name()->as_utf8(), "java/math/BigInteger") != 0 ||
        strcmp(caller->name()->as_utf8(), "mulAdd") != 0 ||
        strcmp(caller->signature()->as_symbol()->as_utf8(), "([I[IIII)I") != 0 ||
        _interp->_bytecodes.get_declared_method_holder() == nullptr) {
      return false;
    }
  }

  // Keep the invocation's original arguments live until any allocation has
  // completed. Logical peeks skip the second JVM slot of Montgomery's long.
  llvm::SmallVector<llvm::Value*, 6> args;
  for (unsigned i = 0; i < kinds.size(); ++i) {
    args.push_back(_interp->_jvm->peek_value(kinds.size() - i - 1).value());
  }
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Value* result = nullptr;
  switch (id) {
    case vmIntrinsics::_multiplyToLen: {
      llvm::Value* required = b.CreateAdd(args[1], args[3], "multiply.required");
      llvm::Value* z = args[4];
      llvm::BasicBlock* capacity_bb = llvm::BasicBlock::Create(
          *_interp->_context, "multiply.capacity", _interp->_llvm_func);
      llvm::BasicBlock* allocate_bb = llvm::BasicBlock::Create(
          *_interp->_context, "multiply.allocate", _interp->_llvm_func);
      llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
          *_interp->_context, "multiply.merge", _interp->_llvm_func);
      b.CreateCondBr(b.CreateIsNull(z), allocate_bb, capacity_bb);
      b.SetInsertPoint(capacity_bb);
      b.CreateCondBr(b.CreateICmpSLT(_interp->emit_array_length(z), required), allocate_bb, merge_bb);
      b.SetInsertPoint(allocate_bb);
      llvm::InvokeInst* allocated;
      {
        JeandlePreserveReexecuteState reexecute_scope(_interp);
        _interp->_should_reexecute = true;
        ciTypeArrayKlass* array_klass = ciTypeArrayKlass::make(T_INT);
        allocated = _interp->emit_jeandle_newarray(klass_constant_pointer(array_klass), required,
                                                  nullptr, /*deoptimize_on_exception=*/true);
        RETURN_ON_JEANDLE_ERROR(true);
      }
      llvm::BasicBlock* allocated_bb = b.GetInsertBlock();
      b.CreateBr(merge_bb);
      b.SetInsertPoint(merge_bb);
      _interp->_block->set_tail_llvm_block(merge_bb);
      llvm::PHINode* z_result = b.CreatePHI(z->getType(), 2, "multiply.result");
      z_result->addIncoming(z, capacity_bb);
      z_result->addIncoming(allocated, allocated_bb);
      result = z_result;
      // Form derived pointers only after the allocation's possible GC.
      args = {array_element0_pointer(args[0], T_INT), args[1],
              array_element0_pointer(args[2], T_INT), args[3],
              array_element0_pointer(result, T_INT), required};
      break;
    }
    case vmIntrinsics::_squareToLen:
      result = args[2];
      args[0] = array_element0_pointer(args[0], T_INT);
      args[2] = array_element0_pointer(args[2], T_INT);
      break;
    case vmIntrinsics::_mulAdd: {
      llvm::SmallVector<llvm::Value*, 6> java_args(args);
      for (int i = sig->count() - 1; i >= 0; --i) {
        _interp->_jvm->pop(JeandleType::actual2computational(sig->type_at(i)->basic_type()));
      }
      llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(
          *_interp->_context, "mulAdd.stub", _interp->_llvm_func);
      llvm::BasicBlock* nonpositive_bb = llvm::BasicBlock::Create(
          *_interp->_context, "mulAdd.nonpositive", _interp->_llvm_func);
      llvm::BasicBlock* zero_bb = llvm::BasicBlock::Create(
          *_interp->_context, "mulAdd.zero", _interp->_llvm_func);
      llvm::BasicBlock* java_bb = llvm::BasicBlock::Create(
          *_interp->_context, "mulAdd.java", _interp->_llvm_func);
      llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
          *_interp->_context, "mulAdd.merge", _interp->_llvm_func);
      b.CreateCondBr(b.CreateICmpSGT(args[3], b.getInt32(0)), stub_bb, nonpositive_bb);
      b.SetInsertPoint(nonpositive_bb);
      // The checked wrapper permits nonpositive lengths. MIN_VALUE - 1
      // wraps to MAX_VALUE in the Java loop and must retain its exception.
      b.CreateCondBr(b.CreateICmpEQ(args[3], b.getInt32(min_jint)), java_bb, zero_bb);
      b.SetInsertPoint(zero_bb);
      b.CreateBr(merge_bb);
      b.SetInsertPoint(stub_bb);
      args[2] = b.CreateSub(_interp->emit_array_length(args[0]), args[2], "mulAdd.offset");
      args[0] = array_element0_pointer(args[0], T_INT);
      args[1] = array_element0_pointer(args[1], T_INT);
      llvm::CallBase* carry = emit_big_integer_stub(callee_fn, args);
      llvm::BasicBlock* stub_tail = b.GetInsertBlock();
      b.CreateBr(merge_bb);
      b.SetInsertPoint(java_bb);
      llvm::Value* merged = merge_with_java_fallback(
          {b.getInt32(0), carry}, {zero_bb, stub_tail}, merge_bb, java_args,
          /*has_receiver=*/false, "mulAdd.result");
      RETURN_ON_JEANDLE_ERROR(true);
      _interp->_jvm->ipush(merged);
      return true;
    }
    case vmIntrinsics::_montgomeryMultiply:
    case vmIntrinsics::_montgomerySquare:
      result = args.back();
      for (unsigned i = 0; i < kinds.size(); ++i) {
        if (kinds[i] == SigKind::IntArray) {
          args[i] = array_element0_pointer(args[i], T_INT);
        }
      }
      break;
    case vmIntrinsics::_bigIntegerRightShiftWorker:
    case vmIntrinsics::_bigIntegerLeftShiftWorker: {
      llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(
          *_interp->_context, "bigInteger.shift.stub", _interp->_llvm_func);
      llvm::BasicBlock* done_bb = llvm::BasicBlock::Create(
          *_interp->_context, "bigInteger.shift.done", _interp->_llvm_func);
      // Both workers perform no array access for zero iterations. Keep the
      // branch visible to inlining and LLVM even when the count is dynamic.
      b.CreateCondBr(b.CreateICmpEQ(args[4], b.getInt32(0)), done_bb, stub_bb);
      b.SetInsertPoint(stub_bb);
      args[0] = array_element0_pointer(args[0], T_INT);
      args[1] = array_element0_pointer(args[1], T_INT);
      emit_big_integer_stub(callee_fn, args);
      b.CreateBr(done_bb);
      b.SetInsertPoint(done_bb);
      _interp->_block->set_tail_llvm_block(done_bb);
      for (int i = sig->count() - 1; i >= 0; --i) {
        _interp->_jvm->pop(JeandleType::actual2computational(sig->type_at(i)->basic_type()));
      }
      return true;
    }
    default:
      ShouldNotReachHere();
  }
  for (int i = sig->count() - 1; i >= 0; --i) {
    _interp->_jvm->pop(JeandleType::actual2computational(sig->type_at(i)->basic_type()));
  }
  llvm::CallBase* call = emit_big_integer_stub(callee_fn, args);
  if (return_type == T_ARRAY) {
    _interp->_jvm->apush(result);
  } else if (return_type == T_INT) {
    _interp->_jvm->ipush(call);
  }
  return true;
}

// =============================================================================
// Checksums and Base64
// =============================================================================

bool JeandleIntrinsicLowering::lower_update_crc32() {
  if (!_target->is_static() ||
      !expect_signature(_target->signature(), {SigKind::Int, SigKind::Int}, T_INT) ||
      StubRoutines::crc_table_addr() == nullptr) {
    return false;
  }

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* byte = _interp->_jvm->ipop();
  llvm::Value* crc = builder.CreateNot(_interp->_jvm->ipop());
  llvm::Value* index = builder.CreateAnd(builder.CreateXor(crc, byte), builder.getInt32(0xff));
  llvm::Type* table_type = llvm::PointerType::get(
      *_interp->_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* table = builder.CreateIntToPtr(
      builder.getInt64((intptr_t)StubRoutines::crc_table_addr()), table_type);
  llvm::Value* element = builder.CreateInBoundsGEP(
      builder.getInt32Ty(), table, builder.CreateZExt(index, native_word_type(*_interp->_context)));
  llvm::LoadInst* value = builder.CreateLoad(builder.getInt32Ty(), element, "crc32.byte.value");
  // The table is a const array fixed before any Java code runs.
  value->setMetadata(llvm::LLVMContext::MD_invariant_load, llvm::MDNode::get(*_interp->_context, {}));
  _interp->_jvm->ipush(builder.CreateNot(
      builder.CreateXor(value, builder.CreateLShr(crc, builder.getInt32(8)))));
  return true;
}

bool JeandleIntrinsicLowering::lower_update_checksum(vmIntrinsics::ID id) {
  bool direct;
  bool crc32c = false;
  const char* stub_name;
  JeandleRuntimeCalleeFn callee;
  switch (id) {
    case vmIntrinsics::_updateBytesCRC32:
      direct = false;
      stub_name = "StubRoutines_updateBytesCRC32";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesCRC32_callee;
      break;
    case vmIntrinsics::_updateByteBufferCRC32:
      direct = true;
      stub_name = "StubRoutines_updateBytesCRC32_direct";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesCRC32_direct_callee;
      break;
    case vmIntrinsics::_updateBytesCRC32C:
      direct = false;
      crc32c = true;
      stub_name = "StubRoutines_updateBytesCRC32C";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesCRC32C_callee;
      break;
    case vmIntrinsics::_updateDirectByteBufferCRC32C:
      direct = true;
      crc32c = true;
      stub_name = "StubRoutines_updateBytesCRC32C_direct";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesCRC32C_direct_callee;
      break;
    case vmIntrinsics::_updateBytesAdler32:
      direct = false;
      stub_name = "StubRoutines_updateBytesAdler32";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesAdler32_callee;
      break;
    case vmIntrinsics::_updateByteBufferAdler32:
      direct = true;
      stub_name = "StubRoutines_updateBytesAdler32_direct";
      callee = &JeandleRuntimeRoutine::StubRoutines_updateBytesAdler32_direct_callee;
      break;
    default:
      return false;
  }
  if (!_target->is_static() ||
      !expect_signature(_target->signature(),
                        {SigKind::Int, direct ? SigKind::Long : SigKind::ByteArray,
                         SigKind::Int, SigKind::Int}, T_INT) ||
      JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // Null checks retain the invocation operands for deoptimization.
  if (!direct) {
    _interp->null_check(_interp->_jvm->raw_peek(2).value());
  }
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* length = _interp->_jvm->ipop();
  llvm::Value* offset = _interp->_jvm->ipop();
  llvm::Value* buffer = direct ? _interp->_jvm->lpop() : _interp->_jvm->apop();
  llvm::Value* state = _interp->_jvm->ipop();
  if (crc32c) {
    // CRC32C's final argument is the exclusive end position.
    length = builder.CreateSub(length, offset);
  }

  llvm::Value* data;
  if (direct) {
    llvm::Type* ptr_type = llvm::PointerType::get(
        *_interp->_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
    data = builder.CreateIntToPtr(buffer, ptr_type);
    data = builder.CreatePtrAdd(data, builder.CreateSExtOrTrunc(
        offset, native_word_type(*_interp->_context)));
  } else {
    data = array_data_pointer(buffer, T_BYTE, offset);
  }
  // Some platform stubs consume the full native register for lengths.
  // The x86 and AArch64 CRC32C stubs use native tables or CRC instructions.
  // They do not consume the Java byteTable passed by other compiler callers.
  llvm::SmallVector<llvm::Value*, 3> args = {
      state, data, builder.CreateZExtOrTrunc(length, native_word_type(*_interp->_context))};
  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ};
  llvm::CallBase* call = emit_callsite(callee(_interp->_module), llvm::CallingConv::C,
                                       args, attrs, /*is_gc_leaf_entry=*/true);
  set_stub_memory_effects(call, /*writes=*/false);
  _interp->_jvm->ipush(call);
  return true;
}

bool JeandleIntrinsicLowering::lower_base64(vmIntrinsics::ID id) {
  bool encode = id == vmIntrinsics::_base64_encodeBlock;
  // Jeandle's decode kernel is only registered where it replaces the shared
  // stub (see JeandleRuntimeRoutine::generate_base64_decode_stub).
  const char* stub_name = encode ? "StubRoutines_base64_encodeBlock"
                                 : JeandleRuntimeRoutine::_base64_decode_stub;
  JeandleRuntimeCalleeFn callee = encode
      ? &JeandleRuntimeRoutine::StubRoutines_base64_encodeBlock_callee
      : &JeandleRuntimeRoutine::base64_decode_stub_callee;
  if (!encode && JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    stub_name = "StubRoutines_base64_decodeBlock";
    callee = &JeandleRuntimeRoutine::StubRoutines_base64_decodeBlock_callee;
  }
  bool signature_ok = encode
      ? expect_signature(_target->signature(),
                         {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                          SigKind::ByteArray, SigKind::Int, SigKind::Boolean}, T_VOID)
      : expect_signature(_target->signature(),
                         {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                          SigKind::ByteArray, SigKind::Int, SigKind::Boolean,
                          SigKind::Boolean}, T_INT);
  if (_target->is_static() || !signature_ok ||
      JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  _interp->null_check(_interp->_jvm->raw_peek(encode ? 5 : 6).value());
  _interp->null_check(_interp->_jvm->raw_peek(encode ? 2 : 3).value());
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* mime = encode ? nullptr : _interp->_jvm->ipop();
  llvm::Value* url = _interp->_jvm->ipop();
  llvm::Value* dp = _interp->_jvm->ipop();
  llvm::Value* dst = _interp->_jvm->apop();
  llvm::Value* sl = _interp->_jvm->ipop();
  llvm::Value* sp = _interp->_jvm->ipop();
  llvm::Value* src = _interp->_jvm->apop();
  _interp->_jvm->apop();  // receiver, checked by invoke()

  llvm::Type* word = native_word_type(*_interp->_context);
  // Stubs receive element0 and independent offsets, including the source end.
  llvm::SmallVector<llvm::Value*, 7> args = {
      array_element0_pointer(src, T_BYTE), builder.CreateZExtOrTrunc(sp, word),
      builder.CreateZExtOrTrunc(sl, word), array_element0_pointer(dst, T_BYTE),
      builder.CreateZExtOrTrunc(dp, word), builder.CreateZExtOrTrunc(url, word)};
  if (!encode) {
    args.push_back(builder.CreateZExtOrTrunc(mime, word));
  }
  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ | MEM_WRITE};
  llvm::CallBase* result = emit_callsite(callee(_interp->_module), llvm::CallingConv::C,
                                        args, attrs, /*is_gc_leaf_entry=*/true);
  set_stub_memory_effects(result, /*writes=*/true);
  if (!encode) {
    _interp->_jvm->ipush(result);
  }
  return true;
}

// Single-block digest compression (MD5/SHA).
bool JeandleIntrinsicLowering::lower_digestBase_implCompress(vmIntrinsics::ID id) {
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig, {SigKind::ByteArray, SigKind::Int}, T_ILLEGAL)) {
    return false;
  }

  const char* state_signature = nullptr;
  const char* stub_name = nullptr;
  BasicType state_element_type = T_ILLEGAL;
  JeandleRuntimeCalleeFn callee_fn = nullptr;
  switch (id) {
    case vmIntrinsics::_md5_implCompress:
      state_signature = "[I";
      state_element_type = T_INT;
      stub_name = "StubRoutines_md5_implCompress";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_md5_implCompress_callee;
      break;
    case vmIntrinsics::_sha_implCompress:
      state_signature = "[I";
      state_element_type = T_INT;
      stub_name = "StubRoutines_sha1_implCompress";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_sha1_implCompress_callee;
      break;
    case vmIntrinsics::_sha2_implCompress:
      state_signature = "[I";
      state_element_type = T_INT;
      stub_name = "StubRoutines_sha256_implCompress";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_sha256_implCompress_callee;
      break;
    case vmIntrinsics::_sha5_implCompress:
      state_signature = "[J";
      state_element_type = T_LONG;
      stub_name = "StubRoutines_sha512_implCompress";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_sha512_implCompress_callee;
      break;
    case vmIntrinsics::_sha3_implCompress:
      state_signature = "[B";
      state_element_type = T_BYTE;
      stub_name = "StubRoutines_sha3_implCompress";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_sha3_implCompress_callee;
      break;
    default:
      return false;
  }

  // StubRoutines entries are generated only on supported platforms. Never
  // materialize a direct call when the entry is absent.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  ciInstanceKlass* holder = _target->holder();
  ciField* state_field = find_instance_field(holder, "state", state_signature);
  if (state_field == nullptr) {
    return false;
  }

  ciField* block_size_field = nullptr;
  if (id == vmIntrinsics::_sha3_implCompress) {
    block_size_field = find_instance_field(holder, "blockSize", "I");
    if (block_size_field == nullptr) {
      return false;
    }
  }

  // The intrinsic is entered with receiver, byte[] and offset on the JVM
  // stack. Peek until all optional checks and field lookups have succeeded so
  // a false return leaves the stack untouched for the normal invoke path.
  llvm::Value* receiver = _interp->_jvm->raw_peek(2).value();
  llvm::Value* src = _interp->_jvm->raw_peek(1).value();
  llvm::Value* ofs = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(src);

  // Commit: pop all operands; the values stay live as SSA across the call.
  _interp->_jvm->ipop();  // ofs
  _interp->_jvm->apop();  // src
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::Value* src_start = array_data_pointer(src, T_BYTE, ofs,
                                              "sha_src_start");
  llvm::Value* state_array =
      load_instance_object_field(receiver, state_field, "sha_state_array");
  llvm::Value* state_base = array_element0_pointer(state_array,
                                                   state_element_type,
                                                   "sha_state_base");

  if (block_size_field == nullptr) {
    emit_crypto_stub(callee_fn, {src_start, state_base});
  } else {
    llvm::Value* block_size_addr = _interp->compute_instance_field_address(
        receiver, block_size_field->offset_in_bytes());
    llvm::Value* block_size = _interp->load_from_address(block_size_addr,
                                                         T_INT,
                                                         llvm::AtomicOrdering::Unordered);
    llvm::IRBuilder<>& builder = _interp->_ir_builder;
    block_size = builder.CreateZExtOrTrunc(
        block_size, native_word_type(*_interp->_context));
    emit_crypto_stub(callee_fn, {src_start, state_base, block_size});
  }
  return true;
}

// =============================================================================
// Shared stub-intrinsic helpers
// =============================================================================

void JeandleIntrinsicLowering::set_stub_memory_effects(llvm::CallBase* call, bool writes) {
  call->setMemoryEffects(llvm::MemoryEffects::argMemOnly(
                             writes ? llvm::ModRefInfo::ModRef : llvm::ModRefInfo::Ref)
                             .getWithModRef(llvm::MemoryEffects::Location::InaccessibleMem,
                                            llvm::ModRefInfo::Ref));
}

llvm::CallBase* JeandleIntrinsicLowering::emit_crypto_stub(
    JeandleRuntimeCalleeFn callee, llvm::ArrayRef<llvm::Value*> args) {
  static constexpr CallSiteAttributeMetadata attrs = {
      CTRL_NONE, MEM_READ | MEM_WRITE};
  llvm::CallBase* call = emit_callsite(callee(_interp->_module), llvm::CallingConv::C,
                                      args, attrs, /*is_gc_leaf_entry=*/true);
  set_stub_memory_effects(call, /*writes=*/true);
  return call;
}

bool JeandleIntrinsicLowering::expect_signature(
    const ciSignature* sig, llvm::ArrayRef<SigKind> params, BasicType ret) {
  if (sig->count() != static_cast<int>(params.size())) {
    return false;
  }
  int index = 0;
  for (SigKind kind : params) {
    ciType* type = sig->type_at(index++);
    BasicType basic;
    const char* array_name;  // nullptr for non-array kinds
    switch (kind) {
      case SigKind::ByteArray:  basic = T_ARRAY;  array_name = "[B"; break;
      case SigKind::IntArray:   basic = T_ARRAY;  array_name = "[I"; break;
      case SigKind::LongArray:  basic = T_ARRAY;  array_name = "[J"; break;
      case SigKind::Int:        basic = T_INT;     array_name = nullptr; break;
      case SigKind::Long:       basic = T_LONG;    array_name = nullptr; break;
      case SigKind::Boolean:    basic = T_BOOLEAN; array_name = nullptr; break;
      case SigKind::Object:     basic = T_OBJECT; array_name = nullptr; break;
      default:                  return false;
    }
    // Only array types carry a name(); the name comparison must be reached
    // after the basic-type check so it never dereferences a basic ciType.
    if (type->basic_type() != basic ||
        (array_name != nullptr &&
         (type->name() == nullptr || strcmp(type->name(), array_name) != 0))) {
      return false;
    }
  }
  return ret == T_ILLEGAL || sig->return_type()->basic_type() == ret;
}

ciInstanceKlass* JeandleIntrinsicLowering::resolve_loaded_instance_klass(
    const char* klass_name) {
  ciKlass* klass = const_cast<ciMethod*>(_target)->holder()->find_klass(
      ciSymbol::make(klass_name));
  if (klass == nullptr || !klass->is_loaded() || !klass->is_instance_klass()) {
    return nullptr;
  }
  return klass->as_instance_klass();
}

ciField* JeandleIntrinsicLowering::find_instance_field(
    ciInstanceKlass* holder, const char* name, const char* signature) {
  return holder->get_field_by_name(ciSymbol::make(name),
                                   ciSymbol::make(signature), false);
}

llvm::Value* JeandleIntrinsicLowering::array_element0_pointer(
    llvm::Value* array, BasicType elem_type, const char* name) {
  return array_data_pointer(array, elem_type, nullptr, name);
}

llvm::Value* JeandleIntrinsicLowering::array_data_pointer(
    llvm::Value* array, BasicType elem_type, llvm::Value* byte_offset,
    const char* name) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::IntegerType* offset_type = builder.getIntPtrTy(
      _interp->_module.getDataLayout(), llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
  llvm::Value* offset = llvm::ConstantInt::get(
      offset_type, arrayOopDesc::base_offset_in_bytes(elem_type));
  if (byte_offset != nullptr) {
    // Array offsets can approach Integer.MAX_VALUE. Add the header only
    // after extending the Java offset to the native address width.
    offset = builder.CreateAdd(offset, builder.CreateSExtOrTrunc(byte_offset, offset_type));
  }
  return builder.CreateInBoundsPtrAdd(array, offset, name);
}

llvm::Value* JeandleIntrinsicLowering::load_instance_object_field(
    llvm::Value* obj, ciField* field, const char* name) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* field_addr = _interp->compute_instance_field_address(
      obj, field->offset_in_bytes());
  BasicType ref_type = field->layout_type();
  if (UseCompressedOops && is_reference_type(ref_type)) {
    ref_type = T_NARROWOOP;
  }
  llvm::Value* value = _interp->load_from_address(
      field_addr, ref_type, llvm::AtomicOrdering::Unordered);
  if (ref_type == T_NARROWOOP) {
    value = builder.CreateAddrSpaceCast(
        value, JeandleType::java2llvm(T_OBJECT, *_interp->_context), name);
  }
  return value;
}

llvm::Value* JeandleIntrinsicLowering::klass_constant_pointer(ciKlass* klass) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::PointerType* klass_type = llvm::PointerType::get(
      *_interp->_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  return builder.CreateIntToPtr(
      builder.getInt64((intptr_t)klass->constant_encoding()), klass_type);
}

llvm::Value* JeandleIntrinsicLowering::merge_with_java_fallback(
    llvm::ArrayRef<llvm::Value*> stub_results,
    llvm::ArrayRef<llvm::BasicBlock*> stub_blocks,
    llvm::BasicBlock* merge_bb,
    llvm::ArrayRef<llvm::Value*> java_args,
    bool has_receiver,
    const llvm::Twine& phi_name) {
  assert(!stub_results.empty() && stub_results.size() == stub_blocks.size(),
         "one result per guarded stub path");
  assert(merge_bb != nullptr, "merge block must exist");
  assert(_interp->_bytecodes.get_declared_method_holder() != nullptr,
         "declared holder must be available");

  llvm::IRBuilder<>& builder = _interp->_ir_builder;

  // Fallback for every guard miss: a normal Java call of the intrinsified
  // method. The call is statically bound to the target, whose standalone
  // compilation keeps the original Java body.
  llvm::InvokeInst* java_call = _interp->emit_java_call(
      const_cast<ciMethod*>(_target),
      _interp->_bytecodes.get_declared_method_holder(),
      _target->signature(), java_args, has_receiver,
      /*is_method_handle_invoke=*/false, _interp->_bytecodes.cur_bc_raw(),
      /*call_does_dispatch=*/false);
  if (JeandleCompilation::jeandle_error_occurred()) {
    return nullptr;
  }
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* java_tail_bb = builder.GetInsertBlock();

  builder.SetInsertPoint(merge_bb);
  _interp->_block->set_tail_llvm_block(merge_bb);
  llvm::PHINode* result = builder.CreatePHI(
      JeandleType::java2llvm(T_INT, *_interp->_context),
      stub_results.size() + 1, phi_name);
  for (size_t i = 0; i < stub_results.size(); ++i) {
    result->addIncoming(stub_results[i], stub_blocks[i]);
  }
  result->addIncoming(java_call, java_tail_bb);
  return result;
}

// =============================================================================
// lower_digestBase_implCompressMB — multi-block digest compression
// =============================================================================

// Mirrors C2's predicated inline_digestBase_implCompressMB: the shared
// DigestBase.implCompressMultiBlock0 is intrinsified per receiver algorithm
// with an instanceof guard per branch; receivers that match no branch run
// the normal Java loop (the virtual implCompress dispatch) via a plain call.
bool JeandleIntrinsicLowering::lower_digestBase_implCompressMB() {
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int, SigKind::Int},
                        T_ILLEGAL)) {
    return false;
  }

  struct MBSpec {
    vmIntrinsics::ID gate_id;         // per-algorithm Use*Intrinsics gate
    const char* klass_name;
    const char* label;                // block naming
    const char* stub_name;            // JeandleRuntimeRoutine entry name
    JeandleRuntimeCalleeFn callee;
    const char* state_signature;      // state field type
    BasicType state_elem;
    bool has_block_size;              // SHA3 passes blockSize to the stub
  };
  static const MBSpec SPECS[] = {
      { vmIntrinsics::_md5_implCompress, "sun/security/provider/MD5", "md5",
        "StubRoutines_md5_implCompressMB",
        &JeandleRuntimeRoutine::StubRoutines_md5_implCompressMB_callee,
        "[I", T_INT, false },
      { vmIntrinsics::_sha_implCompress, "sun/security/provider/SHA", "sha1",
        "StubRoutines_sha1_implCompressMB",
        &JeandleRuntimeRoutine::StubRoutines_sha1_implCompressMB_callee,
        "[I", T_INT, false },
      { vmIntrinsics::_sha2_implCompress, "sun/security/provider/SHA2", "sha256",
        "StubRoutines_sha256_implCompressMB",
        &JeandleRuntimeRoutine::StubRoutines_sha256_implCompressMB_callee,
        "[I", T_INT, false },
      { vmIntrinsics::_sha5_implCompress, "sun/security/provider/SHA5", "sha512",
        "StubRoutines_sha512_implCompressMB",
        &JeandleRuntimeRoutine::StubRoutines_sha512_implCompressMB_callee,
        "[J", T_LONG, false },
      { vmIntrinsics::_sha3_implCompress, "sun/security/provider/SHA3", "sha3",
        "StubRoutines_sha3_implCompressMB",
        &JeandleRuntimeRoutine::StubRoutines_sha3_implCompressMB_callee,
        "[B", T_BYTE, true },
  };

  // Compile-time branch gating, like C2's predicate selection: the
  // algorithm's Use*Intrinsics flag must be on (the MB id itself only
  // requires one of the five), the platform must have generated the MB
  // stub, and the algorithm class and its fields must be resolvable.
  struct ResolvedMB { const MBSpec* spec; ciInstanceKlass* klass;
                      ciField* state_field; ciField* block_size_field; };
  llvm::SmallVector<ResolvedMB, 5> branches;
  for (const MBSpec& spec : SPECS) {
    if (vmIntrinsics::is_disabled_by_flags(spec.gate_id)) continue;
    if (JeandleRuntimeRoutine::find_routine_entry(spec.stub_name) == nullptr) continue;
    ciInstanceKlass* klass = resolve_loaded_instance_klass(spec.klass_name);
    if (klass == nullptr) continue;
    ciField* state = find_instance_field(klass, "state", spec.state_signature);
    if (state == nullptr) continue;
    ciField* block_size = spec.has_block_size
        ? find_instance_field(klass, "blockSize", "I") : nullptr;
    if (spec.has_block_size && block_size == nullptr) continue;
    branches.push_back({&spec, klass, state, block_size});
  }
  if (branches.empty()) {
    return false;
  }

  // All compile-time checks must happen before the operand stack is touched;
  // this includes the declared holder for the potential Java fallback call.
  if (_interp->_bytecodes.get_declared_method_holder() == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure.
  llvm::Value* receiver = _interp->_jvm->raw_peek(3).value();
  llvm::Value* src = _interp->_jvm->raw_peek(2).value();
  llvm::Value* ofs = _interp->_jvm->raw_peek(1).value();
  llvm::Value* limit = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(src);

  // Commit: pop all operands; the values stay live as SSA across branches.
  _interp->_jvm->ipop();  // limit
  _interp->_jvm->ipop();  // ofs
  _interp->_jvm->apop();  // b
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;

  llvm::Value* src_start = array_data_pointer(src, T_BYTE, ofs);
  llvm::IntegerType* word_type = native_word_type(ctx);

  llvm::BasicBlock* merge_bb =
      llvm::BasicBlock::Create(ctx, "digestMB_merge", _interp->_llvm_func);
  llvm::SmallVector<llvm::Value*, 6> results;
  llvm::SmallVector<llvm::BasicBlock*, 6> result_blocks;

  for (const ResolvedMB& branch : branches) {
    // invoke() has already checked the receiver for null. Each branch
    // assumes it is the receiver's algorithm, so its miss edge (the next
    // guard, and finally the Java fallback) stays cold like C2's PROB_MIN
    // predicates.
    llvm::Value* hit = _interp->call_java_op(
        "jeandle.check_instanceof",
        {klass_constant_pointer(branch.klass), receiver});

    llvm::BasicBlock* hit_bb = llvm::BasicBlock::Create(
        ctx, std::string("digestMB_") + branch.spec->label + "_hit",
        _interp->_llvm_func);
    llvm::BasicBlock* next_bb = llvm::BasicBlock::Create(
        ctx, std::string("digestMB_") + branch.spec->label + "_next",
        _interp->_llvm_func);
    builder.CreateCondBr(hit, hit_bb, next_bb, guard_miss_weights(ctx));

    builder.SetInsertPoint(hit_bb);
    llvm::Value* state_array =
        load_instance_object_field(receiver, branch.state_field);
    llvm::Value* state_base =
        array_element0_pointer(state_array, branch.spec->state_elem);
    // Match each entry's register contract directly from the Java values.
    // x86 MD5 uses 32-bit offsets; the other entries consume native words.
    llvm::FunctionType* stub_type = branch.spec->callee(_interp->_module).getFunctionType();
    llvm::Type* offset_type = stub_type->getParamType(branch.spec->has_block_size ? 3 : 2);
    llvm::Value* stub_ofs = builder.CreateSExtOrTrunc(ofs, offset_type);
    llvm::Value* stub_limit = builder.CreateSExtOrTrunc(limit, offset_type);
    llvm::CallBase* call;
    if (branch.block_size_field == nullptr) {
      call = emit_crypto_stub(branch.spec->callee,
                           {src_start, state_base, stub_ofs, stub_limit});
    } else {
      llvm::Value* block_size_addr = _interp->compute_instance_field_address(
          receiver, branch.block_size_field->offset_in_bytes());
      llvm::Value* block_size = _interp->load_from_address(
          block_size_addr, T_INT, llvm::AtomicOrdering::Unordered);
      block_size = builder.CreateZExtOrTrunc(block_size, word_type);
      call = emit_crypto_stub(branch.spec->callee,
                           {src_start, state_base, block_size, stub_ofs, stub_limit});
    }
    builder.CreateBr(merge_bb);
    results.push_back(call);
    result_blocks.push_back(builder.GetInsertBlock());
    builder.SetInsertPoint(next_bb);
  }

  // No guard matched: run the original Java loop (virtual implCompress
  // dispatch preserved by the callee) through a normal call.
  llvm::Value* mb_ofs = merge_with_java_fallback(
      results, result_blocks, merge_bb, {receiver, src, ofs, limit},
      /*has_receiver=*/true, "digestMB_ofs");
  if (mb_ofs == nullptr) {
    return true;
  }
  _interp->_jvm->ipush(mb_ofs);
  return true;
}

// =============================================================================
// lower_aescrypt_block — AESCrypt single-block encrypt/decrypt
// =============================================================================

// AESCrypt.implEncryptBlock/implDecryptBlock is only called with an AESCrypt
// receiver, so it bridges straight to the single-block stub without a guard,
// like the single-block digest lowering.
bool JeandleIntrinsicLowering::lower_aescrypt_block(vmIntrinsics::ID id) {
  const char* stub_name = nullptr;
  JeandleRuntimeCalleeFn callee_fn = nullptr;
  switch (id) {
    case vmIntrinsics::_aescrypt_encryptBlock:
      stub_name = "StubRoutines_aescrypt_encryptBlock";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_aescrypt_encryptBlock_callee;
      break;
    case vmIntrinsics::_aescrypt_decryptBlock:
      stub_name = "StubRoutines_aescrypt_decryptBlock";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_aescrypt_decryptBlock_callee;
      break;
    default:
      return false;
  }

  // implEncryptBlock(byte[] in, int inOffset, byte[] out, int outOffset)
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int,
                         SigKind::ByteArray, SigKind::Int}, T_VOID)) {
    return false;
  }

  // StubRoutines entries are generated only on platforms with AES
  // instructions; never materialize a direct call when the entry is absent.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  ciField* k_field = find_instance_field(_target->holder(), "K", "[I");
  if (k_field == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure.
  llvm::Value* receiver = _interp->_jvm->raw_peek(4).value();
  llvm::Value* src      = _interp->_jvm->raw_peek(3).value();
  llvm::Value* src_ofs  = _interp->_jvm->raw_peek(2).value();
  llvm::Value* dst      = _interp->_jvm->raw_peek(1).value();
  llvm::Value* dst_ofs  = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(src);
  _interp->null_check(dst);

  // Commit: pop all operands; the values stay live as SSA across the call.
  _interp->_jvm->ipop();  // dst_ofs
  _interp->_jvm->apop();  // dst
  _interp->_jvm->ipop();  // src_ofs
  _interp->_jvm->apop();  // src
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::Value* src_start = array_data_pointer(src, T_BYTE, src_ofs);
  llvm::Value* dst_start = array_data_pointer(dst, T_BYTE, dst_ofs);
  llvm::Value* k_array = load_instance_object_field(receiver, k_field);
  llvm::Value* k_start = array_element0_pointer(k_array, T_INT);

  emit_crypto_stub(callee_fn, {src_start, dst_start, k_start});
  return true;
}

// =============================================================================
// lower_block_cipher_mode — guarded CBC/ECB AES block-cipher intrinsics
// =============================================================================

// Mirrors C2's predicated inline_cipherBlockChaining_AESCrypt /
// inline_electronicCodeBook_AESCrypt: the shared FeedbackCipher mode methods
// are intrinsified behind an instanceof guard on the runtime type of the
// embeddedCipher field. Non-AES and null embedded ciphers take a normal Java
// call, and so does decryption with conjoint src==dst buffers: like C2's
// conservative predicate, the guard keeps the Java loop's observable
// behavior, which the stub's in-place block updates would not reproduce for
// that buffer shape.
bool JeandleIntrinsicLowering::lower_block_cipher_mode(vmIntrinsics::ID id) {
  const char* label = nullptr;                // IR block-name prefix
  const char* stub_name = nullptr;
  JeandleRuntimeCalleeFn callee_fn = nullptr;
  bool has_r_vector = false;                  // CBC passes the r vector
  bool decrypting = false;
  switch (id) {
    case vmIntrinsics::_cipherBlockChaining_encryptAESCrypt:
      label = "cbc";
      stub_name = "StubRoutines_cipherBlockChaining_encryptAESCrypt";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_cipherBlockChaining_encryptAESCrypt_callee;
      has_r_vector = true;
      break;
    case vmIntrinsics::_cipherBlockChaining_decryptAESCrypt:
      label = "cbc";
      stub_name = "StubRoutines_cipherBlockChaining_decryptAESCrypt";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_cipherBlockChaining_decryptAESCrypt_callee;
      has_r_vector = true;
      decrypting = true;
      break;
    case vmIntrinsics::_electronicCodeBook_encryptAESCrypt:
      label = "ecb";
      stub_name = "StubRoutines_electronicCodeBook_encryptAESCrypt";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_electronicCodeBook_encryptAESCrypt_callee;
      break;
    case vmIntrinsics::_electronicCodeBook_decryptAESCrypt:
      label = "ecb";
      stub_name = "StubRoutines_electronicCodeBook_decryptAESCrypt";
      callee_fn = &JeandleRuntimeRoutine::StubRoutines_electronicCodeBook_decryptAESCrypt_callee;
      decrypting = true;
      break;
    default:
      return false;
  }

  // implEncrypt(byte[] src, int srcOfs, int len, byte[] dst, int dstOfs): int
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                         SigKind::ByteArray, SigKind::Int}, T_INT)) {
    return false;
  }

  // Platform stub generation is conditional (x86 registers the ECB stubs
  // only with AVX512 VAES); a missing entry closes the intrinsic.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // embeddedCipher is declared by FeedbackCipher; AESCrypt may not be loaded
  // yet when some other SymmetricCipher reached this call site, in which case
  // the guard could not be closed and the intrinsic is declined.
  ciInstanceKlass* holder = _target->holder();
  ciField* embedded_field = find_instance_field(
      holder, "embeddedCipher", "Lcom/sun/crypto/provider/SymmetricCipher;");
  ciInstanceKlass* aes_klass =
      resolve_loaded_instance_klass("com/sun/crypto/provider/AESCrypt");
  if (embedded_field == nullptr || aes_klass == nullptr) {
    return false;
  }
  ciField* k_field = find_instance_field(aes_klass, "K", "[I");
  ciField* r_field = nullptr;
  if (k_field == nullptr) {
    return false;
  }
  if (has_r_vector) {
    r_field = find_instance_field(holder, "r", "[B");
    if (r_field == nullptr) {
      return false;
    }
  }

  // The fallback call needs the statically resolved holder; resolve it
  // before the operand stack is touched (the merge helper asserts it).
  if (_interp->_bytecodes.get_declared_method_holder() == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure.
  llvm::Value* receiver = _interp->_jvm->raw_peek(5).value();
  llvm::Value* src      = _interp->_jvm->raw_peek(4).value();
  llvm::Value* src_ofs  = _interp->_jvm->raw_peek(3).value();
  llvm::Value* len      = _interp->_jvm->raw_peek(2).value();
  llvm::Value* dst      = _interp->_jvm->raw_peek(1).value();
  llvm::Value* dst_ofs  = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(src);
  _interp->null_check(dst);

  // Commit: pop all operands; the values stay live as SSA across branches.
  _interp->_jvm->ipop();  // dst_ofs
  _interp->_jvm->apop();  // dst
  _interp->_jvm->ipop();  // len
  _interp->_jvm->ipop();  // src_ofs
  _interp->_jvm->apop();  // src
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;

  llvm::Value* src_start = array_data_pointer(src, T_BYTE, src_ofs);
  llvm::Value* dst_start = array_data_pointer(dst, T_BYTE, dst_ofs);

  llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(
      ctx, std::string(label) + "_stub", _interp->_llvm_func);
  llvm::BasicBlock* fallback_bb = llvm::BasicBlock::Create(
      ctx, std::string(label) + "_fallback", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
      ctx, std::string(label) + "_merge", _interp->_llvm_func);

  // Guard: the embedded cipher must be an AESCrypt at runtime. The
  // jeandle.instanceof JavaOp is null-safe, so a null embeddedCipher simply
  // takes the Java path like any other non-AES cipher. Like C2's predicates
  // the guard-miss (Java fallback) edge stays cold.
  llvm::Value* embedded = load_instance_object_field(receiver, embedded_field);
  llvm::CallInst* is_aes = _interp->call_java_op(
      "jeandle.instanceof", {klass_constant_pointer(aes_klass), embedded});
  llvm::Value* embedded_ok = builder.CreateICmpNE(
      is_aes, builder.getInt32(0), std::string(label) + "_embedded_is_aes");

  if (!decrypting) {
    builder.CreateCondBr(embedded_ok, stub_bb, fallback_bb,
                         guard_miss_weights(ctx));
  } else {
    // Decrypt also rejects conjoint src==dst buffers; the Java loop produces
    // the right plaintext for them, the block-at-a-time stubs do not.
    llvm::BasicBlock* embedded_aes_bb = llvm::BasicBlock::Create(
        ctx, std::string(label) + "_embedded_aes", _interp->_llvm_func);
    builder.CreateCondBr(embedded_ok, embedded_aes_bb, fallback_bb,
                         guard_miss_weights(ctx));
    builder.SetInsertPoint(embedded_aes_bb);
    llvm::Value* disjoint = builder.CreateICmpNE(
        src, dst, std::string(label) + "_disjoint");
    builder.CreateCondBr(disjoint, stub_bb, fallback_bb,
                         guard_miss_weights(ctx));
  }

  // Stub fast path: the guard proved the embedded cipher is an AESCrypt, so
  // loading its key schedule and the mode state is safe.
  builder.SetInsertPoint(stub_bb);
  llvm::Value* k_array = load_instance_object_field(embedded, k_field);
  llvm::Value* k_start = array_element0_pointer(k_array, T_INT);
  // Some stubs consume the full native register even though Java lengths
  // are ints. Make the non-negative byte count explicit in the native ABI.
  llvm::Value* stub_len = builder.CreateZExtOrTrunc(
      len, native_word_type(ctx));
  llvm::CallBase* stub_call;
  if (has_r_vector) {
    llvm::Value* r_array = load_instance_object_field(receiver, r_field);
    llvm::Value* r_start = array_element0_pointer(r_array, T_BYTE);
    stub_call = emit_crypto_stub(callee_fn, {src_start, dst_start, k_start, r_start, stub_len});
  } else {
    stub_call = emit_crypto_stub(callee_fn, {src_start, dst_start, k_start, stub_len});
  }
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* stub_tail_bb = builder.GetInsertBlock();

  // Guard misses run the original Java method.
  builder.SetInsertPoint(fallback_bb);
  llvm::Value* result = merge_with_java_fallback(
      {stub_call}, {stub_tail_bb}, merge_bb,
      {receiver, src, src_ofs, len, dst, dst_ofs}, /*has_receiver=*/true,
      std::string(label) + "_result");
  if (result == nullptr) {
    return true;
  }
  _interp->_jvm->ipush(result);
  return true;
}

// =============================================================================
// lower_counter_mode — guarded CTR AES intrinsic
// =============================================================================

// Mirrors C2's predicated inline_counterMode_AESCrypt: CounterMode.implCrypt
// is shared by every counter-style cipher, so the fast path guards on the
// runtime type of the embeddedCipher field and every non-AES (or null)
// embedded cipher takes a normal Java call. Unlike the CBC/ECB modes there is
// no conjoint exclusion: CTR is a stream cipher, so in-place operation is
// well-defined for the stub too. The stub receives the counter, the saved
// encrypted counter and the address of the `used` field; the stub consumes
// the keystream left over in `encryptedCounter` from position `used` and
// stores the updated position back through that address.
bool JeandleIntrinsicLowering::lower_counter_mode() {
  const char* const stub_name = "StubRoutines_counterMode_AESCrypt";
  JeandleRuntimeCalleeFn const callee_fn =
      &JeandleRuntimeRoutine::StubRoutines_counterMode_AESCrypt_callee;

  // implCrypt(byte[] src, int srcOfs, int len, byte[] dst, int dstOfs): int
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                         SigKind::ByteArray, SigKind::Int}, T_INT)) {
    return false;
  }

  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // embeddedCipher is declared by FeedbackCipher; counter, encryptedCounter
  // and used by CounterMode itself. AESCrypt may not be loaded yet when some
  // other SymmetricCipher reached this call site, in which case the guard
  // could not be closed and the intrinsic is declined.
  ciInstanceKlass* holder = _target->holder();
  ciField* embedded_field = find_instance_field(
      holder, "embeddedCipher", "Lcom/sun/crypto/provider/SymmetricCipher;");
  ciInstanceKlass* aes_klass =
      resolve_loaded_instance_klass("com/sun/crypto/provider/AESCrypt");
  if (embedded_field == nullptr || aes_klass == nullptr) {
    return false;
  }
  ciField* k_field = find_instance_field(aes_klass, "K", "[I");
  ciField* counter_field = find_instance_field(holder, "counter", "[B");
  ciField* encrypted_counter_field =
      find_instance_field(holder, "encryptedCounter", "[B");
  ciField* used_field = find_instance_field(holder, "used", "I");
  if (k_field == nullptr || counter_field == nullptr ||
      encrypted_counter_field == nullptr || used_field == nullptr) {
    return false;
  }

  // The fallback call needs the statically resolved holder; resolve it
  // before the operand stack is touched (the merge helper asserts it).
  if (_interp->_bytecodes.get_declared_method_holder() == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure.
  llvm::Value* receiver = _interp->_jvm->raw_peek(5).value();
  llvm::Value* src      = _interp->_jvm->raw_peek(4).value();
  llvm::Value* src_ofs  = _interp->_jvm->raw_peek(3).value();
  llvm::Value* len      = _interp->_jvm->raw_peek(2).value();
  llvm::Value* dst      = _interp->_jvm->raw_peek(1).value();
  llvm::Value* dst_ofs  = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(src);
  _interp->null_check(dst);

  // Commit: pop all operands; the values stay live as SSA across branches.
  _interp->_jvm->ipop();  // dst_ofs
  _interp->_jvm->apop();  // dst
  _interp->_jvm->ipop();  // len
  _interp->_jvm->ipop();  // src_ofs
  _interp->_jvm->apop();  // src
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;

  llvm::Value* src_start = array_data_pointer(src, T_BYTE, src_ofs);
  llvm::Value* dst_start = array_data_pointer(dst, T_BYTE, dst_ofs);

  llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(
      ctx, "ctr_stub", _interp->_llvm_func);
  llvm::BasicBlock* fallback_bb = llvm::BasicBlock::Create(
      ctx, "ctr_fallback", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
      ctx, "ctr_merge", _interp->_llvm_func);

  // Guard: the embedded cipher must be an AESCrypt at runtime. The
  // jeandle.instanceof JavaOp is null-safe, so a null embeddedCipher simply
  // takes the Java path like any other non-AES cipher. Like C2's predicates
  // the guard-miss (Java fallback) edge stays cold.
  llvm::Value* embedded = load_instance_object_field(receiver, embedded_field);
  llvm::CallInst* is_aes = _interp->call_java_op(
      "jeandle.instanceof", {klass_constant_pointer(aes_klass), embedded});
  llvm::Value* embedded_ok = builder.CreateICmpNE(
      is_aes, builder.getInt32(0), "ctr_embedded_is_aes");
  builder.CreateCondBr(embedded_ok, stub_bb, fallback_bb,
                       guard_miss_weights(ctx));

  // Stub fast path: the guard proved the embedded cipher is an AESCrypt, so
  // loading its key schedule and the mode state is safe. The stub updates
  // counter, encryptedCounter and used through the two array pointers and
  // the used field address.
  builder.SetInsertPoint(stub_bb);
  llvm::Value* k_array = load_instance_object_field(embedded, k_field);
  llvm::Value* k_start = array_element0_pointer(k_array, T_INT);
  llvm::Value* counter_array =
      load_instance_object_field(receiver, counter_field);
  llvm::Value* cnt_start = array_element0_pointer(counter_array, T_BYTE);
  llvm::Value* enc_counter_array =
      load_instance_object_field(receiver, encrypted_counter_field);
  llvm::Value* enc_counter_start =
      array_element0_pointer(enc_counter_array, T_BYTE);
  llvm::Value* used_addr = _interp->compute_instance_field_address(
      receiver, used_field->offset_in_bytes());
  llvm::Value* stub_len = builder.CreateZExtOrTrunc(
      len, native_word_type(ctx));
  llvm::CallBase* stub_call = emit_crypto_stub(callee_fn,
      {src_start, dst_start, k_start, cnt_start, stub_len,
       enc_counter_start, used_addr});
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* stub_tail_bb = builder.GetInsertBlock();

  // Guard misses run the original Java method.
  builder.SetInsertPoint(fallback_bb);
  llvm::Value* result = merge_with_java_fallback(
      {stub_call}, {stub_tail_bb}, merge_bb,
      {receiver, src, src_ofs, len, dst, dst_ofs}, /*has_receiver=*/true,
      "ctr_result");
  if (result == nullptr) {
    return true;
  }
  _interp->_jvm->ipush(result);
  return true;
}

// =============================================================================
// lower_galois_counter_mode — guarded combined AES-GCM intrinsic
// =============================================================================

// Mirrors C2's predicated inline_galoisCounterMode_AESCrypt: the static
// GaloisCounterMode.implGCMCrypt0 combines the GCTR encryption and the GHASH
// tag update in one stub call. The fast path guards on the gctr argument's
// embeddedCipher runtime type — the same null-safe check as the CTR/CBC
// modes — and feeds the AES key schedule, the GCTR counter and the GHASH
// state/subkey tables to the stub, which writes out, state and counter back.
// The call is static, so unlike the mode-method intrinsics every object
// argument is null-checked here.
bool JeandleIntrinsicLowering::lower_galois_counter_mode() {
  const char* const stub_name = "StubRoutines_galoisCounterMode_AESCrypt";
  JeandleRuntimeCalleeFn const callee_fn =
      &JeandleRuntimeRoutine::StubRoutines_galoisCounterMode_AESCrypt_callee;

  // implGCMCrypt0(byte[] in, int inOfs, int inLen, byte[] ct, int ctOfs,
  //               byte[] out, int outOfs, GCTR gctr, GHASH ghash): int
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int,
                         SigKind::Int, SigKind::ByteArray,
                         SigKind::Int, SigKind::ByteArray,
                         SigKind::Int, SigKind::Object,
                         SigKind::Object}, T_INT)) {
    return false;
  }

  // The x86 stub is generated only with AVX512 VAES; a missing entry closes
  // the intrinsic.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // embeddedCipher and counter live on GCTR's CounterMode superclass, the
  // GHASH state on the GHASH object itself. AESCrypt may not be loaded yet
  // when some other SymmetricCipher reached this call site, in which case the
  // guard could not be closed and the intrinsic is declined.
  ciInstanceKlass* gctr_klass =
      resolve_loaded_instance_klass("com/sun/crypto/provider/GCTR");
  ciInstanceKlass* ghash_klass =
      resolve_loaded_instance_klass("com/sun/crypto/provider/GHASH");
  ciInstanceKlass* aes_klass =
      resolve_loaded_instance_klass("com/sun/crypto/provider/AESCrypt");
  if (gctr_klass == nullptr || ghash_klass == nullptr || aes_klass == nullptr) {
    return false;
  }
  ciField* embedded_field = find_instance_field(
      gctr_klass, "embeddedCipher", "Lcom/sun/crypto/provider/SymmetricCipher;");
  ciField* counter_field = find_instance_field(gctr_klass, "counter", "[B");
  ciField* state_field = find_instance_field(ghash_klass, "state", "[J");
  ciField* subkey_field = find_instance_field(ghash_klass, "subkeyHtbl", "[J");
  ciField* k_field = find_instance_field(aes_klass, "K", "[I");
  if (embedded_field == nullptr || counter_field == nullptr ||
      state_field == nullptr || subkey_field == nullptr || k_field == nullptr) {
    return false;
  }

  // The fallback call needs the statically resolved holder; resolve it
  // before the operand stack is touched (the merge helper asserts it).
  if (_interp->_bytecodes.get_declared_method_holder() == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure. A static call has
  // no receiver null check from invoke(), so every object argument is
  // null-checked here; the guard below loads fields from gctr and ghash.
  llvm::Value* in      = _interp->_jvm->raw_peek(8).value();
  llvm::Value* in_ofs  = _interp->_jvm->raw_peek(7).value();
  llvm::Value* in_len  = _interp->_jvm->raw_peek(6).value();
  llvm::Value* ct      = _interp->_jvm->raw_peek(5).value();
  llvm::Value* ct_ofs  = _interp->_jvm->raw_peek(4).value();
  llvm::Value* out     = _interp->_jvm->raw_peek(3).value();
  llvm::Value* out_ofs = _interp->_jvm->raw_peek(2).value();
  llvm::Value* gctr    = _interp->_jvm->raw_peek(1).value();
  llvm::Value* ghash   = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(in);
  _interp->null_check(ct);
  _interp->null_check(out);
  _interp->null_check(gctr);
  _interp->null_check(ghash);

  // Commit: pop all operands; the values stay live as SSA across branches.
  _interp->_jvm->apop();  // ghash
  _interp->_jvm->apop();  // gctr
  _interp->_jvm->ipop();  // out_ofs
  _interp->_jvm->apop();  // out
  _interp->_jvm->ipop();  // ct_ofs
  _interp->_jvm->apop();  // ct
  _interp->_jvm->ipop();  // in_len
  _interp->_jvm->ipop();  // in_ofs
  _interp->_jvm->apop();  // in

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;

  llvm::Value* in_start = array_data_pointer(in, T_BYTE, in_ofs);
  llvm::Value* ct_start = array_data_pointer(ct, T_BYTE, ct_ofs);
  llvm::Value* out_start = array_data_pointer(out, T_BYTE, out_ofs);

  llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(
      ctx, "gcm_stub", _interp->_llvm_func);
  llvm::BasicBlock* fallback_bb = llvm::BasicBlock::Create(
      ctx, "gcm_fallback", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb = llvm::BasicBlock::Create(
      ctx, "gcm_merge", _interp->_llvm_func);

  // Guard: the gctr's embedded cipher must be an AESCrypt at runtime. The
  // jeandle.instanceof JavaOp is null-safe, so a null embeddedCipher simply
  // takes the Java path like any other non-AES cipher. Like C2's predicates
  // the guard-miss (Java fallback) edge stays cold.
  llvm::Value* embedded = load_instance_object_field(gctr, embedded_field);
  llvm::CallInst* is_aes = _interp->call_java_op(
      "jeandle.instanceof", {klass_constant_pointer(aes_klass), embedded});
  llvm::Value* embedded_ok = builder.CreateICmpNE(
      is_aes, builder.getInt32(0), "gcm_embedded_is_aes");
  builder.CreateCondBr(embedded_ok, stub_bb, fallback_bb,
                       guard_miss_weights(ctx));

  // Stub fast path: the guard proved the embedded cipher is an AESCrypt, so
  // loading its key schedule and the GCTR/GHASH state is safe. The stub
  // writes out, the GHASH state and the counter through these pointers.
  builder.SetInsertPoint(stub_bb);
  llvm::Value* k_array = load_instance_object_field(embedded, k_field);
  llvm::Value* k_start = array_element0_pointer(k_array, T_INT);
  llvm::Value* counter_array = load_instance_object_field(gctr, counter_field);
  llvm::Value* cnt_start = array_element0_pointer(counter_array, T_BYTE);
  llvm::Value* state_array = load_instance_object_field(ghash, state_field);
  llvm::Value* state_start = array_element0_pointer(state_array, T_LONG);
  llvm::Value* subkey_array = load_instance_object_field(ghash, subkey_field);
  llvm::Value* subkey_start = array_element0_pointer(subkey_array, T_LONG);
  llvm::Value* stub_len = builder.CreateZExtOrTrunc(
      in_len, native_word_type(ctx));
  llvm::CallBase* stub_call = emit_crypto_stub(callee_fn,
      {in_start, stub_len, ct_start, out_start, k_start,
       state_start, subkey_start, cnt_start});
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* stub_tail_bb = builder.GetInsertBlock();

  // Guard misses run the original Java method.
  builder.SetInsertPoint(fallback_bb);
  llvm::Value* result = merge_with_java_fallback(
      {stub_call}, {stub_tail_bb}, merge_bb,
      {in, in_ofs, in_len, ct, ct_ofs, out, out_ofs, gctr, ghash},
      /*has_receiver=*/false, "gcm_result");
  if (result == nullptr) {
    return true;
  }
  _interp->_jvm->ipush(result);
  return true;
}

// =============================================================================
// lower_ghash_process_blocks — GHASH multi-block intrinsic
// =============================================================================

// GHASH.processBlocks is package-private and only called on GHASH objects,
// so like C2's inline_ghash_processBlocks it bridges straight to the stub
// without a guard. The call is static, so the array arguments are
// null-checked here instead of by invoke().
bool JeandleIntrinsicLowering::lower_ghash_process_blocks() {
  const char* const stub_name = "StubRoutines_ghash_processBlocks";
  JeandleRuntimeCalleeFn const callee_fn =
      &JeandleRuntimeRoutine::StubRoutines_ghash_processBlocks_callee;

  // processBlocks(byte[] data, int inOfs, int blocks, long[] st, long[] subH)
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                         SigKind::LongArray, SigKind::LongArray}, T_VOID)) {
    return false;
  }

  // The ghash stub is generated only on platforms with carry-less multiply
  // support; never materialize a direct call when the entry is absent.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure. A static call has
  // no receiver null check from invoke().
  llvm::Value* data    = _interp->_jvm->raw_peek(4).value();
  llvm::Value* in_ofs  = _interp->_jvm->raw_peek(3).value();
  llvm::Value* blocks  = _interp->_jvm->raw_peek(2).value();
  llvm::Value* st      = _interp->_jvm->raw_peek(1).value();
  llvm::Value* sub_h   = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(data);
  _interp->null_check(st);
  _interp->null_check(sub_h);

  // Commit: pop all operands; the values stay live as SSA across the call.
  _interp->_jvm->apop();  // sub_h
  _interp->_jvm->apop();  // st
  _interp->_jvm->ipop();  // blocks
  _interp->_jvm->ipop();  // in_ofs
  _interp->_jvm->apop();  // data

  llvm::Value* data_start = array_data_pointer(data, T_BYTE, in_ofs);
  llvm::Value* state_start = array_element0_pointer(st, T_LONG);
  llvm::Value* subkey_start = array_element0_pointer(sub_h, T_LONG);

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* stub_blocks = builder.CreateZExtOrTrunc(
      blocks, native_word_type(*_interp->_context));
  emit_crypto_stub(callee_fn, {state_start, subkey_start, data_start, stub_blocks});
  return true;
}

// =============================================================================
// lower_chacha20_block — ChaCha20 block keystream intrinsic
// =============================================================================

// ChaCha20Cipher.implChaCha20Block is private and static, so like C2's
// inline_chacha20Block it bridges straight to the stub without a receiver
// guard; a static call has no receiver null check from invoke(), so both
// array arguments are null-checked here, and the Java caller (chaCha20Block)
// has already validated the state and keystream buffer sizes when the
// intrinsic callee is reached. The stub generates as many keystream blocks as
// its vector width allows (a multiple of the 64-byte ChaCha block) and
// returns the byte count; the Java caller iterates the keystream buffer by
// exactly that count, so the value is passed through verbatim.
bool JeandleIntrinsicLowering::lower_chacha20_block() {
  const char* const stub_name = "StubRoutines_chacha20Block";
  JeandleRuntimeCalleeFn const callee_fn =
      &JeandleRuntimeRoutine::StubRoutines_chacha20Block_callee;

  // implChaCha20Block(int[] initState, byte[] result): int
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig, {SigKind::IntArray, SigKind::ByteArray}, T_INT)) {
    return false;
  }

  // The stub is generated only on platforms with vector support; never
  // materialize a direct call when the entry is absent.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure. A static call has
  // no receiver null check from invoke().
  llvm::Value* state  = _interp->_jvm->raw_peek(1).value();
  llvm::Value* result = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(state);
  _interp->null_check(result);

  // Commit: pop all operands; the values stay live as SSA across the call.
  _interp->_jvm->apop();  // result
  _interp->_jvm->apop();  // state

  llvm::Value* state_start = array_element0_pointer(state, T_INT);
  llvm::Value* result_start = array_element0_pointer(result, T_BYTE);

  llvm::CallBase* keystream_len = emit_crypto_stub(callee_fn, {state_start, result_start});
  _interp->_jvm->ipush(keystream_len);
  return true;
}

// =============================================================================
// lower_poly1305_process_blocks — Poly1305 multi-block intrinsic
// =============================================================================

// Poly1305.processMultipleBlocks passes the accumulator and key limbs as
// explicit long[] arguments, so like C2's inline_poly1305_processBlocks it
// bridges straight to the stub without a receiver-type guard; the limb arrays
// alias the authenticator's a/r state and their bounds were validated by the
// sibling processMultipleBlocksCheck call. The receiver is null-checked by
// invoke(); the Java byte offset is folded into the input pointer, as the
// stub ABI takes no separate offset.
bool JeandleIntrinsicLowering::lower_poly1305_process_blocks() {
  const char* const stub_name = "StubRoutines_poly1305_processBlocks";
  JeandleRuntimeCalleeFn const callee_fn =
      &JeandleRuntimeRoutine::StubRoutines_poly1305_processBlocks_callee;

  // processMultipleBlocks(byte[] input, int offset, int length,
  //                       long[] aLimbs, long[] rLimbs)
  ciSignature* sig = _target->signature();
  if (!expect_signature(sig,
                        {SigKind::ByteArray, SigKind::Int, SigKind::Int,
                         SigKind::LongArray, SigKind::LongArray}, T_VOID)) {
    return false;
  }

  // The poly stub vector loop needs AVX512 IFMA + BW/VL, and the VM turns
  // UsePoly1305Intrinsics off without them; never materialize a direct call
  // when the entry is absent.
  if (JeandleRuntimeRoutine::find_routine_entry(stub_name) == nullptr) {
    return false;
  }

  // Peek (not pop) until every fallible step has succeeded, preserving the
  // operand stack for the normal invoke path on failure. The receiver below
  // input is null-checked by invoke().
  llvm::Value* input    = _interp->_jvm->raw_peek(4).value();
  llvm::Value* offset   = _interp->_jvm->raw_peek(3).value();
  llvm::Value* length   = _interp->_jvm->raw_peek(2).value();
  llvm::Value* a_limbs  = _interp->_jvm->raw_peek(1).value();
  llvm::Value* r_limbs  = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(input);
  _interp->null_check(a_limbs);
  _interp->null_check(r_limbs);

  // Commit: pop all operands; the values stay live as SSA across the call.
  _interp->_jvm->apop();  // r_limbs
  _interp->_jvm->apop();  // a_limbs
  _interp->_jvm->ipop();  // length
  _interp->_jvm->ipop();  // offset
  _interp->_jvm->apop();  // input
  _interp->_jvm->apop();  // receiver (null-checked by invoke())

  llvm::Value* input_start = array_data_pointer(input, T_BYTE, offset);
  llvm::Value* acc_start = array_element0_pointer(a_limbs, T_LONG);
  llvm::Value* r_start = array_element0_pointer(r_limbs, T_LONG);

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* stub_len = builder.CreateZExtOrTrunc(
      length, native_word_type(*_interp->_context));
  emit_crypto_stub(callee_fn, {input_start, stub_len, acc_start, r_start});
  return true;
}

// =============================================================================
// lower_java_op — JavaOp-based intrinsic
// =============================================================================

bool JeandleIntrinsicLowering::lower_java_op(const char* java_op_name,
                                              const CallSiteAttributeMetadata& attrs) {
  llvm::Function* java_op = _interp->_module.getFunction(java_op_name);
  assert(java_op != nullptr, "invalid JavaOp");

  // Pop args from the JVM stack in reverse order (shape from signature)
  ciSignature* sig = _target->signature();
  const bool has_receiver = !_target->is_static();
  const int sig_count = sig->count();
  const int arg_count = sig_count + (has_receiver ? 1 : 0);

  llvm::SmallVector<llvm::Value*, 4> args;
  llvm::SmallVector<BasicType, 4> arg_types;
  args.resize(arg_count);
  arg_types.resize(arg_count);
  for (int i = 0; i < arg_count; ++i) {
    arg_types[i] = (has_receiver && i == 0)
        ? T_OBJECT
        : JeandleType::actual2computational(sig->type_at(i - (has_receiver ? 1 : 0))->basic_type());
  }
  for (int i = arg_count - 1; i >= 0; --i) {
    args[i] = _interp->_jvm->pop(arg_types[i]);
  }

  llvm::CallBase* site = emit_callsite(java_op, llvm::CallingConv::Hotspot_JIT, args, attrs);

  const BasicType result_type =
      JeandleType::actual2computational(sig->return_type()->basic_type());
  if (result_type != T_VOID) {
    _interp->_jvm->push(result_type, site);
  }
  return true;
}

// =============================================================================
// Per-intrinsic handlers
// =============================================================================

bool JeandleIntrinsicLowering::lower_object_notify(vmIntrinsics::ID id) {
  const bool notify_all = id == vmIntrinsics::_notifyAll;
  assert(notify_all || id == vmIntrinsics::_notify, "unexpected intrinsic");

  llvm::Module& module = _interp->_module;
  llvm::Value* receiver = _interp->_jvm->peek_value(0).value();
  llvm::Value* current_thread = _interp->call_java_op("jeandle.current_thread", {});
  _interp->_jvm->apop();
  static constexpr CallSiteAttributeMetadata attrs = {
      CTRL_NEEDS_EXCEPTION_EDGE, MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
  llvm::FunctionCallee callee = notify_all
      ? JeandleRuntimeRoutine::monitor_notify_all_callee(module)
      : JeandleRuntimeRoutine::monitor_notify_callee(module);
  emit_callsite(callee, llvm::CallingConv::Hotspot_JIT,
                {receiver, current_thread}, attrs);
  return true;
}

bool JeandleIntrinsicLowering::lower_object_size() {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* object = _interp->_jvm->peek_value(0).value();
  _interp->null_check(object);
  _interp->_jvm->apop();
  _interp->_jvm->lpop(); // Native agent identifier.
  _interp->_jvm->apop(); // Instrumentation receiver.

  llvm::Value* klass = _interp->load_object_klass(object);
  llvm::Value* layout = _interp->call_java_op("jeandle.layout_helper", {klass});
  llvm::BasicBlock* array = llvm::BasicBlock::Create(*_interp->_context, "object_size.array", _interp->_llvm_func);
  llvm::BasicBlock* instance = llvm::BasicBlock::Create(*_interp->_context, "object_size.instance", _interp->_llvm_func);
  llvm::BasicBlock* regular = llvm::BasicBlock::Create(*_interp->_context, "object_size.regular", _interp->_llvm_func);
  llvm::BasicBlock* mirror = llvm::BasicBlock::Create(*_interp->_context, "object_size.mirror", _interp->_llvm_func);
  llvm::BasicBlock* merge = llvm::BasicBlock::Create(*_interp->_context, "object_size.merge", _interp->_llvm_func);
  builder.CreateCondBr(builder.CreateICmpSLT(layout, builder.getInt32(0)), array, instance);

  builder.SetInsertPoint(instance);
  llvm::Value* mirror_klass = builder.CreateIntToPtr(
      builder.getInt64(reinterpret_cast<uintptr_t>(vmClasses::Class_klass())), builder.getPtrTy());
  builder.CreateCondBr(builder.CreateICmpEQ(klass, mirror_klass), mirror, regular);

  builder.SetInsertPoint(regular);
  llvm::Value* instance_size = builder.CreateZExt(
      builder.CreateAnd(layout, builder.getInt32(~Klass::_lh_instance_slow_path_bit)), builder.getInt64Ty());
  builder.CreateBr(merge);

  builder.SetInsertPoint(mirror);
  // Class mirrors include the represented class's static fields, so their
  // per-object size in heap words takes precedence over the fixed layout.
  llvm::Value* mirror_size_address = builder.CreateInBoundsGEP(
      builder.getInt8Ty(), object, builder.getInt32(java_lang_Class::oop_size_offset()));
  llvm::LoadInst* mirror_words = builder.CreateLoad(builder.getInt32Ty(), mirror_size_address);
  mirror_words->setAtomic(llvm::AtomicOrdering::Unordered);
  mirror_words->setAlignment(llvm::Align(BytesPerInt));
  llvm::Value* mirror_size = builder.CreateMul(
      builder.CreateZExt(mirror_words, builder.getInt64Ty()), builder.getInt64(HeapWordSize));
  builder.CreateBr(merge);

  builder.SetInsertPoint(array);
  llvm::Value* length = _interp->call_java_op("jeandle.arraylength", {object});
  llvm::Value* header = builder.CreateAnd(
      builder.CreateLShr(layout, Klass::_lh_header_size_shift), Klass::_lh_header_size_mask);
  llvm::Value* shift = builder.CreateAnd(layout, Klass::_lh_log2_element_size_mask);
  // Array sizes can exceed signed i32 even though their lengths cannot.
  llvm::Value* body = builder.CreateShl(builder.CreateZExt(length, builder.getInt64Ty()),
                                        builder.CreateZExt(shift, builder.getInt64Ty()));
  llvm::Value* size = builder.CreateAdd(builder.CreateZExt(header, builder.getInt64Ty()), body);
  const uint64_t mask = MinObjAlignmentInBytes - 1;
  llvm::Value* array_size = builder.CreateAnd(builder.CreateAdd(size, builder.getInt64(mask)), builder.getInt64(~mask));
  builder.CreateBr(merge);

  builder.SetInsertPoint(merge);
  _interp->_block->set_tail_llvm_block(merge);
  llvm::PHINode* result = builder.CreatePHI(builder.getInt64Ty(), 3, "object_size");
  result->addIncoming(instance_size, regular);
  result->addIncoming(mirror_size, mirror);
  result->addIncoming(array_size, array);
  _interp->_jvm->lpush(result);
  return true;
}

#if INCLUDE_JVMTI
bool JeandleIntrinsicLowering::lower_jvmti_notify(vmIntrinsics::ID id) {
  const bool is_start = id == vmIntrinsics::_notifyJvmtiVThreadStart;
  const bool is_end = id == vmIntrinsics::_notifyJvmtiVThreadEnd;
  const bool is_hide = id == vmIntrinsics::_notifyJvmtiVThreadHideFrames;
  const bool has_hide_argument = !is_start && !is_end;
  JeandleRuntimeCalleeFn routine = nullptr;
  switch (id) {
    case vmIntrinsics::_notifyJvmtiVThreadStart:
      routine = JeandleRuntimeRoutine::notify_jvmti_vthread_start_callee; break;
    case vmIntrinsics::_notifyJvmtiVThreadEnd:
      routine = JeandleRuntimeRoutine::notify_jvmti_vthread_end_callee; break;
    case vmIntrinsics::_notifyJvmtiVThreadMount:
      routine = JeandleRuntimeRoutine::notify_jvmti_vthread_mount_callee; break;
    case vmIntrinsics::_notifyJvmtiVThreadUnmount:
      routine = JeandleRuntimeRoutine::notify_jvmti_vthread_unmount_callee; break;
    case vmIntrinsics::_notifyJvmtiVThreadHideFrames:
      break;
    default: ShouldNotReachHere(); return false;
  }

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* hide = has_hide_argument
      ? builder.CreateTrunc(_interp->_jvm->ipop(), builder.getInt8Ty())
      : builder.getInt8(is_end ? 1 : 0);
  llvm::Value* vthread = _interp->_jvm->apop();
  if (!DoJVMTIVirtualThreadTransitions) {
    return true;
  }
  llvm::Value* thread = _interp->call_java_op("jeandle.current_thread", {});
  auto store_bit = [&](llvm::Value* base, int offset) {
    llvm::Value* address = builder.CreateInBoundsGEP(builder.getInt8Ty(), base, builder.getInt32(offset));
    llvm::StoreInst* store = builder.CreateStore(hide, address);
    store->setAtomic(llvm::AtomicOrdering::Unordered);
    store->setAlignment(llvm::Align(1));
  };
  if (is_hide) {
    store_bit(thread, in_bytes(JavaThread::is_in_tmp_VTMS_transition_offset()));
    return true;
  }

  // Agent attachment may change this flag after the method was compiled.
  llvm::Value* enabled_address = builder.CreateIntToPtr(
      builder.getInt64(reinterpret_cast<uintptr_t>(&JvmtiVTMSTransitionDisabler::_VTMS_notify_jvmti_events)),
      builder.getPtrTy());
  llvm::LoadInst* enabled = builder.CreateLoad(builder.getInt8Ty(), enabled_address);
  enabled->setAtomic(llvm::AtomicOrdering::Unordered);
  enabled->setAlignment(llvm::Align(1));
  llvm::BasicBlock* fast = llvm::BasicBlock::Create(*_interp->_context, "jvmti.no_events", _interp->_llvm_func);
  llvm::BasicBlock* slow = llvm::BasicBlock::Create(*_interp->_context, "jvmti.notify", _interp->_llvm_func);
  llvm::BasicBlock* merge = llvm::BasicBlock::Create(*_interp->_context, "jvmti.merge", _interp->_llvm_func);
  builder.CreateCondBr(builder.CreateICmpEQ(enabled, builder.getInt8(0)), fast, slow);

  builder.SetInsertPoint(fast);
  store_bit(thread, in_bytes(JavaThread::is_in_VTMS_transition_offset()));
  store_bit(vthread, java_lang_Thread::is_in_VTMS_transition_offset());
  builder.CreateBr(merge);

  builder.SetInsertPoint(slow);
  static constexpr CallSiteAttributeMetadata attrs = {
      CTRL_NEEDS_EXCEPTION_EDGE, MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
  emit_callsite(routine(_interp->_module), llvm::CallingConv::Hotspot_JIT, {vthread, hide, thread}, attrs);
  builder.CreateBr(merge);

  builder.SetInsertPoint(merge);
  _interp->_block->set_tail_llvm_block(merge);
  return true;
}
#endif

llvm::Value* JeandleIntrinsicLowering::klass_value_for_mirror(
    llvm::Value* mirror) const {
  return _interp->call_java_op("jeandle.load_mirror_klass", {mirror});
}

bool JeandleIntrinsicLowering::lower_class_cast() {
  // A frequently failing cast must use the ordinary Java exception path.
  if (_interp->too_many_traps(_interp->_method,
                              _interp->_bytecodes.cur_bci(),
                              Deoptimization::Reason_intrinsic)) {
    return false;
  }

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* object = _interp->_jvm->raw_peek(0).value();
  llvm::Value* mirror = _interp->_jvm->raw_peek(1).value();
  llvm::PointerType* klass_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* is_null = builder.CreateICmpEQ(
      object, llvm::ConstantPointerNull::get(
                  llvm::cast<llvm::PointerType>(object->getType())),
      "class.cast.is_null");

  llvm::BasicBlock* check =
      llvm::BasicBlock::Create(ctx, "class_cast_check", _interp->_llvm_func);
  llvm::BasicBlock* pass =
      llvm::BasicBlock::Create(ctx, "class_cast_pass", _interp->_llvm_func);
  llvm::BasicBlock* fail =
      llvm::BasicBlock::Create(ctx, "class_cast_fail", _interp->_llvm_func);
  llvm::BasicBlock* non_null =
      llvm::BasicBlock::Create(ctx, "class_cast_non_null", _interp->_llvm_func);
  builder.CreateCondBr(is_null, pass, non_null);

  builder.SetInsertPoint(non_null);
  llvm::Value* klass = klass_value_for_mirror(mirror);
  llvm::Value* is_primitive = builder.CreateICmpEQ(
      klass, llvm::ConstantPointerNull::get(klass_ty), "class.cast.is_primitive");
  builder.CreateCondBr(is_primitive, fail, check);

  builder.SetInsertPoint(check);
  llvm::Value* ok =
      _interp->call_java_op("jeandle.check_instanceof", {klass, object});
  builder.CreateCondBr(ok, pass, fail);

  _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                         Deoptimization::Action_maybe_recompile, fail);
  builder.SetInsertPoint(pass);
  _interp->_block->set_tail_llvm_block(pass);
  _interp->_jvm->apop();
  _interp->_jvm->apop();
  _interp->_jvm->push(T_OBJECT, object);
  return true;
}

bool JeandleIntrinsicLowering::lower_class_is_assignable_from() {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* sub_mirror = _interp->_jvm->raw_peek(0).value();
  llvm::Value* super_mirror = _interp->_jvm->raw_peek(1).value();
  // The call entry checks the receiver; the Class argument also needs a check.
  _interp->null_check(sub_mirror);

  // Identity fast path: equal mirrors denote the same primitive or reference
  // type, which is always assignable to itself. Testing the mirrors first
  // keeps both Klass loads and the subtype ladder off this path, like Graal's
  // isAssignableFrom snippet. Every remaining primitive case is between
  // distinct mirrors and therefore answers false.
  //
  // Emitted only when both mirrors are dynamic values. A compile-time
  // constant mirror (a load of an oop-handle global) already folds its
  // primitive test through constant propagation, and the subtype ladder's
  // self-compare covers the identity case, so an extra compare-and-branch
  // in front would only add cost to the far more common miss path.
  auto is_constant_mirror = [](llvm::Value* mirror) {
    auto* load = llvm::dyn_cast<llvm::LoadInst>(mirror);
    return load != nullptr &&
           llvm::isa_and_nonnull<llvm::GlobalVariable>(
               load->getPointerOperand()->stripPointerCasts());
  };
  // A getClass-origin operand keeps the plain shape: the mirror it would
  // materialize for the comparison is exactly what the load_mirror_klass
  // round-trip rewrite removes on the Klass path.
  auto is_get_class_origin = [](llvm::Value* mirror) {
    auto* call = llvm::dyn_cast<llvm::CallInst>(mirror);
    return call != nullptr && call->getCalledFunction() != nullptr &&
           call->getCalledFunction()->getName() == "jeandle.get_class";
  };
  const bool emit_identity_fast_path =
      !is_constant_mirror(super_mirror) && !is_constant_mirror(sub_mirror) &&
      !is_get_class_origin(super_mirror) && !is_get_class_origin(sub_mirror);

  // The mirror comparison serves two roles: the identity fast-path branch,
  // and the answer for identical primitive mirrors ({P,P} same mirror is the
  // only primitive case that returns true). The gated shape keeps it as a
  // value feeding the merge from the primitive path, as the original lowering.
  llvm::Value* same_mirror = builder.CreateICmpEQ(
      super_mirror, sub_mirror, "class.assignable.same_mirror");

  llvm::BasicBlock* identity = builder.GetInsertBlock();
  llvm::BasicBlock* primitive =
      llvm::BasicBlock::Create(ctx, "class_assignable_primitive", _interp->_llvm_func);
  llvm::BasicBlock* reference =
      llvm::BasicBlock::Create(ctx, "class_assignable_reference", _interp->_llvm_func);
  llvm::BasicBlock* merge =
      llvm::BasicBlock::Create(ctx, "class_assignable_merge", _interp->_llvm_func);
  if (emit_identity_fast_path) {
    builder.CreateCondBr(same_mirror, merge, primitive);
  } else {
    builder.CreateBr(primitive);
  }

  builder.SetInsertPoint(primitive);
  llvm::PointerType* klass_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Constant* null_klass = llvm::ConstantPointerNull::get(klass_ty);
  llvm::Value* super_klass =
      klass_value_for_mirror(super_mirror);
  llvm::Value* sub_klass =
      klass_value_for_mirror(sub_mirror);
  llvm::Value* super_primitive = builder.CreateICmpEQ(
      super_klass, null_klass,
      "class.assignable.super_primitive");
  llvm::Value* sub_primitive = builder.CreateICmpEQ(
      sub_klass, null_klass,
      "class.assignable.sub_primitive");
  llvm::Value* any_primitive = builder.CreateOr(
      super_primitive, sub_primitive, "class.assignable.any_primitive");
  // Built here so the merge phi's incoming value is defined before this
  // block's terminator, as the phi dominance rule requires.
  llvm::Value* same_mirror_result =
      builder.CreateZExt(same_mirror, builder.getInt32Ty());
  builder.CreateCondBr(any_primitive, merge, reference);

  builder.SetInsertPoint(reference);
  llvm::Value* subtype = _interp->call_java_op(
      "jeandle.check_klass_subtype", {sub_klass, super_klass});
  llvm::Value* subtype_result =
      builder.CreateZExt(subtype, builder.getInt32Ty());
  builder.CreateBr(merge);
  llvm::BasicBlock* reference_end = builder.GetInsertBlock();

  builder.SetInsertPoint(merge);
  _interp->_block->set_tail_llvm_block(merge);
  llvm::PHINode* result = builder.CreatePHI(builder.getInt32Ty(),
                                             emit_identity_fast_path ? 3 : 2,
                                             "class.assignable.result");
  if (emit_identity_fast_path) {
    result->addIncoming(builder.getInt32(1), identity);
    result->addIncoming(builder.getInt32(0), primitive);
  } else {
    result->addIncoming(same_mirror_result, primitive);
  }
  result->addIncoming(subtype_result, reference_end);
  _interp->_jvm->apop();
  _interp->_jvm->apop();
  _interp->_jvm->ipush(result);
  return true;
}

// Class mirrors for primitive types (including void.class) have a null
// java_lang_Class::_klass field. Reference and array mirrors point to their
// Klass metadata.
bool JeandleIntrinsicLowering::lower_class_boolean_query(vmIntrinsics::ID id) {
  llvm::Value* mirror = _interp->_jvm->raw_peek(0).value();
  const char* operation = nullptr;
  switch (id) {
    case vmIntrinsics::_isArray:
      operation = "jeandle.class_is_array";
      break;
    case vmIntrinsics::_isPrimitive:
      operation = "jeandle.class_is_primitive";
      break;
    case vmIntrinsics::_isInterface:
      operation = "jeandle.class_is_interface";
      break;
    case vmIntrinsics::_isHidden:
      operation = "jeandle.class_is_hidden";
      break;
    default:
      ShouldNotReachHere();
  }
  _interp->_jvm->apop();
  _interp->_jvm->ipush(_interp->call_java_op(operation, {mirror}));
  return true;
}

// Class.getModifiers() and Reflection.getClassAccessFlags(Class) both return
// an i32 flag word.  They share the primitive-mirror default and differ only
// in the Klass field they expose.  The Reflection method is static, so it must
// explicitly null-check its Class argument before directly loading from the
// nonnull mirror.
bool JeandleIntrinsicLowering::lower_class_flags_query(vmIntrinsics::ID id) {
  assert(id == vmIntrinsics::_getModifiers ||
         id == vmIntrinsics::_getClassAccessFlags,
         "unexpected Class flags intrinsic");

  llvm::Value* mirror = _interp->_jvm->raw_peek(0).value();

  if (id == vmIntrinsics::_getClassAccessFlags) {
    assert(_target->is_static(), "Reflection.getClassAccessFlags must be static");
    _interp->null_check(mirror);
  } else {
    assert(!_target->is_static(), "Class.getModifiers must be an instance method");
  }

  const char* operation = id == vmIntrinsics::_getModifiers
      ? "jeandle.class_get_modifiers"
      : "jeandle.class_get_access_flags";
  _interp->_jvm->apop();
  _interp->_jvm->ipush(_interp->call_java_op(operation, {mirror}));
  return true;
}

// Class.isInstance(Object) has a two-oop operand stack and a dynamic subtype
// check. Its slow path may update Klass::_secondary_super_cache, but the
// complete check is a GC leaf and cannot deopt or throw.
bool JeandleIntrinsicLowering::lower_class_is_instance() {
  assert(_target->intrinsic_id() == vmIntrinsics::_isInstance,
         "unexpected Class.isInstance intrinsic");

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;

  // Physical JVM slot map, top to bottom:
  //   raw depth 0: Object argument
  //   raw depth 1: java.lang.Class receiver
  llvm::Value* object = _interp->_jvm->raw_peek(0).value();
  llvm::Value* mirror = _interp->_jvm->raw_peek(1).value();
  llvm::Value* klass = klass_value_for_mirror(mirror);
  klass->setName("class.is_instance.klass");

  llvm::PointerType* c_heap_ptr_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);
  llvm::Value* is_primitive = builder.CreateICmpEQ(
      klass, llvm::ConstantPointerNull::get(c_heap_ptr_ty),
      "class.is_instance.is_primitive");

  llvm::BasicBlock* primitive_bb = builder.GetInsertBlock();
  llvm::BasicBlock* instance_bb =
      llvm::BasicBlock::Create(ctx, "class_is_instance_non_primitive", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb =
      llvm::BasicBlock::Create(ctx, "class_is_instance_merge", _interp->_llvm_func);
  builder.CreateCondBr(is_primitive, merge_bb, instance_bb);

  builder.SetInsertPoint(instance_bb);
  llvm::Value* instance_result =
      _interp->call_java_op("jeandle.instanceof", {klass, object});
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* instance_end_bb = builder.GetInsertBlock();

  builder.SetInsertPoint(merge_bb);
  _interp->_block->set_tail_llvm_block(merge_bb);
  llvm::PHINode* result =
      builder.CreatePHI(builder.getInt32Ty(), 2, "class.is_instance.result");
  result->addIncoming(builder.getInt32(0), primitive_bb);
  result->addIncoming(instance_result, instance_end_bb);

  _interp->_jvm->apop(); // object
  _interp->_jvm->apop(); // Class receiver
  _interp->_jvm->ipush(result);
  return true;
}

bool JeandleIntrinsicLowering::lower_class_get_superclass() {
  llvm::Value* mirror = _interp->_jvm->apop();
  _interp->_jvm->apush(_interp->call_java_op("jeandle.class_get_superclass", {mirror}));
  return true;
}

// ---- lower_llvm_bitcast ----
bool JeandleIntrinsicLowering::lower_llvm_bitcast() {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  ciSignature* sig = _target->signature();
  BasicType src_type = sig->type_at(0)->basic_type();
  BasicType dst_type = sig->return_type()->basic_type();

  llvm::Value* src = _interp->_jvm->pop(src_type);
  llvm::Value* cast = builder.CreateBitCast(src, JeandleType::java2llvm(dst_type, ctx));
  _interp->_jvm->push(dst_type, cast);
  return true;
}

// ---- lower_fp_to_bits_canonical ----
// Float.floatToIntBits(float) / Double.doubleToLongBits(double): like the raw
// bitcast variants, but NaN inputs are canonicalized to the single NaN bit
// pattern Java specifies, instead of preserving whatever NaN payload/sign the
// input happened to carry. Mirrors C2's LibraryCallKit::inline_fp_conversions:
// arg != arg (unordered compare) is true only for NaN; select between the
// canonical NaN constant and the plain bitcast result.
bool JeandleIntrinsicLowering::lower_fp_to_bits_canonical(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_double = (id == vmIntrinsics::_doubleToLongBits);

  if (is_double) {
    llvm::Value* arg = _interp->_jvm->dpop();
    llvm::Value* is_nan = builder.CreateFCmpUNE(arg, arg);
    llvm::Value* bits = builder.CreateBitCast(arg, builder.getInt64Ty());
    llvm::Value* canonical_nan = builder.getInt64(0x7ff8000000000000ULL);
    _interp->_jvm->lpush(builder.CreateSelect(is_nan, canonical_nan, bits));
  } else {
    llvm::Value* arg = _interp->_jvm->fpop();
    llvm::Value* is_nan = builder.CreateFCmpUNE(arg, arg);
    llvm::Value* bits = builder.CreateBitCast(arg, builder.getInt32Ty());
    llvm::Value* canonical_nan = builder.getInt32(0x7fc00000);
    _interp->_jvm->ipush(builder.CreateSelect(is_nan, canonical_nan, bits));
  }
  return true;
}

// ---- lower_float16_convert ----
// Float.floatToFloat16(float) / Float.float16ToFloat(short): float16 values
// are carried as the raw bit pattern in a Java short, never as a distinct
// value type, so the non-NaN path is a real narrowing/widening fp convert
// (fptrunc/fpext through LLVM's `half` type) plus a bitcast to move between
// `half` and the integer bits -- not a plain bitcast like the 32/64-bit
// variants above.
//
// NaN results must not come from fptrunc/fpext. On machines where
// VM_Version::supports_float16() holds (the only ones where these
// intrinsics fire, mirroring the interpreter/C1/C2 gating), the template
// interpreter entries execute the hardware conversion (x86 vcvtph2ps/
// vcvtps2ph), which quiets signaling NaNs while preserving the payload.
// LLVM, however, treats NaN payloads as unspecified: InstCombine folds
// `fptrunc(fpext x)` to `x`, so a compiled
// floatToFloat16(float16ToFloat(x)) round trip returns sNaN bit patterns
// unchanged where the interpreter quiets them.
// compiler/intrinsics/float16/Binary16ConversionNaN.java compares exactly
// that round trip bit-for-bit against interpreter results for every 16-bit
// NaN pattern, so the compiled NaN behavior has to be pinned down: NaNs
// take an explicit integer-arithmetic path implementing the same
// quiet-and-preserve-payload semantics as the hardware conversion:
//   float16ToFloat: f32 = (sign16 << 16) | 0x7f800000 | ((sig10|0x200)<<13)
//   floatToFloat16: f16 = sign16 | 0x7e00 | ((f32bits >> 13) & 0x1ff)
// Encoding this in integer ops (selected on isNaN) makes it bit-exact by
// construction on every target -- LLVM cannot legally alter it, the fp
// convert only feeds the non-NaN result, and folding fptrunc(fpext x) is
// value-exact for non-NaN halves. The common case stays a single hardware
// conversion instruction plus a compare/select.
//
// Java short is a computational-int type on the JVM stack (like the
// reverseBytes_s/_c narrow variants above), so the i16 bit pattern is
// sign-extended to i32 on push, and truncated back from the popped i32 on the
// way in.
bool JeandleIntrinsicLowering::lower_float16_convert(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool to_f16 = (id == vmIntrinsics::_floatToFloat16);

  if (to_f16) {
    llvm::Value* arg = _interp->_jvm->fpop();
    // Non-NaN path: IEEE-754 narrowing conversion.
    llvm::Value* half = builder.CreateFPTrunc(arg, builder.getHalfTy());
    llvm::Value* conv_bits = builder.CreateBitCast(half, builder.getInt16Ty());
    // NaN path: quiet and preserve the top payload bits, matching the
    // hardware conversion the interpreter entry executes.
    llvm::Value* bits = builder.CreateBitCast(arg, builder.getInt32Ty());
    llvm::Value* nan16 = builder.CreateLShr(
        builder.CreateAnd(bits, 0x80000000), 16);
    nan16 = builder.CreateOr(nan16, 0x7e00);
    nan16 = builder.CreateOr(nan16,
        builder.CreateAnd(builder.CreateLShr(bits, 13), 0x1ff));
    llvm::Value* is_nan = builder.CreateFCmpUNO(arg, arg);
    llvm::Value* res = builder.CreateSelect(
        is_nan, builder.CreateTrunc(nan16, builder.getInt16Ty()), conv_bits);
    _interp->_jvm->ipush(builder.CreateSExt(res, builder.getInt32Ty()));
  } else {
    llvm::Value* arg = _interp->_jvm->ipop();
    llvm::Value* bits = builder.CreateTrunc(arg, builder.getInt16Ty());
    // Non-NaN path: IEEE-754 widening conversion (value-exact).
    llvm::Value* half = builder.CreateBitCast(bits, builder.getHalfTy());
    llvm::Value* conv = builder.CreateFPExt(half, builder.getFloatTy());
    // NaN path: quiet and preserve the payload, matching the hardware
    // conversion the interpreter entry executes.
    llvm::Value* w = builder.CreateZExt(bits, builder.getInt32Ty());
    llvm::Value* nan32 = builder.CreateShl(builder.CreateAnd(w, 0x8000), 16);
    nan32 = builder.CreateOr(nan32, 0x7f800000);
    nan32 = builder.CreateOr(nan32,
        builder.CreateShl(builder.CreateOr(builder.CreateAnd(w, 0x03ff),
                                           0x200), 13));
    llvm::Value* nan_f = builder.CreateBitCast(nan32, builder.getFloatTy());
    // NaN <=> all-ones exponent and nonzero significand.
    llvm::Value* is_nan = builder.CreateICmpUGT(
        builder.CreateAnd(w, 0x7fff), builder.getInt32(0x7c00));
    _interp->_jvm->fpush(builder.CreateSelect(is_nan, nan_f, conv));
  }
  return true;
}

// ---- lower_llvm_fence ----
bool JeandleIntrinsicLowering::lower_llvm_fence(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  using llvm::jeandle::MemoryBarrierKind;
  MemoryBarrierKind kind;
  switch (id) {
    case vmIntrinsics::_loadFence:  kind = MemoryBarrierKind::Acquire; break;
    case vmIntrinsics::_storeFence: kind = MemoryBarrierKind::Release; break;
    case vmIntrinsics::_storeStoreFence: kind = MemoryBarrierKind::StoreStore; break;
    case vmIntrinsics::_fullFence:  kind = MemoryBarrierKind::Full; break;
    default:
      ShouldNotReachHere();
      return false;
  }
  _interp->_jvm->apop(); // Unsafe receiver
  llvm::jeandle::createMemoryBarrier(builder, kind);
  return true;
}

// ---- lower_preconditions_check_index ----
bool JeandleIntrinsicLowering::lower_preconditions_check_index(BasicType bt) {

  if (_interp->too_many_traps(Deoptimization::Reason_intrinsic) ||
      _interp->too_many_traps(Deoptimization::Reason_range_check)) {
    return false;
  }

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;
  int cur_bci = _interp->_bytecodes.cur_bci();
  bool is_long = bt == T_LONG;

  // Peek logical values so the operand stack stays intact for the deopt bundle
  // captured by uncommon_trap; the real pops are deferred to the pass path.
  llvm::Value* exception_factory = _interp->_jvm->peek_value(0).value();
  llvm::Value* length            = _interp->_jvm->peek_value(1).value();
  llvm::Value* index             = _interp->_jvm->peek_value(2).value();
  (void)exception_factory;

  llvm::Type* integer_ty = is_long ? llvm::Type::getInt64Ty(ctx)
                                   : llvm::Type::getInt32Ty(ctx);
  llvm::Value* zero = llvm::ConstantInt::get(integer_ty, 0);

  llvm::BasicBlock* pass = llvm::BasicBlock::Create(ctx,
      "bci_" + std::to_string(cur_bci) + "_checkIndex_pass", _interp->_llvm_func);
  llvm::BasicBlock* mid  = llvm::BasicBlock::Create(ctx,
      "bci_" + std::to_string(cur_bci) + "_checkIndex_mid", _interp->_llvm_func);
  llvm::BasicBlock* fail_pre = llvm::BasicBlock::Create(ctx,
      "bci_" + std::to_string(cur_bci) + "_checkIndex_fail_pre", _interp->_llvm_func);
  llvm::BasicBlock* fail_range = llvm::BasicBlock::Create(ctx,
      "bci_" + std::to_string(cur_bci) + "_checkIndex_fail_range", _interp->_llvm_func);

  llvm::Value* len_neg = builder.CreateICmp(llvm::CmpInst::ICMP_SLT, length, zero,
                                            "checkIndex.len_neg");
  builder.CreateCondBr(len_neg, fail_pre, mid);

  builder.SetInsertPoint(mid);
  llvm::Value* idx_oob = builder.CreateICmp(llvm::CmpInst::ICMP_UGE, index, length,
                                            "checkIndex.idx_oob");
  builder.CreateCondBr(idx_oob, fail_range, pass);

  _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                         Deoptimization::Action_make_not_entrant, fail_pre);
  _interp->uncommon_trap(Deoptimization::Reason_range_check,
                         Deoptimization::Action_make_not_entrant, fail_range);

  builder.SetInsertPoint(pass);
  _interp->_block->set_tail_llvm_block(pass);
  _interp->_jvm->apop(); // exception_factory
  if (is_long) {
    _interp->_jvm->lpop(); // length
    _interp->_jvm->lpop(); // index
  } else {
    _interp->_jvm->ipop(); // length
    _interp->_jvm->ipop(); // index
  }

  if (is_long) {
    _interp->_jvm->lpush(index);
  } else {
    _interp->_jvm->ipush(index);
  }
  return true;
}

// ---- lower_compare_unsigned (moved from try_lower_intrinsic) ----
bool JeandleIntrinsicLowering::lower_compare_unsigned(vmIntrinsics::ID id) {
  bool is_long = (id == vmIntrinsics::_compareUnsigned_l);

  llvm::Value* arg2 = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Value* arg1 = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();

  llvm::Value* is_less = _interp->_ir_builder.CreateICmpULT(arg1, arg2);
  llvm::Value* is_greater = _interp->_ir_builder.CreateICmpUGT(arg1, arg2);

  llvm::Value* select_greater = _interp->_ir_builder.CreateSelect(
      is_greater, JeandleType::int_const(_interp->_ir_builder, 1),
      JeandleType::int_const(_interp->_ir_builder, 0));

  llvm::Value* result = _interp->_ir_builder.CreateSelect(
      is_less, JeandleType::int_const(_interp->_ir_builder, -1), select_greater);
  _interp->_jvm->ipush(result);
  return true;
}

// ---- lower_remainder_unsigned ----
bool JeandleIntrinsicLowering::lower_remainder_unsigned(vmIntrinsics::ID id) {
  bool is_long = (id == vmIntrinsics::_remainderUnsigned_l);

  llvm::Value* divisor = _interp->_jvm->peek_value().value();
  _interp->zero_check(divisor);

  divisor = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Value* dividend = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Value* result = _interp->_ir_builder.CreateURem(dividend, divisor);

  if (is_long) {
    _interp->_jvm->lpush(result);
  } else {
    _interp->_jvm->ipush(result);
  }
  return true;
}

// ---- lower_divide_unsigned ----
bool JeandleIntrinsicLowering::lower_divide_unsigned(vmIntrinsics::ID id) {
  bool is_long = (id == vmIntrinsics::_divideUnsigned_l);

  llvm::Value* divisor = _interp->_jvm->peek_value(0).value();
  _interp->zero_check(divisor);

  divisor = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Value* dividend = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Value* result = _interp->_ir_builder.CreateUDiv(dividend, divisor);

  if (is_long) {
    _interp->_jvm->lpush(result);
  } else {
    _interp->_jvm->ipush(result);
  }
  return true;
}

// ---- lower_bit_count ----
// Integer.bitCount(int) -> llvm.ctpop.i32 -> i32        (type matches, no truncate)
// Long.bitCount(long)   -> llvm.ctpop.i64 -> i64 -> trunc i32  (type mismatch: Java returns int)
bool JeandleIntrinsicLowering::lower_bit_count(vmIntrinsics::ID id) {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_long = (id == vmIntrinsics::_bitCount_l);

  llvm::Value* arg = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Type* arg_ty = arg->getType(); // i32 or i64

  // llvm.ctpop requires return type == argument type.
  llvm::CallInst* call = builder.CreateIntrinsic(arg_ty, llvm::Intrinsic::ctpop, {arg});

  if (is_long) {
    // Long.bitCount(long) returns int in Java, but llvm.ctpop.i64 returns i64.
    // Truncate the result to i32.
    _interp->_jvm->ipush(builder.CreateTrunc(call, JeandleType::java2llvm(BasicType::T_INT, ctx)));
  } else {
    _interp->_jvm->ipush(call);
  }
  return true;
}

// ---- lower_count_zeros ----
// numberOfLeadingZeros  -> llvm.ctlz
// numberOfTrailingZeros -> llvm.cttz
// The _l variants return int in Java but llvm.ctlz/cttz.i64 returns i64, so trunc.
bool JeandleIntrinsicLowering::lower_count_zeros(vmIntrinsics::ID id,
                                                 llvm::Intrinsic::ID llvm_id) {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_long = (id == vmIntrinsics::_numberOfLeadingZeros_l ||
                  id == vmIntrinsics::_numberOfTrailingZeros_l);

  llvm::Value* arg = is_long ? _interp->_jvm->lpop() : _interp->_jvm->ipop();
  llvm::Type* arg_ty = arg->getType(); // i32 or i64

  // ctlz/cttz take a trailing i1 is_zero_poison flag; pass false so that
  // numberOf{Leading,Trailing}Zeros(0) is the bit width (32/64), not poison.
  llvm::CallInst* call =
      builder.CreateIntrinsic(arg_ty, llvm_id, {arg, builder.getInt1(false)});

  if (is_long) {
    _interp->_jvm->ipush(builder.CreateTrunc(call, JeandleType::java2llvm(BasicType::T_INT, ctx)));
  } else {
    _interp->_jvm->ipush(call);
  }
  return true;
}

// ---- lower_fp_range_check ----
// Float/Double.isFinite and isInfinite map directly to llvm.is.fpclass.
bool JeandleIntrinsicLowering::lower_fp_range_check(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_double = id == vmIntrinsics::_doubleIsFinite ||
                   id == vmIntrinsics::_doubleIsInfinite;
  bool is_finite = id == vmIntrinsics::_floatIsFinite ||
                   id == vmIntrinsics::_doubleIsFinite;

  llvm::Value* arg = is_double ? _interp->_jvm->dpop() : _interp->_jvm->fpop();
  llvm::FPClassTest mask = is_finite ? llvm::fcFinite : llvm::fcInf;
  llvm::Value* result = builder.CreateIntrinsic(
      llvm::Intrinsic::is_fpclass,
      {arg->getType()},
      {arg, builder.getInt32(static_cast<uint32_t>(mask))});
  _interp->_jvm->ipush(builder.CreateZExt(result, builder.getInt32Ty()));
  return true;
}

// ---- lower_signum ----
// Math.signum(double|float) lowers its Java body
//   return (x == 0.0 || Double.isNaN(x)) ? x : copySign(1.0, x);
// with the two guard conditions folded into a single unordered compare:
//   special = fcmp ueq x, 0.0  ; true iff x is NaN or x == 0.0 --
//                              ; ueq is unordered-or-equal and 0.0 is
//                              ; never NaN, so this is exactly the Java
//                              ; disjunction (+0.0 and -0.0 both)
//   cs      = llvm.copysign(1.0, x) ; +-1.0 carrying the sign of x
//   res     = select special, x, cs
// A NaN input returns the original value -- payload and sign preserved,
// select is not a floating-point operation -- and the zeros return the
// original signed zero; every other input becomes a signed 1.0.
bool JeandleIntrinsicLowering::lower_signum(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_double = (id == vmIntrinsics::_dsignum);

  llvm::Value* x = is_double ? _interp->_jvm->dpop() : _interp->_jvm->fpop();
  // The value is observed by the guard, passthrough and copysign arms.
  // A stable choice also exposes the signum identities to LLVM consumers.
  x = builder.CreateFreeze(x, "signum.input");
  llvm::Type* fp_ty = x->getType();
  llvm::Value* special = builder.CreateFCmp(
      llvm::CmpInst::FCMP_UEQ, x, llvm::ConstantFP::get(fp_ty, 0.0));
  llvm::Value* cs = builder.CreateIntrinsic(
      fp_ty, llvm::Intrinsic::copysign,
      {llvm::ConstantFP::get(fp_ty, 1.0), x});
  llvm::Value* res = builder.CreateSelect(special, x, cs);

  if (is_double) {
    _interp->_jvm->dpush(res);
  } else {
    _interp->_jvm->fpush(res);
  }
  return true;
}

// ---- lower_round ----
// Preserve Java round semantics through inlining and high-tier simplification.
// Exact integer-to-FP round trips can then fold before the phase-1 JavaOp
// expands the guarded integer-significand algorithm for general inputs.
bool JeandleIntrinsicLowering::lower_round(vmIntrinsics::ID id) {
  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_NONE};
  return lower_java_op(id == vmIntrinsics::_roundD ? "jeandle.round.double"
                                                  : "jeandle.round.float", attrs);
}

// ---- lower_reverse_bytes_narrow ----
// Character.reverseBytes(char) / Short.reverseBytes(short). The value sits on
// the operand stack as a computational int, but only the low 16 bits are
// meaningful. Swap those bits as i16, then restore Java's zero/sign extension.
bool JeandleIntrinsicLowering::lower_reverse_bytes_narrow(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_char = (id == vmIntrinsics::_reverseBytes_c);

  llvm::Value* arg = _interp->_jvm->ipop();
  llvm::Value* narrow = builder.CreateTrunc(arg, builder.getInt16Ty());
  llvm::Value* swapped =
      builder.CreateIntrinsic(builder.getInt16Ty(), llvm::Intrinsic::bswap, {narrow});
  llvm::Value* result = is_char ? builder.CreateZExt(swapped, builder.getInt32Ty())
                                : builder.CreateSExt(swapped, builder.getInt32Ty());
  _interp->_jvm->ipush(result);
  return true;
}

// ---- lower_new_array ----
//
// Generates inline IR for Array.newInstance(Class<?>, int):
//   1. Null-check mirror  →  slow path (NPE)
//   2. Acquire-load klass from mirror  →  if null → slow path
//   3. Fast path: call unified jeandle.new_array(klass, length)
//   4. Slow path: call new_array_from_mirror(mirror, length, thread)
//   5. PHI merge
bool JeandleIntrinsicLowering::lower_new_array() {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;

  // Pop mirror (Class<?>) and length (int) from JVM stack.
  // Array.newInstance(Class<?>, int) is a static method.
  llvm::Value* length = _interp->_jvm->ipop();
  llvm::Value* mirror = _interp->_jvm->apop();

  llvm::PointerType* java_heap_ptr_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
  llvm::PointerType* c_heap_ptr_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);

  // Create basic blocks for the fast/slow dispatch.
  llvm::BasicBlock* klass_load_bb =
      llvm::BasicBlock::Create(ctx, "newarray_klass_load", _interp->_llvm_func);
  llvm::BasicBlock* fast_bb =
      llvm::BasicBlock::Create(ctx, "newarray_fast", _interp->_llvm_func);
  llvm::BasicBlock* slow_bb =
      llvm::BasicBlock::Create(ctx, "newarray_slow", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb =
      llvm::BasicBlock::Create(ctx, "newarray_merge", _interp->_llvm_func);

  // Null guard: null mirror → slow path (will throw NPE via Reflection).
  llvm::Value* mirror_is_null = builder.CreateICmpEQ(
      mirror, llvm::ConstantPointerNull::get(java_heap_ptr_ty));
  builder.CreateCondBr(mirror_is_null, slow_bb, klass_load_bb);

  // Klass-load block: acquire-load the cached array_klass from the mirror.
  builder.SetInsertPoint(klass_load_bb);
  llvm::Value* klass = _interp->call_java_op("jeandle.load_mirror_array_klass", {mirror});
  llvm::Value* klass_is_null = builder.CreateICmpEQ(
      klass, llvm::ConstantPointerNull::get(c_heap_ptr_ty));
  builder.CreateCondBr(klass_is_null, slow_bb, fast_bb);

  // Fast path: klass resolved → call unified jeandle.new_array.
  // Unlike the bytecode path, the array klass is loaded from the mirror at runtime, so the
  // element layout isn't a compile-time constant. Decode it from Klass::layout_helper the way
  // C2's GraphKit::new_array does for reflective sites:
  //   base_offset = (lh >> _lh_header_size_shift) & _lh_header_size_mask
  //   log2_esize  = lh & 0x1f   (_lh_log2_element_size_shift == 0; masked < 32 for the shift,
  //                              valid l2esz is <= LogBytesPerLong)
  builder.SetInsertPoint(fast_bb);
  llvm::Value* layout_helper = _interp->call_java_op("jeandle.layout_helper", {klass});
  llvm::Value* base_offset = builder.CreateAnd(
      builder.CreateLShr(layout_helper, builder.getInt32(Klass::_lh_header_size_shift)),
      builder.getInt32(Klass::_lh_header_size_mask));
  llvm::Value* log2_esize = builder.CreateAnd(layout_helper, builder.getInt32(0x1f));
  llvm::Value* size_in_bytes = _interp->emit_array_size_in_bytes(
      length, log2_esize, base_offset, MinObjAlignmentInBytes - 1);
  // Bound fast allocations by byte size, using the same element-width
  // scaling as bytecode newarray. The layout helper bounds the shift to
  // [0, LogBytesPerLong]; the unsigned length guard also rejects negatives.
  llvm::Value* length_limit_shift = builder.CreateSub(
      builder.getInt32(LogBytesPerLong), log2_esize, "new_array.length_limit_shift");
  llvm::Value* length_limit = builder.CreateShl(
      builder.getInt32((int)FastAllocateSizeLimit), length_limit_shift,
      "new_array.length_limit");

  static constexpr CallSiteAttributeMetadata fast_attrs =
      {CTRL_NEEDS_EXCEPTION_EDGE, MEM_READ | MEM_WRITE};
  llvm::Function* new_array_op = m.getFunction("jeandle.new_array");
  llvm::CallBase* fast_call =
      emit_callsite(new_array_op, llvm::CallingConv::Hotspot_JIT,
                    {klass, length, size_in_bytes, base_offset, length_limit,
                     /*uninitialized=*/builder.getFalse(),
                     /*defer_initialization_membar=*/builder.getFalse()},
                    fast_attrs);
  // emit_callsite with exception edge moves builder to a new normal_dest block.
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* fast_normal_bb = builder.GetInsertBlock();

  // Slow path: klass not cached or mirror is null → call new_array_from_mirror.
  builder.SetInsertPoint(slow_bb);
  llvm::Function* current_thread_fn = m.getFunction("jeandle.current_thread");
  llvm::CallInst* current_thread = builder.CreateCall(current_thread_fn);
  current_thread->setCallingConv(llvm::CallingConv::Hotspot_JIT);

  static constexpr CallSiteAttributeMetadata slow_attrs =
      {CTRL_NEEDS_EXCEPTION_EDGE, MEM_READ | MEM_WRITE};
  llvm::CallBase* slow_call = emit_callsite(
      JeandleRuntimeRoutine::new_array_from_mirror_callee(m),
      llvm::CallingConv::Hotspot_JIT,
      {mirror, length, current_thread}, slow_attrs);
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* slow_normal_bb = builder.GetInsertBlock();

  // Merge results via PHI.
  builder.SetInsertPoint(merge_bb);
  _interp->_block->set_tail_llvm_block(merge_bb);
  llvm::PHINode* result = builder.CreatePHI(java_heap_ptr_ty, 2, "newarray.result");
  result->addIncoming(fast_call, fast_normal_bb);
  result->addIncoming(slow_call, slow_normal_bb);

  _interp->_jvm->apush(result);
  return true;
}

bool JeandleIntrinsicLowering::lower_reflect_array_length() {
  if (_interp->too_many_traps(_interp->_method, _interp->_bytecodes.cur_bci(),
                              Deoptimization::Reason_intrinsic)) {
    return false;
  }

  JeandlePreserveReexecuteState reexecute_scope(_interp);
  _interp->_should_reexecute = true;
  llvm::Value* array = _interp->_jvm->raw_peek(0).value();
  _interp->null_check(array);
  llvm::BasicBlock* non_array = generate_non_array_guard(_interp->load_object_klass(array), nullptr);
  if (non_array != nullptr) {
    // Reexecute Array.getLength so non-arrays receive IllegalArgumentException.
    if (_interp->_ir_builder.GetInsertBlock() == nullptr) {
      _interp->_ir_builder.SetInsertPoint(non_array);
      _interp->_block->set_tail_llvm_block(non_array);
      _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                             Deoptimization::Action_maybe_recompile);
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }
    _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                           Deoptimization::Action_maybe_recompile, non_array);
  }
  llvm::Value* length = _interp->emit_array_length(array);
  _interp->_jvm->apop();
  _interp->_jvm->ipush(length);
  _interp->_block->set_tail_llvm_block(_interp->_ir_builder.GetInsertBlock());
  return true;
}

bool JeandleIntrinsicLowering::lower_unsafe_allocate_array() {
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::LLVMContext& ctx = b.getContext();
  llvm::Function* f = _interp->_llvm_func;
  llvm::Value* length = _interp->_jvm->raw_peek(0).value();
  llvm::Value* mirror = _interp->_jvm->raw_peek(1).value();
  llvm::Value* receiver = _interp->_jvm->raw_peek(2).value();
  llvm::BasicBlock* slow = llvm::BasicBlock::Create(ctx, "unsafe_array_slow", f);
  llvm::BasicBlock* done = llvm::BasicBlock::Create(ctx, "unsafe_array_done", f);

  // The public wrapper validates arguments. The private implementation returns
  // null for void and nonprimitive mirrors, including a null mirror.
  generate_slow_guard(b.CreateIsNull(mirror), slow);
  llvm::Value* klass = _interp->call_java_op("jeandle.load_mirror_array_klass", {mirror});
  generate_slow_guard(b.CreateIsNull(klass), slow);
  generate_objArray_guard(klass, slow);

  llvm::Value* fast_result = nullptr;
  llvm::BasicBlock* fast_control = nullptr;
  if (b.GetInsertBlock() != nullptr) {
    // Only primitive payloads may remain uninitialized across a safepoint.
    // Keep the invoke operands live for reexecution if allocation fails.
    JeandlePreserveReexecuteState reexecute_scope(_interp);
    _interp->_should_reexecute = true;
    fast_result = _interp->emit_jeandle_newarray(
        klass, length, nullptr, true /* deoptimize_on_exception */,
        true /* uninitialized */);
    RETURN_ON_JEANDLE_ERROR(true);
    fast_control = b.GetInsertBlock();
    b.CreateBr(done);
  }

  _interp->_jvm->ipop();
  _interp->_jvm->apop();
  _interp->_jvm->apop();
  b.SetInsertPoint(slow);
  llvm::CallBase* slow_result;
  {
    JeandlePreserveReexecuteState reexecute_scope(_interp);
    _interp->_should_reexecute = false;
    slow_result = _interp->emit_java_call(
        const_cast<ciMethod*>(_target), _interp->_bytecodes.get_declared_method_holder(),
        _target->signature(), {receiver, mirror, length},
        true /* has_receiver */, false /* is_method_handle_invoke */,
        _interp->_bytecodes.cur_bc_raw(), false /* call_does_dispatch */,
        false /* deoptimize_on_exception */, false /* result_is_non_null */);
  }
  RETURN_ON_JEANDLE_ERROR(true);
  llvm::BasicBlock* slow_control = b.GetInsertBlock();
  b.CreateBr(done);

  b.SetInsertPoint(done);
  llvm::PHINode* result = b.CreatePHI(slow_result->getType(), fast_result == nullptr ? 1 : 2,
                                     "unsafe_array_result");
  result->addIncoming(slow_result, slow_control);
  if (fast_result != nullptr) {
    result->addIncoming(fast_result, fast_control);
  }
  _interp->_block->set_tail_llvm_block(done);
  _interp->_jvm->apush(result);
  return true;
}

// ---- lower_hash_code ----
//
// Handles both Object.hashCode() and System.identityHashCode(Object).
//
// Mirrors C2's inline_native_hashcode:
//
//   identityHashCode:
//     null      → 0                                          (JVM spec)
//     fast path → jeandle.hashcode_fast(obj) JavaOp (unlocked + hash assigned)
//     slow path → Java call to System.identityHashCode       (locked or hash not yet installed)
//
//   hashCode (virtual/interface):
//     vtable guard → fast path (inline mark word hash) → slow path (Java call)
//
//   hashCode (invokespecial):
//     fast path → slow path (no vtable guard needed; target is definitive)
//
bool JeandleIntrinsicLowering::lower_hash_code(vmIntrinsics::ID id) {
  const bool is_identity = (id == vmIntrinsics::_identityHashCode);
  assert(is_identity || id == vmIntrinsics::_hashCode, "unexpected intrinsic");
  assert(is_identity == _target->is_static(), "unexpected hashCode binding");
  assert(_target->signature()->count() == (is_identity ? 1 : 0),
         "unexpected hashCode signature");

  const Bytecodes::Code bc = _interp->_bytecodes.cur_bc_raw();
  ciMethod* target = const_cast<ciMethod*>(_target);
  ciKlass* declared_holder = _interp->_bytecodes.get_declared_method_holder();
  if (declared_holder == nullptr) {
    return false;
  }

  const bool is_interface = bc == Bytecodes::_invokeinterface;
  if (is_interface && !declared_holder->is_interface()) {
    return false;
  }

  // invokespecial and statically bound invokevirtual sites already have an
  // exact target. invokeinterface needs both an Object.hashCode vtable guard
  // and a declared-interface subtype guard before it may use the fast path.
  const bool needs_virtual_guard = !is_identity &&
                                   (is_interface ||
                                    (bc == Bytecodes::_invokevirtual &&
                                     !target->can_be_statically_bound()));
  const int vtable_idx = needs_virtual_guard
      ? target->vtable_index()
      : Method::invalid_vtable_index;
  assert(!needs_virtual_guard || vtable_idx >= 0,
         "invalid hashCode vtable index: %d", vtable_idx);

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;

  // The single category-1 operand is at raw depth 0. Keep it on the JVM stack
  // through every guard and uncommon trap; emit_java_call expects the normal
  // post-invoke stack and is emitted only after the pop below.
  llvm::Value* obj = _interp->_jvm->raw_peek(0).value();
  if (obj == nullptr) {
    return false;
  }

  // Create all basic blocks upfront so branch targets are always available.
  llvm::BasicBlock* entry_bb  = builder.GetInsertBlock();
  llvm::BasicBlock* not_null_bb =
      is_identity ? llvm::BasicBlock::Create(ctx, "identityHashCode_not_null", _interp->_llvm_func)
                  : nullptr;
  llvm::BasicBlock* hash_fast_bb =
      llvm::BasicBlock::Create(ctx, "hashCode_fast", _interp->_llvm_func);
  llvm::BasicBlock* slow_call_bb =
      llvm::BasicBlock::Create(ctx, "hashCode_slow_call", _interp->_llvm_func);
  llvm::BasicBlock* merge_bb =
      llvm::BasicBlock::Create(ctx, "hashCode_merge", _interp->_llvm_func);

  // --- null check (identityHashCode only) ---
  // System.identityHashCode(null) returns 0 per JVM spec.
  if (is_identity) {
    llvm::PointerType* java_heap_ptr_ty =
        llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
    llvm::Value* obj_is_null = builder.CreateICmpEQ(
        obj, llvm::ConstantPointerNull::get(java_heap_ptr_ty),
        "identityHashCode.obj_is_null");
    builder.CreateCondBr(obj_is_null, merge_bb, not_null_bb);
    builder.SetInsertPoint(not_null_bb);
  }

  // --- vtable guard (genuinely virtual Object.hashCode only) ---
  if (needs_virtual_guard) {
    llvm::CallInst* klass =
        _interp->call_java_op("jeandle.load_klass", {obj});

    if (is_interface) {
      // Delay expansion of the secondary-super scan until after safepoint
      // coverage verification; the direct subtype JavaOp exposes its loop too
      // early in this pipeline.
      llvm::PointerType* c_heap_ptr_ty =
          llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);
      Klass* interface_klass =
          reinterpret_cast<Klass*>(declared_holder->constant_encoding());
      llvm::Value* interface_klass_value = builder.CreateIntToPtr(
          builder.getInt64(reinterpret_cast<intptr_t>(interface_klass)),
          c_heap_ptr_ty, "hashCode.interface_klass");
      llvm::CallInst* receiver_is_subtype =
          _interp->call_java_op("jeandle.check_instanceof",
                                {interface_klass_value, obj});

      llvm::BasicBlock* interface_pass_bb = llvm::BasicBlock::Create(
          ctx, "hashCode.interface_check_pass", _interp->_llvm_func);
      llvm::BasicBlock* interface_fail_bb = llvm::BasicBlock::Create(
          ctx, "hashCode.interface_check_fail", _interp->_llvm_func);
      builder.CreateCondBr(receiver_is_subtype,
                           interface_pass_bb, interface_fail_bb);
      _interp->uncommon_trap(Deoptimization::Reason_class_check,
                             Deoptimization::Action_none,
                             interface_fail_bb);
      builder.SetInsertPoint(interface_pass_bb);
    }

    const int entry_offset = in_bytes(Klass::vtable_start_offset()) +
                             vtable_idx * vtableEntry::size_in_bytes() +
                             in_bytes(vtableEntry::method_offset());

    llvm::PointerType* c_heap_ptr_ty =
        llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);
    llvm::Value* entry_addr = builder.CreateGEP(
        builder.getInt8Ty(), klass, builder.getInt32(entry_offset),
        "hashCode.vtable_entry");
    llvm::LoadInst* vtable_method = builder.CreateLoad(
        c_heap_ptr_ty, entry_addr, "hashCode.vtable_method");
    vtable_method->setAlignment(llvm::Align(sizeof(void*)));
    vtable_method->setAtomic(llvm::AtomicOrdering::Unordered);

    Method* expected_method = target->get_Method();
    llvm::Value* expected = builder.CreateIntToPtr(
        builder.getInt64((intptr_t)expected_method), c_heap_ptr_ty,
        "hashCode.expected_method");

    llvm::Value* methods_match = builder.CreateICmpEQ(
        vtable_method, expected, "hashCode.methods_match");
    builder.CreateCondBr(methods_match, hash_fast_bb, slow_call_bb);
  } else {
    // No vtable guard needed: branch directly to fast path.
    builder.CreateBr(hash_fast_bb);
  }

  // --- fast path: inline mark-word hash extraction ---
  builder.SetInsertPoint(hash_fast_bb);
  llvm::CallInst* fast_call =
      _interp->call_java_op("jeandle.hashcode_fast", {obj});
  llvm::Value* fast_ok =
      builder.CreateICmpNE(fast_call, builder.getInt32(0), "hashCode.fast_ok");
  builder.CreateCondBr(fast_ok, merge_bb, slow_call_bb);

  // --- slow path: Java call to the actual hashCode / identityHashCode method ---
  _interp->_jvm->apop();
  builder.SetInsertPoint(slow_call_bb);
  llvm::InvokeInst* slow_call = _interp->emit_java_call(
      target, declared_holder, _target->signature(), {obj},
      /*has_receiver=*/!is_identity,
      /*is_method_handle_invoke=*/false, bc,
      /*call_does_dispatch=*/needs_virtual_guard);
  RETURN_ON_JEANDLE_ERROR(true);
  llvm::Value* slow_result = slow_call;
  builder.CreateBr(merge_bb);
  llvm::BasicBlock* slow_tail_bb = builder.GetInsertBlock();

  // --- merge ---
  builder.SetInsertPoint(merge_bb);
  _interp->_block->set_tail_llvm_block(merge_bb);
  const unsigned num_incoming = is_identity ? 3 : 2;
  llvm::PHINode* result =
      builder.CreatePHI(builder.getInt32Ty(), num_incoming, "hashCode.result");
  if (is_identity) {
    // null → 0
    result->addIncoming(builder.getInt32(0), entry_bb);
  }
  result->addIncoming(fast_call, hash_fast_bb);
  result->addIncoming(slow_result, slow_tail_bb);

  _interp->_jvm->ipush(result);
  return true;
}

bool JeandleIntrinsicLowering::lower_unsafe_allocate_instance() {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;

  // Keep the invoke operands in the JVM state until every throwing or
  // safepointing call has captured its deopt bundle.
  llvm::Value* mirror = _interp->_jvm->raw_peek(0).value();
  llvm::Value* unsafe = _interp->_jvm->raw_peek(1).value();

  // Match normal invokevirtual ordering: validate the receiver before the
  // explicit Class<?> argument.
  _interp->null_check(unsafe);
  _interp->null_check(mirror);

  llvm::PointerType* c_heap_ptr_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);

  llvm::BasicBlock* allocation_check_bb =
      llvm::BasicBlock::Create(ctx, "unsafe_allocate_check", _interp->_llvm_func);
  llvm::BasicBlock* primitive_trap_bb = llvm::BasicBlock::Create(
      ctx, "unsafe_allocate_primitive_trap", _interp->_llvm_func);

  // Preserve the mirror-to-Klass query as a phase-1 JavaOp so
  // ConstantFieldFolding can answer it for a constant Class mirror. Dynamic
  // mirrors lower back to the same VM field load before code generation.
  llvm::CallInst* klass =
      _interp->call_java_op("jeandle.load_mirror_klass", {mirror});
  klass->setName("unsafe_allocate.klass");
  llvm::Value* klass_is_null = builder.CreateICmpEQ(
      klass, llvm::ConstantPointerNull::get(c_heap_ptr_ty));
  builder.CreateCondBr(klass_is_null, primitive_trap_bb, allocation_check_bb);
  _interp->uncommon_trap(Deoptimization::Reason_null_check,
                         Deoptimization::Action_make_not_entrant,
                         primitive_trap_bb);

  builder.SetInsertPoint(allocation_check_bb);
  llvm::CallInst* layout =
      _interp->call_java_op("jeandle.layout_helper", {klass});
  layout->setName("unsafe_allocate.layout");

  llvm::CallInst* is_initialized =
      _interp->call_java_op("jeandle.klass_is_initialized", {klass});
  is_initialized->setName("unsafe_allocate.is_initialized");
  llvm::Value* needs_initialization = builder.CreateNot(
      is_initialized, "unsafe_allocate.needs_initialization");

  // Match GraphKit::new_instance's reflective slow test. This also routes
  // arrays, interfaces, abstract classes and java.lang.Class to the runtime.
  llvm::Value* slow_path_bits = builder.CreateAnd(
      layout, builder.getInt32(Klass::_lh_instance_slow_path_bit),
      "unsafe_allocate.slow_path_bits");
  llvm::Value* has_slow_path_bits = builder.CreateICmpNE(
      slow_path_bits, builder.getInt32(0),
      "unsafe_allocate.has_slow_path_bits");
  llvm::Value* needs_slow_path = builder.CreateOr(
      has_slow_path_bits, needs_initialization,
      "unsafe_allocate.needs_slow_path");

  // The layout helper stores the aligned instance size in bytes; its low bits
  // contain allocation flags and must not be passed to the TLAB allocator.
  llvm::Value* size_in_bytes = builder.CreateAnd(
      layout, builder.getInt32(~(jint)right_n_bits(LogBytesPerLong)),
      "unsafe_allocate.size_in_bytes");
  llvm::Function* new_instance_op = m.getFunction("jeandle.new_instance");
  assert(new_instance_op != nullptr, "jeandle.new_instance JavaOp must exist");
  // All reexecuting checks have completed. The allocation slow path must use
  // the post-invoke state, so do not keep the Unsafe receiver or Class mirror
  // live in its deopt bundle.
  _interp->_jvm->apop(); // mirror
  _interp->_jvm->apop(); // Unsafe receiver

  static constexpr CallSiteAttributeMetadata allocation_attrs =
      {CTRL_NEEDS_EXCEPTION_EDGE, MEM_READ | MEM_WRITE};
  // The JavaOp routes this initial slow test and TLAB exhaustion to one
  // shared new-instance runtime call.
  llvm::CallBase* result = emit_callsite(
      new_instance_op, llvm::CallingConv::Hotspot_JIT,
      {klass, size_in_bytes, needs_slow_path}, allocation_attrs);
  // A successful Java allocation is never null. Preserve that fact for
  // consumers such as conservative Unsafe reference-base nullability checks.
  result->addRetAttr(llvm::Attribute::NonNull);

  _interp->_jvm->apush(result);
  return true;
}

// ---- lower_vectorized_mismatch ----
//
// Use LLVM IR for byte ranges too small to benefit from the platform stub. The
// larger ranges retain the platform StubRoutines implementation, including its
// vector tiers where available.
bool JeandleIntrinsicLowering::lower_vectorized_mismatch() {
  if (!UseVectorizedMismatchIntrinsic ||
      JeandleRuntimeRoutine::find_routine_entry("StubRoutines_vectorizedMismatch") == nullptr) {
    return false;
  }

  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Type* i8 = b.getInt8Ty();

  // Operand stack, top to bottom:
  //   scale, length, bOffset, b, aOffset, a
  // All support checks above must complete before these values are consumed.
  llvm::Value* scale = _interp->_jvm->ipop();
  llvm::Value* length = _interp->_jvm->ipop();
  llvm::Value* b_offset = _interp->_jvm->lpop();
  llvm::Value* b_obj = _interp->_jvm->apop();
  llvm::Value* a_offset = _interp->_jvm->lpop();
  llvm::Value* a_obj = _interp->_jvm->apop();

  llvm::Value* a_addr = b.CreateGEP(i8, a_obj, a_offset, "mismatch_a_addr");
  llvm::Value* b_addr = b.CreateGEP(i8, b_obj, b_offset, "mismatch_b_addr");

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::Type* i32 = b.getInt32Ty();
  llvm::Type* i64 = b.getInt64Ty();
  llvm::Function* f = _interp->_llvm_func;

  static constexpr unsigned small_path_limit = 16;

  // Compute in i64 so a large i32 length shifted by scale cannot wrap into an
  // inline tier. The VM guarantees scale is a valid element-size logarithm.
  llvm::Value* scale64 = b.CreateZExt(scale, i64, "mismatch_scale64");
  llvm::Value* byte_length = b.CreateShl(b.CreateZExt(length, i64), scale64,
                                         "mismatch_byte_length");
  llvm::Value* is_small = b.CreateICmpULT(
      byte_length, llvm::ConstantInt::get(i64, small_path_limit),
      "mismatch_inline_small");

  const uint64_t medium_path_limit = vectorized_mismatch_medium_path_limit();
  const bool use_medium_path = medium_path_limit >= small_path_limit;
  llvm::BasicBlock* small_bb = llvm::BasicBlock::Create(ctx, "mismatch_inline_small", f);
  llvm::BasicBlock* dispatch_bb = llvm::BasicBlock::Create(ctx, "mismatch_dispatch_medium", f);
  llvm::BasicBlock* medium_bb = use_medium_path
      ? llvm::BasicBlock::Create(ctx, "mismatch_inline_medium", f) : nullptr;
  llvm::BasicBlock* stub_bb = llvm::BasicBlock::Create(ctx, "mismatch_stub", f);
  llvm::BasicBlock* done_bb = llvm::BasicBlock::Create(ctx, "mismatch_done", f);
  // Weighted: small ranges dominate real call sites.
  b.CreateCondBr(is_small, small_bb, dispatch_bb,
                 llvm::MDBuilder(ctx).createBranchWeights(3, 1));

  // Tier 1: inline scalar IR for ranges shorter than 16 bytes.
  b.SetInsertPoint(small_bb);
  llvm::Value* small_result = emit_vectorized_mismatch_small(a_addr, b_addr, byte_length, scale64);
  llvm::BasicBlock* small_done_bb = b.GetInsertBlock();
  b.CreateBr(done_bb);

  llvm::Value* medium_result = nullptr;
  llvm::BasicBlock* medium_done_bb = nullptr;

  // Tier 2 is available only when the target can lower the fixed-width vector
  // IR efficiently. Unsupported targets skip directly to the platform stub.
  b.SetInsertPoint(dispatch_bb);
  if (use_medium_path) {
    llvm::Value* is_medium = b.CreateICmpULE(
        byte_length, llvm::ConstantInt::get(i64, medium_path_limit),
        "mismatch_inline_medium");
    // Weighted: the stub is the cold fallback, like C2's PROB_MIN guard.
    b.CreateCondBr(is_medium, medium_bb, stub_bb,
                   llvm::MDBuilder(ctx).createBranchWeights(1023, 1));

    // Tier 2: inline 128-bit vector IR up to the platform medium limit.
    b.SetInsertPoint(medium_bb);
    medium_result = emit_vectorized_mismatch_medium(a_addr, b_addr, byte_length, scale64);
    medium_done_bb = b.GetInsertBlock();
    b.CreateBr(done_bb);
  } else {
    b.CreateBr(stub_bb);
  }

  // Tier 3: use the platform stub for large ranges, or as the fallback when
  // fixed-width vector IR is not enabled on the target.
  b.SetInsertPoint(stub_bb);
  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ};
  llvm::CallBase* call = emit_callsite(
      JeandleRuntimeRoutine::StubRoutines_vectorizedMismatch_callee(_interp->_module),
      llvm::CallingConv::C, {a_addr, b_addr, length, scale}, attrs,
      /*is_gc_leaf_entry=*/true);
  llvm::BasicBlock* stub_done_bb = b.GetInsertBlock();
  b.CreateBr(done_bb);

  // All enabled tiers produce the same element-index result.
  b.SetInsertPoint(done_bb);
  llvm::PHINode* result = b.CreatePHI(i32, use_medium_path ? 3 : 2, "mismatch_result");
  result->addIncoming(small_result, small_done_bb);
  if (use_medium_path) {
    result->addIncoming(medium_result, medium_done_bb);
  }
  result->addIncoming(call, stub_done_bb);
  _interp->_block->set_tail_llvm_block(done_bb);
  _interp->_jvm->ipush(result);
  return true;
}

// ---- lower_vectorized_hashcode ----
//
// ArraysSupport.vectorizedHashCode(Object array, int fromIndex, int length,
//                                  int initialValue, int basicType) forwards
// every argument to the jeandle.vectorized_hashcode JavaOp. The op body owns
// the element interpretation; like C2's inline_vectorizedHashCode, only a
// compile-time-constant basicType in the set the Java switch implements is
// intrinsifiable, and anything else replays the Java method (including its
// IllegalArgumentException). The API is a trusted internal one: as with
// vectorizedMismatch, no null/range guards are emitted here.
bool JeandleIntrinsicLowering::lower_vectorized_hashcode() {
  const char* const op = "jeandle.vectorized_hashcode";
  llvm::Function* function = _interp->_module.getFunction(op);
  if (function == nullptr || function->isDeclaration()) {
    return false;
  }

  // Operand stack, top to bottom: basicType, initialValue, length,
  // fromIndex, array. Decline before touching the stack or emitting IR.
  llvm::Value* basic_type = _interp->_jvm->peek_value(0).value();
  auto* basic_type_const = llvm::dyn_cast<llvm::ConstantInt>(basic_type);
  if (basic_type_const == nullptr) {
    return false;
  }
  // The Java constants (ArraysSupport.T_*) share the BasicType numbering.
  switch (static_cast<BasicType>(static_cast<int>(basic_type_const->getSExtValue()))) {
    case T_BOOLEAN:
    case T_CHAR:
    case T_BYTE:
    case T_SHORT:
    case T_INT:
      break;
    default:
      return false;
  }

  const int nargs = _target->signature()->count();
  assert(nargs == 5, "vectorizedHashCode has 5 parameters");
  llvm::SmallVector<llvm::Value*, 5> args;
  for (int i = 0; i < nargs; ++i) {
    args.push_back(_interp->_jvm->peek_value(nargs - i - 1).value());
  }
  for (int i = nargs - 1; i >= 0; --i) {
    _interp->_jvm->pop(JeandleType::actual2computational(_target->signature()->type_at(i)->basic_type()));
  }

  static constexpr CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ};
  llvm::CallBase* call = _interp->call_java_op(op, args);
  call->setDoesNotThrow();
  annotate_call(call, attrs);
  apply_memory_attr(call, attrs);
  _interp->_jvm->ipush(call);
  _interp->_block->set_tail_llvm_block(_interp->_ir_builder.GetInsertBlock());
  return true;
}

llvm::Value* JeandleIntrinsicLowering::emit_vectorized_mismatch_small(
    llvm::Value* a_addr, llvm::Value* b_addr, llvm::Value* byte_length, llvm::Value* scale) {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Type* i32 = b.getInt32Ty();
  llvm::Type* i64 = b.getInt64Ty();
  llvm::Function* f = _interp->_llvm_func;

  llvm::BasicBlock* first_check = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_check", f);
  llvm::BasicBlock* done = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_done", f);
  llvm::PHINode* result = llvm::PHINode::Create(i32, 5, "mismatch_inline_small_result", done);
  b.CreateBr(first_check);

  // Compare the largest exact chunk first. All loads use Align(1), since
  // vectorizedMismatch also accepts direct, non-aligned Unsafe addresses.
  static constexpr unsigned widths[] = {8, 4, 2, 1};
  static constexpr const char* suffixes[] = {"i64", "i32", "i16", "i8"};
  llvm::BasicBlock* check = first_check;
  llvm::Value* pos = llvm::ConstantInt::get(i64, 0);
  for (unsigned index = 0; index < sizeof(widths) / sizeof(widths[0]); index++) {
    const unsigned width = widths[index];
    const char* suffix = suffixes[index];
    llvm::Type* chunk_ty = llvm::IntegerType::get(ctx, width * BitsPerByte);
    llvm::BasicBlock* load = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_load", f);
    llvm::BasicBlock* hit = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_hit", f);
    llvm::BasicBlock* equal = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_equal", f);
    llvm::BasicBlock* next_check = llvm::BasicBlock::Create(ctx, "mismatch_inline_small_check", f);

    // Use this width only when the unprocessed suffix is large enough.
    b.SetInsertPoint(check);
    llvm::Value* remaining = b.CreateSub(byte_length, pos, "mismatch_inline_small_remaining");
    b.CreateCondBr(b.CreateICmpUGE(remaining, llvm::ConstantInt::get(i64, width)), load, next_check);

    // Loads are explicitly unaligned because either base may be a raw Unsafe
    // address rather than an aligned Java array base.
    b.SetInsertPoint(load);
    llvm::Value* a_ptr = b.CreateGEP(b.getInt8Ty(), a_addr, pos, "mismatch_inline_small_a_addr");
    llvm::Value* b_ptr = b.CreateGEP(b.getInt8Ty(), b_addr, pos, "mismatch_inline_small_b_addr");
    llvm::Value* a_chunk = b.CreateAlignedLoad(
        chunk_ty, a_ptr, llvm::Align(1), llvm::Twine("mismatch_inline_small_a_") + suffix);
    llvm::Value* b_chunk = b.CreateAlignedLoad(
        chunk_ty, b_ptr, llvm::Align(1), llvm::Twine("mismatch_inline_small_b_") + suffix);
    llvm::Value* diff = b.CreateXor(a_chunk, b_chunk, "mismatch_inline_small_diff");
    b.CreateCondBr(b.CreateICmpNE(diff, llvm::ConstantInt::get(chunk_ty, 0)), hit, equal);

    // cttz identifies the first differing bit in the loaded little-endian
    // chunk. Convert it first to a byte index, then to an element index.
    b.SetInsertPoint(hit);
    llvm::Value* first_bit = b.CreateIntrinsic(llvm::Intrinsic::cttz, {chunk_ty},
        {diff, b.getInt1(true)}, nullptr, "mismatch_inline_small_cttz");
    llvm::Value* byte_in_chunk = b.CreateLShr(first_bit,
        llvm::ConstantInt::get(chunk_ty, LogBitsPerByte), "mismatch_inline_small_byte_in_chunk");
    llvm::Value* byte_index = b.CreateAdd(pos, b.CreateZExtOrTrunc(byte_in_chunk, i64),
                                           "mismatch_inline_small_byte_index");
    llvm::Value* element_index = b.CreateTrunc(
        b.CreateLShr(byte_index, scale), i32, "mismatch_inline_small_element_index");
    result->addIncoming(element_index, hit);
    b.CreateBr(done);

    // This chunk matched. Advance by its width and try the next smaller width.
    b.SetInsertPoint(equal);
    llvm::Value* next_pos = b.CreateAdd(pos, llvm::ConstantInt::get(i64, width),
                                        "mismatch_inline_small_next_pos");
    b.CreateBr(next_check);

    b.SetInsertPoint(next_check);
    llvm::PHINode* merged_pos = b.CreatePHI(i64, 2, "mismatch_inline_small_pos");
    merged_pos->addIncoming(pos, check);
    merged_pos->addIncoming(next_pos, equal);
    pos = merged_pos;
    check = next_check;
  }

  // No width found a difference, so the complete range matched.
  b.SetInsertPoint(check);
  result->addIncoming(llvm::ConstantInt::getSigned(i32, -1), check);
  b.CreateBr(done);

  b.SetInsertPoint(done);
  return result;
}

llvm::Value* JeandleIntrinsicLowering::emit_vectorized_mismatch_medium(
    llvm::Value* a_addr, llvm::Value* b_addr, llvm::Value* byte_length, llvm::Value* scale) {

  // We are generating a loop that does not have any safepoint.
  _interp->_module.getOrInsertNamedMetadata(llvm::jeandle::Metadata::SkipSafepointCoverageVerifier);

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Type* i8 = b.getInt8Ty();
  llvm::Type* i16 = b.getInt16Ty();
  llvm::Type* i32 = b.getInt32Ty();
  llvm::Type* i64 = b.getInt64Ty();
  static constexpr unsigned vector_bytes = 16;
  llvm::Type* vec_ty = llvm::FixedVectorType::get(i8, vector_bytes);
  llvm::Function* f = _interp->_llvm_func;

  llvm::BasicBlock* pred = b.GetInsertBlock();
  llvm::BasicBlock* head = llvm::BasicBlock::Create(ctx, "mismatch_inline_vector_head", f);
  llvm::BasicBlock* hit = llvm::BasicBlock::Create(ctx, "mismatch_inline_vector_hit", f);
  llvm::BasicBlock* matched = llvm::BasicBlock::Create(ctx, "mismatch_inline_vector_matched", f);
  llvm::BasicBlock* advance = llvm::BasicBlock::Create(ctx, "mismatch_inline_vector_advance", f);
  llvm::BasicBlock* done = llvm::BasicBlock::Create(ctx, "mismatch_inline_vector_done", f);

  // The final vector load starts at byte_length - 16. When the range is not a
  // multiple of 16, this overlaps the preceding load and covers the tail
  // without an out-of-bounds access or a scalar cleanup loop.
  llvm::Value* last_start = b.CreateSub(
      byte_length, llvm::ConstantInt::get(i64, vector_bytes),
      "mismatch_inline_vector_last_start");
  b.CreateBr(head);

  // Compare one 16-byte window and reduce the per-byte comparison to a mask.
  b.SetInsertPoint(head);
  llvm::PHINode* pos = b.CreatePHI(i64, 2, "mismatch_inline_vector_pos");
  pos->addIncoming(llvm::ConstantInt::get(i64, 0), pred);
  llvm::Value* a_ptr = b.CreateGEP(i8, a_addr, pos, "mismatch_inline_vector_a_addr");
  llvm::Value* b_ptr = b.CreateGEP(i8, b_addr, pos, "mismatch_inline_vector_b_addr");
  llvm::Value* va = b.CreateAlignedLoad(vec_ty, a_ptr, llvm::Align(1),
                                        "mismatch_inline_vector_a");
  llvm::Value* vb = b.CreateAlignedLoad(vec_ty, b_ptr, llvm::Align(1),
                                        "mismatch_inline_vector_b");
  llvm::Value* byte_diff = b.CreateICmpNE(va, vb, "mismatch_inline_vector_diff");
  llvm::Value* mask = b.CreateBitCast(byte_diff, i16, "mismatch_inline_vector_mask");
  b.CreateCondBr(b.CreateICmpNE(mask, llvm::ConstantInt::get(i16, 0)), hit, matched);

  // Each bit in the mask represents one byte. cttz therefore gives the first
  // differing byte directly.
  b.SetInsertPoint(hit);
  llvm::Value* first_byte = b.CreateIntrinsic(llvm::Intrinsic::cttz, {i16},
      {mask, b.getInt1(true)}, nullptr, "mismatch_inline_vector_cttz");
  llvm::Value* byte_index = b.CreateAdd(pos, b.CreateZExt(first_byte, i64),
                                        "mismatch_inline_vector_byte_index");
  llvm::Value* element_index = b.CreateTrunc(b.CreateLShr(byte_index, scale), i32,
                                              "mismatch_inline_vector_element_index");
  b.CreateBr(done);

  // Reaching last_start means the entire byte range has been compared.
  b.SetInsertPoint(matched);
  b.CreateCondBr(b.CreateICmpEQ(pos, last_start), done, advance);

  // Advance normally when another full vector fits. Otherwise compare the
  // overlapping final window at last_start.
  b.SetInsertPoint(advance);
  llvm::Value* sequential = b.CreateAdd(
      pos, llvm::ConstantInt::get(i64, vector_bytes),
      "mismatch_inline_vector_sequential");
  llvm::Value* sequential_end = b.CreateAdd(
      sequential, llvm::ConstantInt::get(i64, vector_bytes));
  llvm::Value* next_pos = b.CreateSelect(b.CreateICmpULE(sequential_end, byte_length), sequential,
                                         last_start, "mismatch_inline_vector_next");
  pos->addIncoming(next_pos, advance);
  b.CreateBr(head);

  b.SetInsertPoint(done);
  llvm::PHINode* result = b.CreatePHI(i32, 2, "mismatch_inline_vector_result");
  result->addIncoming(element_index, hit);
  result->addIncoming(llvm::ConstantInt::getSigned(i32, -1), matched);
  return result;
}

// ---- lower_exact_arith ----
// Math.addExact/subtractExact/multiplyExact/incrementExact/decrementExact/negateExact
// llvm.s{sub,mul}.with.overflow, branch on the overflow bit to an
// uncommon_trap (Reason_intrinsic/Action_none) so the interpreter
// re-executes. Args are peeked (not popped) before the branch for the same
// deopt re-execution reason.
//
// increment/decrement/negate are unary in Java but all three reduce to the
// with-overflow intrinsic on a synthesized second operand: a+1, a-1, and 0-a
// respectively -- negation overflows exactly when a == MIN_VALUE, which is
// exactly when 0-a overflows the signed range, so ssub.with.overflow(0, a)
// detects it correctly without a separate check.
bool JeandleIntrinsicLowering::lower_exact_arith(vmIntrinsics::ID id,
                                                 llvm::Intrinsic::ID overflow_id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::LLVMContext& ctx = *_interp->_context;
  int cur_bci = _interp->_bytecodes.cur_bci();

  bool is_long = (id == vmIntrinsics::_addExactL ||
                  id == vmIntrinsics::_subtractExactL ||
                  id == vmIntrinsics::_multiplyExactL ||
                  id == vmIntrinsics::_incrementExactL ||
                  id == vmIntrinsics::_decrementExactL ||
                  id == vmIntrinsics::_negateExactL);
  bool unary = (id == vmIntrinsics::_incrementExactI || id == vmIntrinsics::_incrementExactL ||
                id == vmIntrinsics::_decrementExactI || id == vmIntrinsics::_decrementExactL ||
                id == vmIntrinsics::_negateExactI     || id == vmIntrinsics::_negateExactL);

  llvm::Type* ty = JeandleType::java2llvm(
      is_long ? BasicType::T_LONG : BasicType::T_INT, ctx);

  llvm::Value* arg1;
  llvm::Value* arg2;
  if (unary) {
    llvm::Value* a = _interp->_jvm->peek_value(0).value();
    bool is_negate = (id == vmIntrinsics::_negateExactI || id == vmIntrinsics::_negateExactL);
    if (is_negate) {
      arg1 = llvm::ConstantInt::get(ty, 0);
      arg2 = a;
    } else {
      arg1 = a;
      arg2 = llvm::ConstantInt::get(ty, 1);
    }
  } else {
    arg2 = _interp->_jvm->peek_value(0).value();
    arg1 = _interp->_jvm->peek_value(1).value();
  }

  llvm::Value* res = builder.CreateIntrinsic(overflow_id, {ty}, {arg1, arg2});
  llvm::Value* result   = builder.CreateExtractValue(res, 0);
  llvm::Value* overflow = builder.CreateExtractValue(res, 1);

  // vmIntrinsics::name_at(id) yields e.g. "_subtractExactI", matching the
  // addExactI/addExactL block-label convention used by this shared helper.
  const std::string pfx = "bci_" + std::to_string(cur_bci) + vmIntrinsics::name_at(id);
  llvm::BasicBlock* ok_bb = llvm::BasicBlock::Create(ctx, pfx + "_ok",       _interp->_llvm_func);
  llvm::BasicBlock* ov_bb = llvm::BasicBlock::Create(ctx, pfx + "_overflow", _interp->_llvm_func);

  llvm::MDNode* bwmd = llvm::MDBuilder(ctx).createBranchWeights(1, 9999);
  builder.CreateCondBr(overflow, ov_bb, ok_bb, bwmd);
  _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                         Deoptimization::Action_none, ov_bb);

  builder.SetInsertPoint(ok_bb);
  _interp->_block->set_tail_llvm_block(ok_bb);

  if (is_long) {
    _interp->_jvm->lpop();
    if (!unary) _interp->_jvm->lpop();
    _interp->_jvm->lpush(result);
  } else {
    _interp->_jvm->ipop();
    if (!unary) _interp->_jvm->ipop();
    _interp->_jvm->ipush(result);
  }
  return true;
}

// ---- lower_multiply_high ----
// Math.multiplyHigh(long,long) / Math.unsignedMultiplyHigh(long,long): the
// most significant 64 bits of the signed (resp. unsigned) 128-bit product of
// the two 64-bit operands. Sign/zero-extend both operands to i128, multiply,
// and shift right 64 -- the canonical wide-multiply idiom LLVM's instruction
// selection recognizes and lowers to a single hardware mul-high instruction
// (e.g. imulq/mulq on x86-64) rather than a real 128-bit multiply routine.
bool JeandleIntrinsicLowering::lower_multiply_high(vmIntrinsics::ID id) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  bool is_unsigned = (id == vmIntrinsics::_unsignedMultiplyHigh);

  llvm::Value* y = _interp->_jvm->lpop();
  llvm::Value* x = _interp->_jvm->lpop();

  llvm::Type* wide_ty = builder.getIntNTy(128);
  llvm::Value* x_wide = is_unsigned ? builder.CreateZExt(x, wide_ty) : builder.CreateSExt(x, wide_ty);
  llvm::Value* y_wide = is_unsigned ? builder.CreateZExt(y, wide_ty) : builder.CreateSExt(y, wide_ty);
  llvm::Value* product = builder.CreateMul(x_wide, y_wide);
  llvm::Value* high = builder.CreateLShr(product, 64);

  _interp->_jvm->lpush(builder.CreateTrunc(high, builder.getInt64Ty()));
  return true;
}

// ---- generate_guard ----
llvm::BasicBlock* JeandleIntrinsicLowering::generate_guard(
    llvm::Value* test, llvm::BasicBlock* slow_bb, float true_prob) {

  llvm::BasicBlock* control_bb = _interp->_ir_builder.GetInsertBlock();
  if (control_bb == nullptr) {
    return nullptr;
  }

  llvm::ConstantInt* constant_test = llvm::dyn_cast<llvm::ConstantInt>(test);
  if (constant_test != nullptr && constant_test->isZero()) {
    return nullptr;
  }

  // Build an if node and its projections.
  // If test is true we take the slow path, which we assume is uncommon.
  llvm::Function* function = control_bb->getParent();
  llvm::LLVMContext& ctx = function->getContext();
  llvm::BasicBlock* if_slow =
      llvm::BasicBlock::Create(ctx, "arraycopy_guard_slow", function);
  llvm::BasicBlock* if_fast =
      llvm::BasicBlock::Create(ctx, "arraycopy_guard_fast", function);

  llvm::IRBuilder<> builder(control_bb);
  llvm::BranchInst* guard = builder.CreateCondBr(test, if_slow, if_fast);
  assert(true_prob > 0.0f && true_prob < 1.0f,
         "branch probability must be in (0, 1)");
  constexpr uint32_t BranchWeightScale = 1000000;
  uint32_t true_weight = static_cast<uint32_t>(true_prob * BranchWeightScale);
  assert(true_weight > 0 && true_weight < BranchWeightScale,
         "branch probability must map to non-zero branch weights");
  uint32_t false_weight = BranchWeightScale - true_weight;
  llvm::MDBuilder mdb(ctx);
  guard->setMetadata(llvm::LLVMContext::MD_prof,
                     mdb.createBranchWeights(true_weight, false_weight));

  llvm::IRBuilder<> slow_builder(if_slow);
  if (slow_bb != nullptr) {
    slow_builder.CreateBr(slow_bb);
  }

  _interp->_ir_builder.SetInsertPoint(if_fast);
  return if_slow;
}

llvm::BasicBlock* JeandleIntrinsicLowering::generate_fair_guard(
    llvm::Value* test, llvm::BasicBlock* region_bb) {
  return generate_guard(test, region_bb, PROB_FAIR);
}

// C2's generate_slow_guard(): a guard whose taken edge is strongly unlikely.
llvm::BasicBlock* JeandleIntrinsicLowering::generate_slow_guard(
    llvm::Value* test, llvm::BasicBlock* slow_bb) {
  return generate_guard(test, slow_bb, PROB_UNLIKELY_MAG(3));
}

// Match C2 LibraryCallKit::generate_virtual_guard().  The receiver Klass's
// vtable entry must still point at the intrinsic target method; otherwise an
// overriding implementation must execute through the normal clone path.
llvm::BasicBlock* JeandleIntrinsicLowering::generate_virtual_guard(
    llvm::Value* obj_klass, llvm::BasicBlock* slow_region) {
  assert(_target != nullptr && !_target->is_static(),
         "virtual guard requires an instance target");

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::PointerType* c_heap_ptr_ty = llvm::PointerType::get(
      *_interp->_context, llvm::jeandle::AddrSpace::CHeapAddrSpace);

  ciMethod* method = const_cast<ciMethod*>(_target);
  const int vtable_index = method->vtable_index();
  assert(vtable_index >= 0 ||
         vtable_index == Method::nonvirtual_vtable_index,
         "bad vtable index %d", vtable_index);

  const int entry_offset =
      in_bytes(Klass::vtable_start_offset()) +
      vtable_index * vtableEntry::size_in_bytes() +
      in_bytes(vtableEntry::method_offset());
  llvm::Value* entry_addr = builder.CreateInBoundsGEP(
      builder.getInt8Ty(), obj_klass, builder.getInt32(entry_offset),
      "clone.vtable_entry_addr");
  llvm::LoadInst* target_method = builder.CreateLoad(
      c_heap_ptr_ty, entry_addr, "clone.vtable_target_method");
  target_method->setAtomic(llvm::AtomicOrdering::Unordered);

  llvm::Value* expected_method = builder.CreateIntToPtr(
      builder.getInt64(reinterpret_cast<intptr_t>(method->constant_encoding())),
      c_heap_ptr_ty, "clone.expected_method");
  llvm::Value* mismatch = builder.CreateICmpNE(
      target_method, expected_method, "clone.virtual_target_mismatch");
  return generate_slow_guard(mismatch, slow_region);
}

// Match C2 LibraryCallKit::generate_access_flags_guard().  A set of modifier
// bits keeps the intrinsic fast path; any mismatch is appended to the shared
// slow region.
llvm::BasicBlock* JeandleIntrinsicLowering::generate_access_flags_guard(
    llvm::Value* klass, int modifier_mask, int modifier_bits,
    llvm::BasicBlock* region) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Value* flags_addr = builder.CreateInBoundsGEP(
      builder.getInt8Ty(), klass,
      builder.getInt32(in_bytes(Klass::access_flags_offset())),
      "access_flags_guard.addr");
  llvm::LoadInst* flags = builder.CreateLoad(
      builder.getInt32Ty(), flags_addr, "access_flags_guard.flags");
  flags->setAtomic(llvm::AtomicOrdering::Unordered);
  llvm::Value* masked = builder.CreateAnd(
      flags, builder.getInt32(modifier_mask), "access_flags_guard.masked");
  llvm::Value* mismatch = builder.CreateICmpNE(
      masked, builder.getInt32(modifier_bits),
      "access_flags_guard.mismatch");
  return generate_fair_guard(mismatch, region);
}

void JeandleIntrinsicLowering::generate_negative_guard(
    llvm::Value* index, llvm::BasicBlock* slow_bb) {

  llvm::BasicBlock* control_bb = _interp->_ir_builder.GetInsertBlock();
  if (control_bb == nullptr) {
    return;
  }

  llvm::ConstantInt* constant_index = llvm::dyn_cast<llvm::ConstantInt>(index);
  if (constant_index != nullptr && constant_index->getSExtValue() >= 0) {
    return;
  }

  // TODO: Match C2 more closely by consulting LLVM range information here.
  // C2 skips this guard when _gvn.type(index)->higher_equal(TypeInt::POS).
  // Jeandle currently only folds constant non-negative indexes at lowering
  // time; later LLVM passes may still remove the generated compare.
  llvm::IRBuilder<> builder(control_bb);
  llvm::Value* is_negative = builder.CreateICmpSLT(
      index, builder.getInt32(0), "arraycopy_index_is_negative");
  llvm::BasicBlock* slow_control =
      generate_guard(is_negative, slow_bb, PROB_MIN);
  if (slow_control != nullptr) {
    // C2 creates CastII(index, TypeInt::POS) on the fast path. Materialize the
    // equivalent LLVM fact so later optimization can use the guarded range.
    llvm::IRBuilder<> fast_builder(_interp->_ir_builder.GetInsertBlock());
    llvm::Value* non_negative =
        fast_builder.CreateNot(is_negative, "arraycopy_index_non_negative");
    fast_builder.CreateIntrinsic(llvm::Intrinsic::assume, {}, {non_negative});
    _interp->_ir_builder.SetInsertPoint(fast_builder.GetInsertBlock());
  }
}

void JeandleIntrinsicLowering::generate_limit_guard(
    llvm::Value* offset, llvm::Value* copy_length,
    llvm::Value* array_length, llvm::BasicBlock* slow_bb) {
  llvm::BasicBlock* control_bb = _interp->_ir_builder.GetInsertBlock();
  if (control_bb == nullptr) {
    return;
  }

  llvm::ConstantInt* constant_offset = llvm::dyn_cast<llvm::ConstantInt>(offset);
  bool zero_offset = constant_offset !=nullptr && constant_offset->isZero();
  // TODO: Match C2's subseq_length->eqv_uncast(array_length). This currently
  // only catches exact SSA value identity; Jeandle does not yet strip
  // control-dependent integer range casts/assumes like C2 Node::uncast().
  if (zero_offset && copy_length == array_length) {
    return;
  }

  llvm::IRBuilder<> builder(control_bb);
  llvm::Value* last = copy_length;
  if (!zero_offset) {
    last = builder.CreateAdd(copy_length, offset, "arraycopy_end");
  }
  llvm::Value* is_over = builder.CreateICmpULT( array_length, last, "arraycopy_over");
  generate_guard(is_over, slow_bb, PROB_MIN);
}

// ---- generate_array_guard_common ----
// TODO: Add C2-like speculative/profiled array guards before this point, so
// weak Object-typed arraycopy sites can avoid repeated runtime klass loads.
llvm::BasicBlock* JeandleIntrinsicLowering::generate_array_guard_common(
    llvm::Value* klass, llvm::BasicBlock* region_bb,
    bool obj_array, bool not_array) {

  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::BasicBlock* control_bb = builder.GetInsertBlock();
  if (control_bb == nullptr) {
    return nullptr;
  }

  jint layout_con = Klass::_lh_neutral_value;
  llvm::Value* layout_val = _interp->get_layout_helper(klass, layout_con);
  if (layout_val == nullptr) {
    bool query = obj_array
        ? Klass::layout_helper_is_objArray(layout_con)
        : Klass::layout_helper_is_array(layout_con);
    if (query == not_array) {
      return nullptr;
    } else {
      llvm::BasicBlock* always_branch = control_bb;
      if (region_bb != nullptr) {
        builder.CreateBr(region_bb);
      }
      // Match C2 generate_array_guard_common(): this is an always-taken guard
      // edge, so there is no fast-control continuation.
      builder.ClearInsertionPoint();
      return always_branch;
    }
  }

  llvm::Value* limit = obj_array
      ? builder.getInt32(static_cast<int>(Klass::_lh_array_tag_type_value
                                          << Klass::_lh_array_tag_shift))
      : builder.getInt32(Klass::_lh_neutral_value);
  llvm::Value* bol =
      builder.CreateICmpSLT(layout_val, limit,
                            obj_array ? "arraycopy_is_obj_array"
                                      : "arraycopy_is_array");
  if (not_array)
    bol = builder.CreateNot(bol, "arraycopy_guard_not");
  return generate_fair_guard(bol, region_bb);
}

// ---- lower_arraycopy ----
bool JeandleIntrinsicLowering::lower_arraycopy() {
  assert(_target->is_static(), "System.arraycopy is static");
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;
  llvm::Function* f = _interp->_llvm_func;

  // Get the arguments.
  llvm::Value* src = _interp->_jvm->peek_value(4).value();
  llvm::Value* src_offset = _interp->_jvm->peek_value(3).value();
  llvm::Value* dest = _interp->_jvm->peek_value(2).value();
  llvm::Value* dest_offset = _interp->_jvm->peek_value(1).value();
  llvm::Value* length = _interp->_jvm->peek_value(0).value();

  // The following tests must be performed
  // (1) src and dest are arrays.
  // (2) src and dest arrays must have elements of the same BasicType
  // (3) src and dest must not be null.
  // (4) src_offset must not be negative.
  // (5) dest_offset must not be negative.
  // (6) length must not be negative.
  // (7) src_offset + length must not exceed length of src.
  // (8) dest_offset + length must not exceed length of dest.
  // (9) each element of an oop array must be assignable

  // (3) src and dest must not be null.
  // always do this here because we need the JVM state for uncommon traps
  _interp->null_check(src);
  _interp->null_check(dest);

  // TODO: Add C2's !can_emit_guards follow-up:
  //   alloc = tightly_coupled_allocation(dest);
  // after the mandatory null checks. Jeandle does not currently rediscover a
  // tightly allocated destination when guard emission is disabled, so the later
  // validated arraycopy pseudo node cannot use that allocation coupling yet.

  bool validated = false;
  bool negative_length_guard_generated = false;

  // TODO: Add speculative_type_not_null + maybe_cast_profiled_obj-style guards
  // to turn hot Object-typed sources and destinations into precise array types
  // before creating the validated arraycopy pseudo node.

  // TODO: Match C2s full admission/type-narrowing logic here: honor
  // can_emit_guards/tightly_coupled_allocation and the !src->is_top() /
  // !dest->is_top() reachability checks before entering the validated
  // guard-admission path. Jeandle does not currently model C2 top/dead-control
  // values at this lowering point, so it relies on LLVM CFG cleanup after
  // emitting guards.

  if (!_interp->too_many_traps(const_cast<ciMethod*>(_interp->_method),
                               _interp->_bytecodes.cur_bci(),
                               Deoptimization::Reason_intrinsic)) {
    // validate arguments: enables transformation the ArrayCopyNode
    validated = true;

    llvm::BasicBlock* slow_bb = llvm::BasicBlock::Create(ctx, "arraycopy_slow", f);
    _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                           Deoptimization::Action_make_not_entrant, slow_bb);

    // (1) src and dest are arrays.
    generate_non_array_guard(_interp->load_object_klass(src), slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }
    generate_non_array_guard(_interp->load_object_klass(dest), slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }
    // (2) src and dest arrays must have elements of the same BasicType:
    // completed by CopySpecialization, like C2 defers this to Ideal/macro
    // expansion.

    // (4) src_offset must not be negative.
    generate_negative_guard(src_offset, slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }

    // (5) dest_offset must not be negative.
    generate_negative_guard(dest_offset, slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }

    // (7) src_offset + length must not exceed length of src.
    generate_limit_guard(
        src_offset, length,
        _interp->call_java_op("jeandle.arraylength", {src}), slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }

    // (8) dest_offset + length must not exceed length of dest.
    generate_limit_guard(
        dest_offset, length,
        _interp->call_java_op("jeandle.arraylength", {dest}), slow_bb);
    if (b.GetInsertBlock() == nullptr) {
      _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
      return true;
    }

    // (6) length must not be negative.
    // This is also checked during arraycopy expansion, but C2 checks it here as
    // well when Escape Analysis can eliminate the ArrayCopyNode.
    if (JeandleDoPEA) {
      generate_negative_guard(length, slow_bb);
      negative_length_guard_generated = true;
      if (b.GetInsertBlock() == nullptr) {
        _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
        return true;
      }
    }

    // (9) each element of an oop array must be assignable.
    // Mirrors C2 gen_subtype_check(src, dest_klass): if the source array Klass
    // is not a subtype of the destination array Klass, the failure edge joins
    // the shared intrinsic slow/deoptimization path. This intentionally
    // validates only the no-checkcast ArrayCopyNode shape; C2's checkcast stub
    // path belongs to non-validated/generic macro expansion.
    if (src != dest) {
      llvm::Value* dest_klass = _interp->load_object_klass(dest);
      llvm::Value* is_instance = _interp->call_java_op(
          "jeandle.instanceof", {dest_klass, src});
      llvm::Value* not_instance = b.CreateICmpEQ(
          is_instance, b.getInt32(0), "arraycopy_not_instance");
      generate_guard(not_instance, slow_bb, PROB_MIN);
    }
    // TODO: JavaType can sharpen values from dominating jeandle.instanceof guards,
    // but this guard tests a dynamically loaded dest_klass. The current analysis
    //  cannot propagate the abstract Klass type of that value on the successful path,
    // so it cannot yet reproduce C2's CheckCastPPNode type narrowing.
  }

  // C2 checks stopped() here before creating ArrayCopyNode::make(). Jeandle has
  // no top control node; a null insertion block is the corresponding stopped
  // state at this lowering point.
  if (b.GetInsertBlock() == nullptr) {
    return true;
  }

  _interp->_block->set_tail_llvm_block(b.GetInsertBlock());
  _interp->_jvm->ipop(); // length
  _interp->_jvm->ipop(); // destPos
  _interp->_jvm->apop(); // dest
  _interp->_jvm->ipop(); // srcPos
  _interp->_jvm->apop(); // src

  // jeandle.copy uses native-width integer arguments.  Keep the Java
  // int semantics at the lowering boundary by sign-extending the values;
  // this preserves negative values for the slow/deoptimization path while
  // legal non-negative offsets and lengths retain their value.
  llvm::Value* src_offset_x = b.CreateSExt(
      src_offset, b.getInt64Ty(), "arraycopy.src_offset_x");
  llvm::Value* dest_offset_x = b.CreateSExt(
      dest_offset, b.getInt64Ty(), "arraycopy.dest_offset_x");
  llvm::Value* length_x = b.CreateSExt(
      length, b.getInt64Ty(), "arraycopy.length_x");
  llvm::Value* src_length_x = b.CreateSExt(
      _interp->call_java_op("jeandle.arraylength", {src}), b.getInt64Ty(),
      "arraycopy.src_length_x");
  llvm::Value* dest_length_x = b.CreateSExt(
      _interp->call_java_op("jeandle.arraylength", {dest}), b.getInt64Ty(),
      "arraycopy.dest_length_x");

  // The pseudo call is the Jeandle equivalent of C2 ArrayCopyNode::make(). It is
  // created after guard admission, and the validated attribute corresponds
  // to C2 ac->set_arraycopy(validated).
  llvm::Function* copy_callee = m.getFunction("jeandle.copy");
  assert(copy_callee != nullptr,
         "jeandle.copy must be declared in template.ll");
  static constexpr CallSiteAttributeMetadata arraycopy_attrs = {
      CTRL_NEEDS_EXCEPTION_EDGE,
      MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
  llvm::CallBase* arraycopy_call = emit_callsite(
      copy_callee, llvm::CallingConv::Hotspot_JIT,
      {src, src_offset_x, dest, dest_offset_x, length_x,
       _interp->load_object_klass(src), _interp->load_object_klass(dest),
       src_length_x, dest_length_x},
      arraycopy_attrs);
  arraycopy_call->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyKind,
      llvm::jeandle::Attribute::CopyKindArrayCopy));
  if (validated) {
    arraycopy_call->addFnAttr(llvm::Attribute::get(
        ctx, llvm::jeandle::Attribute::ValidatedCopy));
  }
  if (negative_length_guard_generated) {
    arraycopy_call->addFnAttr(llvm::Attribute::get(
        ctx, llvm::jeandle::Attribute::CopyNegativeLengthGuard));
  }
  return true;
}

// StringUTF16 trusted single-code-unit access. Its byte[] backing stores
// UTF-16 code units in native-endian order, matching the target data layout.
// Keep the element access as i16 so LLVM can fold the two-byte element scale
// into the target load/store addressing mode (for example, AArch64's
// ldrh/strh [base, index, sxtw #1]).
bool JeandleIntrinsicLowering::lower_string_char_access(bool is_store) {
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Type* i8 = b.getInt8Ty();
  llvm::Type* i16 = b.getInt16Ty();

  llvm::Value* array = _interp->_jvm->peek_value(is_store ? 2 : 1).value();
  llvm::Value* index = _interp->_jvm->peek_value(is_store ? 1 : 0).value();

  assert(arrayOopDesc::base_offset_in_bytes(T_CHAR) == arrayOopDesc::base_offset_in_bytes(T_BYTE),
         "byte[] and char[] bases must agree");
  assert(type2aelembytes(T_CHAR) == type2aelembytes(T_BYTE) * 2,
         "char[] scale must be twice byte[] scale");

  _interp->null_check(array);

  if (is_store) {
    llvm::Value* data = b.CreateInBoundsGEP(
        i8, array, b.getInt32(arrayOopDesc::base_offset_in_bytes(T_BYTE)),
        "string_putchar_data");
    llvm::Value* addr = b.CreateInBoundsGEP(
        i16, data, index,
        "string_putchar_addr");

    llvm::Value* ch = _interp->_jvm->peek_value(0).value();
    llvm::Value* ch16 = b.CreateTrunc(ch, i16, "string_putchar_value");
    llvm::StoreInst* store = b.CreateStore(ch16, addr);
    store->setAlignment(llvm::Align(2));
    store->setAtomic(llvm::AtomicOrdering::Unordered);

    _interp->_jvm->ipop(); // c
    _interp->_jvm->ipop(); // index
    _interp->_jvm->apop(); // value
  } else {
    llvm::CallInst* loaded = _interp->call_java_op("jeandle.string_getchar", {array, index});
    loaded->setDoesNotThrow();
    const CallSiteAttributeMetadata attrs = {CTRL_NONE, MEM_READ};
    annotate_call(loaded, attrs);
    apply_memory_attr(loaded, attrs);
    llvm::Value* result = b.CreateZExt(
        loaded, b.getInt32Ty(), "string_getchar_result_i32");

    _interp->_jvm->ipop(); // index
    _interp->_jvm->apop(); // value
    _interp->_jvm->ipush(result);
  }
  return true;
}

//------------------------emit_clone_copy--------------------------------

// Jeandle LLVM IR counterpart of C2 BarrierSetC2::clone().
void JeandleIntrinsicLowering::emit_clone_copy(llvm::Value* src_base,
                                              llvm::Value* dst_base,
                                              llvm::Value* size_bytes,
                                              bool is_array) {
  llvm::IRBuilder<>& builder = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;
  llvm::LLVMContext& ctx = builder.getContext();
  assert(size_bytes != nullptr, "clone size must be available");

  // Match C2's TypeX arithmetic in native address width. The shared copy
  // pseudo-op also uses i64 arguments, so large array clone sizes are kept
  // intact instead of being truncated at the call boundary.
  llvm::Value* size_bytes_x = size_bytes;
  if (!size_bytes->getType()->isIntegerTy(64)) {
    assert(size_bytes->getType()->isIntegerTy(32),
           "clone size must be i32 or i64");
    size_bytes_x = builder.CreateSExt(size_bytes, builder.getInt64Ty(),
                                      "clone.size_bytes_x");
  }

  llvm::PointerType* c_heap_ptr_ty =
      llvm::PointerType::get(ctx, llvm::jeandle::AddrSpace::CHeapAddrSpace);

  // Match BarrierSetC2::clone(): copy the payload in double-words.
  int base_offset = clone_payload_base_offset(is_array);
  llvm::Value* offset = builder.getInt64(base_offset);
  llvm::Value* payload_bytes = builder.CreateSub(
      size_bytes_x, offset, "clone.payload_bytes");
  if (is_array) {
    // Array size excludes object-alignment padding, so round the payload up
    // before converting it to double-words.
    payload_bytes = builder.CreateAdd(
        payload_bytes, builder.getInt64(BytesPerLong - 1),
        "clone.rounded_payload_bytes");
  }
  llvm::Value* payload_long_count = builder.CreateLShr(
      payload_bytes, builder.getInt64(LogBytesPerLong),
      "clone.payload_long_count");
  llvm::Function* copy_callee = m.getFunction("jeandle.copy");
  assert(copy_callee != nullptr,
         "jeandle.copy must be declared in template.ll");
  static constexpr CallSiteAttributeMetadata clone_attrs = {
      CTRL_MAY_DEOPT, MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
  llvm::CallBase* copy = emit_callsite(
      copy_callee, llvm::CallingConv::Hotspot_JIT,
      {src_base, offset, dst_base, offset, payload_long_count,
       llvm::ConstantPointerNull::get(c_heap_ptr_ty),
       llvm::ConstantPointerNull::get(c_heap_ptr_ty), size_bytes_x, size_bytes_x},
      clone_attrs);
  RETURN_VOID_ON_JEANDLE_ERROR();
  // Instance and raw-array payload clones use byte offsets and a jlong count,
  // unlike ordinary arraycopy's element indices. The last two operands carry
  // object byte sizes; expansion does not interpret them as array lengths.
  copy->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyKind,
      is_array ? llvm::jeandle::Attribute::CopyKindCloneArray
               : llvm::jeandle::Attribute::CopyKindCloneInstance));
  copy->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyTightlyCoupledAllocation));
}

//------------------------clone_copying-----------------------------------
// Helper function for lower_object_clone.

// Jeandle counterpart of C2 LibraryCallKit::copy_to_clone().
//
// C2 completes allocation initialization with access_clone() and a publication
// barrier. Jeandle retains clone-array/clone-instance operations for PEA and
// CopySpecialization. The latter can transfer array initialization to a
// proven complete, uninterrupted payload copy before expanding the operation.
void JeandleIntrinsicLowering::copy_clone_payload(llvm::Value* obj,
                                                 llvm::Value* alloc_obj,
                                                 llvm::Value* obj_size,
                                                 bool is_array) {
  assert(obj_size != nullptr, "clone size must be available");

  emit_clone_copy(obj, alloc_obj, obj_size, is_array);
  RETURN_VOID_ON_JEANDLE_ERROR();

}

// Follow C2 LibraryCallKit::inline_native_clone() control order. LLVM control
// edges carry Jeandle's memory and I/O state, so only the result value needs an
// explicit PHI at the final merge.
bool JeandleIntrinsicLowering::lower_object_clone() {
  assert(!_target->is_static(), "Object.clone must be an instance method");

  const Bytecodes::Code bc = _interp->_bytecodes.cur_bc_raw();
  ciKlass* declared_holder =
      _interp->_bytecodes.get_declared_method_holder();

  // C2 passes call_does_dispatch through LibraryIntrinsic::is_virtual().
  // Besides statically bound calls, C2 treats Object methods invoked on
  // arrays as monomorphic because arrays cannot override them. Array clone
  // bytecodes retain the array type as their declared holder, so preserve
  // that distinction while expanding the intrinsic.
  const bool is_virtual =
      bc == Bytecodes::_invokevirtual &&
      !_target->can_be_statically_bound() &&
      (declared_holder == nullptr || !declared_holder->is_array_klass());

  JeandlePreserveReexecuteState reexecute_scope(_interp);
  _interp->_should_reexecute = true;

  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;
  llvm::Function* f = _interp->_llvm_func;

  llvm::PointerType* java_heap_ptr_ty = llvm::PointerType::get(
      ctx, llvm::jeandle::AddrSpace::JavaHeapAddrSpace);

  // invoke() has already performed C2's null_check_receiver(). Keep the
  // receiver on the JVM stack until every deoptimizing clone operation has
  // captured its reexecute state.
  llvm::Value* obj = _interp->_jvm->raw_peek(0).value();

  // TODO: Match C2's speculative instance-clone narrowing here. Jeandle does
  // not yet expose speculative receiver types or maybe_cast_profiled_obj().

  // C2 MemBarCPUOrder prevents compiler reordering but has no AArch64 machine
  // instruction. LLVM singlethread scope provides the same compiler-only fence.
  llvm::jeandle::createMemoryBarrier(
      b, llvm::jeandle::MemoryBarrierKind::CloneSource, obj);

  llvm::BasicBlock* result_bb =
      llvm::BasicBlock::Create(ctx, "clone_result", f);
  llvm::SmallVector<llvm::Value*, 4> result_values;
  llvm::SmallVector<llvm::BasicBlock*, 4> result_controls;

  llvm::Value* obj_klass =
      _interp->load_object_klass(obj);

  // C2 generate_array_guard(obj_klass, nullptr) returns the array projection
  // while leaving the builder on the instance projection.
  llvm::BasicBlock* array_control = generate_array_guard(obj_klass, nullptr);
  {
    // This only restores the LLVM IRBuilder insertion point. Unlike C2's
    // PreserveJVMState, it does not save control, memory, I/O, or the JVM
    // stack/map.
    llvm::IRBuilderBase::InsertPointGuard preserve_control(b);
    if (array_control != nullptr) {
      b.SetInsertPoint(array_control);
      llvm::Value* obj_length =
          _interp->emit_array_length(obj);
      llvm::Value* array_size = nullptr;
      // Keep initialized storage through PEA. CopySpecialization can transfer
      // initialization to a complete copy after proving no intervening
      // safepoint or observation; the slow allocator retains its own protocol.
      llvm::InvokeInst* alloc_obj = _interp->emit_jeandle_newarray(
          obj_klass, obj_length, &array_size,
          true /* deoptimize_on_exception */);
      RETURN_ON_JEANDLE_ERROR(true);

      // Jeandle currently supports Serial and G1. Both use C2's card-table
      // barrier-set rule for this tightly-coupled oop-array clone.
      if (copy_requires_gc_barriers(
              true /* tightly_coupled_alloc */, T_OBJECT)) {
        llvm::BasicBlock* obj_array_control =
            generate_objArray_guard(obj_klass, nullptr);

        if (obj_array_control != nullptr) {
          // This only restores the LLVM IRBuilder insertion point. Unlike C2's
          // PreserveJVMState, it does not save control, memory, I/O, or the JVM
          // stack/map.
          llvm::IRBuilderBase::InsertPointGuard preserve_control(b);
          b.SetInsertPoint(obj_array_control);
          // Clones are always tightly coupled. Reuse the phase-1 JavaOp
          // declaration so its ABI stays in sync with template.ll. The
          // ArrayCopyNode is created with may_throw=true in C2, and its slow
          // path retains the exception projection. Keep the same exception
          // and deoptimization state on the Jeandle pseudo call.
          llvm::Value* obj_length_x = b.CreateSExt(
              obj_length, b.getInt64Ty(), "clone.object_array_length_x");
          static constexpr CallSiteAttributeMetadata clone_arraycopy_attrs = {
              CTRL_MAY_DEOPT | CTRL_NEEDS_EXCEPTION_EDGE |
                  CTRL_DEOPT_ON_EXCEPTION,
              MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
          llvm::CallBase* ac = emit_callsite(
              m.getFunction("jeandle.copy"),
              llvm::CallingConv::Hotspot_JIT,
              {obj, b.getInt64(0), alloc_obj, b.getInt64(0),
               obj_length_x, obj_klass, obj_klass, obj_length_x,
               obj_length_x},
              clone_arraycopy_attrs, false /* is_gc_leaf_entry */);
          RETURN_ON_JEANDLE_ERROR(true);
          ac->addFnAttr(llvm::Attribute::get(
              ctx, llvm::jeandle::Attribute::CopyKind,
              llvm::jeandle::Attribute::CopyKindCloneReferenceArray));
          ac->addFnAttr(llvm::Attribute::get(
              ctx, llvm::jeandle::Attribute::CopyNegativeLengthGuard));
          ac->addFnAttr(llvm::Attribute::get(
              ctx,
              llvm::jeandle::Attribute::CopyTightlyCoupledAllocation));

          // Present the results of the object-array copy.
          llvm::BasicBlock* obj_array_result_control = b.GetInsertBlock();
          b.CreateBr(result_bb);
          result_values.push_back(alloc_obj);
          result_controls.push_back(obj_array_result_control);
        }
      }

      // Otherwise, there are no barriers to worry about.
      // (We can dispense with card marks if we know the allocation
      // comes out of eden (TLAB)... In fact, ReduceInitialCardMarks
      // causes the non-eden paths to take compensating steps to
      // simulate a fresh allocation, so that no further
      // card marks are required in compiled code to initialize
      // the object.)
      if (b.GetInsertBlock() != nullptr) {
        copy_clone_payload(obj, alloc_obj, array_size, true /* is_array */);
        RETURN_ON_JEANDLE_ERROR(true);

        // Present the results of the array copy.
        llvm::BasicBlock* array_result_control = b.GetInsertBlock();
        b.CreateBr(result_bb);
        result_values.push_back(alloc_obj);
        result_controls.push_back(array_result_control);
      }
    }
  }

  // Accumulate instance guard failures in the same slow region as C2. A
  // virtual-target mismatch reaches emit_java_call() below, which emits
  // a dynamic Java call so that an overriding clone() is invoked.
  llvm::BasicBlock* slow_region =
      llvm::BasicBlock::Create(ctx, "clone_slow", f, result_bb);
  if (b.GetInsertBlock() != nullptr) {
    if (is_virtual) {
      generate_virtual_guard(obj_klass, slow_region);
    }

    generate_access_flags_guard(
        obj_klass, JVM_ACC_IS_CLONEABLE_FAST | JVM_ACC_HAS_FINALIZER,
        JVM_ACC_IS_CLONEABLE_FAST, slow_region);
  }

  if (b.GetInsertBlock() != nullptr) {
    // It's an instance, and it passed the slow-path tests. This is C2's
    // _instance_path: allocate an object of the guarded Klass, copy its
    // instance payload, and join the fast result with the other clone paths.
    // new_instance() carries deoptimize_on_exception so allocation failures
    // reexecute Object.clone, matching C2's PreserveJVMState contract.
    llvm::Value* obj_size = nullptr;
    // TODO: Extend instance allocation with deferred publication so copy or
    // PEA replay owns the fast path's AllocationInit. Elide zeroing only with
    // complete field initialization and GC-safe PEA-retained allocations.
    llvm::InvokeInst* alloc_obj = _interp->new_instance(
        obj_klass, nullptr, &obj_size,
        true /* deoptimize_on_exception */);
    RETURN_ON_JEANDLE_ERROR(true);

    if (b.GetInsertBlock() != nullptr) {
      copy_clone_payload(obj, alloc_obj, obj_size, false /* is_array */);
      RETURN_ON_JEANDLE_ERROR(true);

      llvm::BasicBlock* instance_result_control = b.GetInsertBlock();
      b.CreateBr(result_bb);
      result_values.push_back(alloc_obj);
      result_controls.push_back(instance_result_control);
    }
  }

  // Generate code for the slow case. We make a call to clone().
  if (!llvm::pred_empty(slow_region)) {
    b.SetInsertPoint(slow_region);
    // An override is an ordinary Java call: it may return null or throw after
    // side effects. Consume its receiver and use call state so deoptimization
    // and exception dispatch never execute the override a second time.
    JeandlePreserveReexecuteState slow_reexecute_scope(_interp);
    _interp->_should_reexecute = false;
    _interp->_jvm->apop();
    llvm::CallBase* slow_result = _interp->emit_java_call(
        const_cast<ciMethod*>(_target), declared_holder, _target->signature(),
        {obj}, /*has_receiver=*/true, /*is_method_handle_invoke=*/false, bc,
        /*call_does_dispatch=*/is_virtual,
        /*deoptimize_on_exception=*/false,
        /*result_is_non_null=*/!is_virtual);
    _interp->_jvm->apush(obj);
    RETURN_ON_JEANDLE_ERROR(true);

    // The builder insertion point comes from emit_java_call().
    // Present the results of the slow call.
    llvm::BasicBlock* slow_call_control = b.GetInsertBlock();
    b.CreateBr(result_bb);
    result_values.push_back(slow_result);
    result_controls.push_back(slow_call_control);
  } else {
    slow_region->eraseFromParent();
  }

  assert(!result_values.empty(), "clone must have a live result path");
  b.SetInsertPoint(result_bb);
  llvm::PHINode* result = b.CreatePHI(
      java_heap_ptr_ty, result_values.size(), "clone_result_value");
  for (size_t i = 0; i < result_values.size(); ++i) {
    result->addIncoming(result_values[i], result_controls[i]);
  }

  // C2 also merges result_i_o and result_mem. LLVM's side-effecting control
  // flow already merges those states at result_bb.
  _interp->_block->set_tail_llvm_block(result_bb);
  _interp->_jvm->apop();
  _interp->_jvm->apush(result);
  return true;
}

// public static <T,U> T[] java.util.Arrays.copyOf(
//     U[] original, int newLength, Class<? extends T[]> newType);
// public static <T,U> T[] java.util.Arrays.copyOfRange(
//     U[] original, int from, int to, Class<? extends T[]> newType);
bool JeandleIntrinsicLowering::lower_arrays_copy_of(bool is_copy_of_range) {
  if (_interp->too_many_traps(_interp->_method,
                              _interp->_bytecodes.cur_bci(),
                              Deoptimization::Reason_intrinsic)) {
    return false;
  }

  assert(_target->is_static(), "Arrays.copyOf[Range] must be static");
  JeandlePreserveReexecuteState reexecute_scope(_interp);
  _interp->_should_reexecute = true;
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;
  llvm::Function* f = _interp->_llvm_func;

  // Get the arguments.
  llvm::Value* original =
      _interp->_jvm->raw_peek(is_copy_of_range ? 3 : 2).value();
  llvm::Value* start = is_copy_of_range
      ? _interp->_jvm->raw_peek(2).value()
      : b.getInt32(0);
  llvm::Value* end = _interp->_jvm->raw_peek(1).value();
  llvm::Value* array_type_mirror = _interp->_jvm->raw_peek(0).value();

  // Keep the original arguments on the JVM stack until allocation and the
  // copy pseudo call have captured the reexecute state.
  _interp->null_check(array_type_mirror);
  _interp->null_check(original);

  llvm::Value* orig_length = _interp->emit_array_length(original);
  llvm::Value* klass_node = _interp->call_java_op(
      "jeandle.load_mirror_klass", {array_type_mirror});
  _interp->null_check(klass_node);

  llvm::BasicBlock* bailout =
      llvm::BasicBlock::Create(ctx, "copyof_bailout", f);

  // Despite the generic Java signature, newType can be a primitive class or
  // a primitive-array class. Only reference-array destinations are handled by
  // this intrinsic; all other mirrors reexecute the Java implementation.
  generate_non_objArray_guard(klass_node, bailout);
  if (b.GetInsertBlock() == nullptr) {
    _interp->_block->set(JeandleBasicBlock::always_uncommon_trap);
    return true;
  }

  // Bail out if either start or end is negative.
  generate_negative_guard(start, bailout);
  generate_negative_guard(end, bailout);

  llvm::Value* length = end;
  if (is_copy_of_range) {
    length = b.CreateSub(end, start, "copyof.length");
  }

  // If start > end, Java must throw IllegalArgumentException. Reexecute the
  // Java method instead of allowing new_array to throw NegativeArraySizeException.
  generate_negative_guard(length, bailout);

  // start > original.length is an ArrayIndexOutOfBoundsException in the Java
  // implementation and must also be handled by reexecution.
  llvm::Value* orig_tail =
      b.CreateSub(orig_length, start, "copyof.original_tail");
  generate_negative_guard(orig_tail, bailout);

  // All failed guards above merge at bailout, matching C2's RegionNode.
  if (!llvm::pred_empty(bailout)) {
    _interp->uncommon_trap(Deoptimization::Reason_intrinsic,
                           Deoptimization::Action_maybe_recompile,
                           bailout);
  } else {
    bailout->eraseFromParent();
  }

  // The number copied can be smaller than the requested result length; the
  // allocation's normal zeroing supplies null padding for the remainder.
  llvm::Value* tail_is_shorter = b.CreateICmpSLT(
      orig_tail, length, "copyof.tail_is_shorter");
  llvm::Value* moved = b.CreateSelect(
      tail_is_shorter, orig_tail, length, "copyof.moved");

  // TODO: Match C2's singleton target-Klass check and
  // maybe_cast_profiled_obj()-style speculative narrowing of original before
  // generating this subtype check.
  llvm::Value* src_klass = _interp->load_object_klass(original);
  bool validated = false;
  if (!_interp->too_many_traps(_interp->_method,
                              _interp->_bytecodes.cur_bci(),
                              Deoptimization::Reason_class_check)) {
    llvm::BasicBlock* class_check =
        llvm::BasicBlock::Create(ctx, "copyof_class_check", f);
    llvm::BasicBlock* class_check_pass =
        llvm::BasicBlock::Create(ctx, "copyof_class_check_pass", f);
    // An empty copy cannot fail a store check, even for incompatible arrays.
    b.CreateCondBr(b.CreateICmpEQ(moved, b.getInt32(0)), class_check_pass, class_check);
    b.SetInsertPoint(class_check);
    llvm::BasicBlock* class_check_fail =
        llvm::BasicBlock::Create(ctx, "copyof_class_check_fail", f);
    llvm::Value* is_subtype = _interp->call_java_op(
        "jeandle.check_klass_subtype", {src_klass, klass_node});
    llvm::Value* not_subtype =
        b.CreateNot(is_subtype, "copyof_not_subtype");
    generate_guard(not_subtype, class_check_fail, PROB_MIN);
    if (!llvm::pred_empty(class_check_fail)) {
      _interp->uncommon_trap(Deoptimization::Reason_class_check,
                             Deoptimization::Action_make_not_entrant,
                             class_check_fail);
    } else {
      class_check_fail->eraseFromParent();
    }
    b.CreateBr(class_check_pass);
    b.SetInsertPoint(class_check_pass);
    validated = true;
  }

  // Keep default slots available to PEA and checked copies. The post-PEA
  // CopySpecialization pass can transfer initialization to a validated copy
  // and clear only its uncopied tail before publication.
  llvm::InvokeInst* newcopy = _interp->emit_jeandle_newarray(
      klass_node, length);
  RETURN_ON_JEANDLE_ERROR(true);

  llvm::Value* start_x =
      b.CreateSExt(start, b.getInt64Ty(), "copyof.start_x");
  llvm::Value* moved_x =
      b.CreateSExt(moved, b.getInt64Ty(), "copyof.moved_x");
  llvm::Value* orig_length_x = b.CreateSExt(
      orig_length, b.getInt64Ty(), "copyof.original_length_x");
  llvm::Value* length_x =
      b.CreateSExt(length, b.getInt64Ty(), "copyof.length_x");

  // This is the Jeandle counterpart of ArrayCopyNode::make(..., true, true):
  // the destination allocation is tightly coupled and all length guards have
  // already run. The specialization pass recognizes copyOf kinds separately
  // so it can preserve their disjoint, object-array expansion.
  llvm::Function* copy_callee = m.getFunction("jeandle.copy");
  assert(copy_callee != nullptr,
         "jeandle.copy must be declared in template.ll");
  static constexpr CallSiteAttributeMetadata copyof_attrs = {
      CTRL_NEEDS_EXCEPTION_EDGE,
      MEM_READ | MEM_WRITE | MEM_NEEDS_GC_STATE};
  llvm::CallBase* arraycopy_call = emit_callsite(
      copy_callee, llvm::CallingConv::Hotspot_JIT,
      {original, start_x, newcopy, b.getInt64(0), moved_x,
       src_klass, klass_node, orig_length_x, length_x},
      copyof_attrs);
  RETURN_ON_JEANDLE_ERROR(true);
  arraycopy_call->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyKind,
      is_copy_of_range
          ? llvm::jeandle::Attribute::CopyKindCopyOfRange
          : llvm::jeandle::Attribute::CopyKindCopyOf));
  arraycopy_call->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyNegativeLengthGuard));
  arraycopy_call->addFnAttr(llvm::Attribute::get(
      ctx, llvm::jeandle::Attribute::CopyTightlyCoupledAllocation));
  if (validated) {
    arraycopy_call->addFnAttr(llvm::Attribute::get(
        ctx, llvm::jeandle::Attribute::ValidatedCopy));
  }

  if (is_copy_of_range) {
    _interp->_jvm->apop();  // newType
    _interp->_jvm->ipop();  // to
    _interp->_jvm->ipop();  // from
    _interp->_jvm->apop();  // original
  } else {
    _interp->_jvm->apop();  // newType
    _interp->_jvm->ipop();  // newLength
    _interp->_jvm->apop();  // original
  }
  _interp->_jvm->apush(newcopy);
  return true;
}

// ---- lower_arrayequals ----
bool JeandleIntrinsicLowering::lower_arrayequals(BasicType element_type) {
  llvm::LLVMContext& ctx = *_interp->_context;
  llvm::IRBuilder<>& b = _interp->_ir_builder;
  llvm::Module& m = _interp->_module;

  llvm::Value* left = _interp->_jvm->peek_value(1).value();
  llvm::Value* right = _interp->_jvm->peek_value(0).value();

  llvm::BasicBlock* current_bb = b.GetInsertBlock();
  llvm::BasicBlock* null_bb = llvm::BasicBlock::Create(ctx, "null_check", current_bb->getParent());
  llvm::BasicBlock* slow_bb = llvm::BasicBlock::Create(ctx, "slow_branch", current_bb->getParent());
  llvm::BasicBlock* result_bb = llvm::BasicBlock::Create(ctx, "result", current_bb->getParent());

  // ---------- if left == right ----------
  llvm::Value* ptr_eq = b.CreateICmpEQ(left, right);
  b.CreateCondBr(ptr_eq, result_bb, null_bb);

  // ---------- if left == null || right == null ----------
  b.SetInsertPoint(null_bb);

  llvm::Value* null_const = llvm::ConstantPointerNull::get(llvm::cast<llvm::PointerType>(left->getType()));
  llvm::Value* is_null_left = b.CreateICmpEQ(left, null_const);
  llvm::Value* is_null_right = b.CreateICmpEQ(right, null_const);

  llvm::Value* any_null = b.CreateOr(is_null_left, is_null_right);
  b.CreateCondBr(any_null, result_bb, slow_bb);

  // ---------- check array length ----------
  b.SetInsertPoint(slow_bb);

  llvm::Value* left_length = _interp->call_java_op("jeandle.arraylength", {left});
  llvm::Value* right_length = _interp->call_java_op("jeandle.arraylength", {right});

  llvm::Value* len_equals = b.CreateICmpEQ(left_length, right_length);

  llvm::BasicBlock* memcmp_bb = llvm::BasicBlock::Create(ctx, "memcmp",
                                            current_bb->getParent());

  b.CreateCondBr(len_equals, memcmp_bb, result_bb);

  // ---------- if len(left) == len(right) ----------
  b.SetInsertPoint(memcmp_bb);

  llvm::Value* array_base_offset = b.getInt32(arrayOopDesc::base_offset_in_bytes(element_type));
  llvm::Value* left_array_base = b.CreatePtrAdd(left, array_base_offset, "left_array_element_base");
  llvm::Value* right_array_base = b.CreatePtrAdd(right, array_base_offset, "right_array_element_base");

  llvm::Value* left_byte_length = b.CreateMul(b.CreateZExt(left_length, b.getInt64Ty()),
                                               b.getInt64(type2aelembytes(element_type)));

  // Both arrays are non-null and have the same length on this edge. Only
  // this call may rely on the entire payload being readable after a mismatch.
  const char* op = element_type == T_FLOAT ? "jeandle.array_equals_float" :
                   element_type == T_DOUBLE ? "jeandle.array_equals_double" : "jeandle.memcmp";
  llvm::CallInst* memcmp_result = _interp->call_java_op(op, {left_array_base, right_array_base, left_byte_length});
  memcmp_result->addFnAttr(llvm::Attribute::get(ctx, llvm::jeandle::Attribute::ValidatedMemCmp));
  llvm::Value* is_equal = b.CreateICmpEQ(memcmp_result,
                                        llvm::ConstantInt::get(memcmp_result->getType(), 0));

  b.CreateBr(result_bb);

  b.SetInsertPoint(result_bb);
  _interp->_block->set_tail_llvm_block(result_bb);
  llvm::PHINode* phi = b.CreatePHI(b.getInt1Ty(), 4);
  phi->addIncoming(llvm::ConstantInt::getTrue(ctx), current_bb);  // left == right -> true
  phi->addIncoming(llvm::ConstantInt::getFalse(ctx), null_bb);    // any null -> false
  phi->addIncoming(llvm::ConstantInt::getFalse(ctx), slow_bb);    // len(left) != len(right) -> false
  phi->addIncoming(is_equal, memcmp_bb);                          // memcmp(left_base, right_base) == 0 -> true

  llvm::Value* result = b.CreateIntCast(phi, b.getInt32Ty(), false);

  _interp->_jvm->apop(); // right
  _interp->_jvm->apop(); // left


  _interp->_jvm->push(T_BOOLEAN, result);

  return true;
}

bool JeandleIntrinsicLowering::lower_caller_class() {
  ciKlass* holder = _interp->_bytecodes.get_declared_method_holder();
  if (holder == nullptr) {
    return false;
  }
  // Inlinee IR is cached by method, so the original call remains until the
  // LLVM inline driver can resolve its committed logical caller scope.
  llvm::InvokeInst* call = _interp->emit_java_call(
      const_cast<ciMethod*>(_target), holder, _target->signature(), {},
      /*has_receiver=*/false, /*is_method_handle_invoke=*/false,
      _interp->_bytecodes.cur_bc_raw(), /*call_does_dispatch=*/false);
  RETURN_ON_JEANDLE_ERROR(true);
  call->addFnAttr(llvm::Attribute::get(*_interp->_context, "jeandle-caller-class"));
  _interp->_jvm->push(T_OBJECT, call);
  return true;
}
