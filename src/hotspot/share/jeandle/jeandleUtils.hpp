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

#ifndef SHARE_JEANDLE_UTILS_HPP
#define SHARE_JEANDLE_UTILS_HPP

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/IR/Function.h"
#include "llvm/IR/Module.h"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciMethod.hpp"

class Klass;
class ciInstanceKlass;
class ciKlass;
class ciType;

namespace llvm {
class CallBase;
class LoadInst;
class LLVMContext;
class SubtargetFeatures;
}

class JeandleFuncSig : public AllStatic {
 public:
  // Create a llvm function according to the Java method.
  static llvm::Function* create_llvm_func(ciMethod* method, llvm::Module& target_module, bool is_root, bool is_osr_entry);
  static std::string method_name(ciMethod* method);
  static std::string method_name_with_signature(ciMethod* method);
  // The root function name in the compiled module. Distinct from
  // method_name_with_signature so that a recursive CHA-devirt target
  // (which uses method_name_with_signature) is a different LLVM Function
  // from the root, preventing DAE from seeing a recursive call.
  static std::string root_method_name(ciMethod* method, bool is_osr_entry = false);
  static void setup_description(llvm::Function* func, ciMethod* method, bool is_stub = false);
};

// Check if a klass is an interface type that the bytecode verifier does not enforce.
bool is_unverified_interface(ciKlass* klass);
bool is_unverified_interface(Klass* klass);

// A klass is effectively final if no subtype can exist at runtime.
bool is_effectively_final(ciKlass* klass);
bool is_effectively_final(Klass* klass);

// Check whether a receiver is a loaded, initialized instance subtype of holder.
bool is_valid_instance_receiver(ciKlass* receiver, ciInstanceKlass* holder);

// Attach JavaKlass (and JavaKlassExact when applicable) return-value attributes
// to a CallBase, based on the Java return type derived from the callee signature.
// No-op when ret_type is primitive, when the klass is unloaded, or when the
// klass is an unverified interface — same exemption rules as the regular
// invoke() path uses.
void attach_java_klass_ret_attr(llvm::CallBase* call,
                                ciType* ret_type,
                                llvm::LLVMContext& ctx);

// A successful Java allocation returns a defined, non-null object. The call
// must retain its Java exception continuation.
void attach_allocation_result_attrs(llvm::CallBase* call);

// The loaded pointer is a defined, non-null VM value on every execution of
// this load. A later null check alone is not sufficient to establish this.
void attach_non_null_load_metadata(llvm::LoadInst* load);

// The bytes a reference of this klass lets its users address, or 0 when the
// layout is not fixed.
int dereferenceable_instance_bytes(ciKlass* klass);

// Describe the size and alignment of the class on a load of a reference.
void attach_instance_layout_load_metadata(llvm::LoadInst* load, ciKlass* klass);

void apply_vm_flag_feature_overrides(llvm::SubtargetFeatures& features);

bool is_jeandle_compiler_thread(Thread* t);

// Is this fault at null plus a negative displacement registered in the fault map?
bool is_jeandle_negative_null_fault(address pc, void* fault_address);

class JeandleBitCast: public AllStatic {
public:
  template <typename To, typename From>
  static To bit_cast(const From& src) noexcept {
    static_assert(sizeof(To) == sizeof(From), "must be");
    static_assert(std::is_trivially_copyable_v<From>, "must be");
    static_assert(std::is_trivially_copyable_v<To>,   "must be");

    To dst;
    std::memcpy(&dst, &src, sizeof(To));
    return dst;
  }
};

bool copy_requires_gc_barriers(bool tightly_coupled_alloc,
                               BasicType type);

// Return the first byte copied by the raw clone operation. The offset is
// always aligned to BytesPerLong and follows BarrierSetC2's clone layout.
int clone_payload_base_offset(bool is_array);

#endif // SHARE_JEANDLE_UTILS_HPP
