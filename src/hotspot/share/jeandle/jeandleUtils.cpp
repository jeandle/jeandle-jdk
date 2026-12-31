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
#include "llvm/IR/Instructions.h"
#include "llvm/IR/Jeandle/Attributes.h"
#include "llvm/IR/Jeandle/GCStrategy.h"
#include "llvm/IR/Jeandle/Metadata.h"
#include "llvm/TargetParser/SubtargetFeature.h"

#include "jeandle/jeandleType.hpp"
#include "jeandle/jeandleUtils.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciInstanceKlass.hpp"
#include "ci/ciKlass.hpp"
#include "ci/ciObjArrayKlass.hpp"
#include "ci/ciSymbols.hpp"
#include "ci/ciType.hpp"
#include "code/codeCache.hpp"
#include "code/compiledMethod.hpp"
#include "code/exceptionHandlerTable.hpp"
#include "compiler/abstractCompiler.hpp"
#include "compiler/compilerThread.hpp"
#include "gc/shared/gc_globals.hpp"
#include "oops/instanceKlass.hpp"
#include "oops/objArrayKlass.hpp"
#include "runtime/os.hpp"
#include "runtime/thread.hpp"

void attach_allocation_result_attrs(llvm::CallBase* call) {
  call->addRetAttr(llvm::Attribute::NonNull);
  call->addRetAttr(llvm::Attribute::NoUndef);
}

void attach_non_null_load_metadata(llvm::LoadInst* load) {
  assert(load->getType()->isPointerTy(), "must load a pointer");
  llvm::MDNode* empty = llvm::MDNode::get(load->getContext(), {});
  load->setMetadata(llvm::LLVMContext::MD_nonnull, empty);
  load->setMetadata(llvm::LLVMContext::MD_noundef, empty);
}

// The bytes a reference of this klass lets its users address, or 0 when the
// layout is not fixed. The verifier does not enforce interface types. Object
// also admits arrays. Mirrors and stack chunks have variable layouts.
int dereferenceable_instance_bytes(ciKlass* klass) {
  if (klass == nullptr || !klass->is_loaded() || is_unverified_interface(klass) ||
      !klass->is_instance_klass() || klass->is_java_lang_Object() ||
      klass->name() == ciSymbols::java_lang_Class() ||
      klass->name() == ciSymbols::jdk_internal_vm_StackChunk() ||
      !Klass::layout_helper_is_instance(klass->layout_helper()))
    return 0;
  return klass->as_instance_klass()->layout_helper_size_in_bytes();
}

// A loaded reference lets the optimizer dereference it: every non-null value
// of the klass has the size and alignment of the class.
void attach_instance_layout_load_metadata(llvm::LoadInst* load, ciKlass* klass) {
  int size = dereferenceable_instance_bytes(klass);
  if (size == 0)
    return;
  llvm::LLVMContext& ctx = load->getContext();
  llvm::MDNode* bytes = llvm::MDNode::get(ctx, llvm::ConstantAsMetadata::get(
      llvm::ConstantInt::get(llvm::Type::getInt64Ty(ctx), size)));
  llvm::MDNode* align = llvm::MDNode::get(ctx, llvm::ConstantAsMetadata::get(
      llvm::ConstantInt::get(llvm::Type::getInt64Ty(ctx), MinObjAlignmentInBytes)));
  load->setMetadata(llvm::LLVMContext::MD_dereferenceable_or_null, bytes);
  load->setMetadata(llvm::LLVMContext::MD_align, align);
}

// Check if a klass is an interface type that the bytecode verifier does not enforce.
// This includes interface instance klasses and arrays whose base element is an
// interface (e.g., MyInterface[], MyInterface[][]). These types should not get
// java-klass attributes, matching C2's ignore_interfaces behavior.
bool is_unverified_interface(ciKlass* klass) {
  if (klass->is_instance_klass())
    return klass->is_interface();
  if (klass->is_obj_array_klass())
    return is_unverified_interface(klass->as_obj_array_klass()->base_element_klass());
  return false;
}

bool is_unverified_interface(Klass* klass) {
  if (klass->is_instance_klass())
    return klass->is_interface();
  if (klass->is_objArray_klass())
    return is_unverified_interface(ObjArrayKlass::cast(klass)->bottom_klass());
  return false;
}

// A klass is effectively final if no subtype can exist at runtime.
// For instance klasses: final class.
// For type array klasses (int[], byte[]): always (no subtypes).
// For obj array klasses (String[]): if the base element klass is effectively final.
bool is_effectively_final(ciKlass* klass) {
  if (klass->is_instance_klass())
    return klass->as_instance_klass()->is_final();
  if (klass->is_type_array_klass())
    return true;
  if (klass->is_obj_array_klass())
    return is_effectively_final(klass->as_obj_array_klass()->base_element_klass());
  return false;
}

bool is_effectively_final(Klass* klass) {
  if (klass->is_instance_klass())
    return klass->is_final();
  if (klass->is_typeArray_klass())
    return true;
  if (klass->is_objArray_klass())
    return is_effectively_final(ObjArrayKlass::cast(klass)->bottom_klass());
  return false;
}

bool is_valid_instance_receiver(ciKlass* receiver, ciInstanceKlass* holder) {
  if (receiver == nullptr || holder == nullptr ||
      !receiver->is_instance_klass()) {
    return false;
  }

  ciInstanceKlass* receiver_klass = receiver->as_instance_klass();
  return receiver_klass->is_loaded() && receiver_klass->is_initialized() &&
         !receiver_klass->is_interface() &&
         receiver_klass->is_subtype_of(holder);
}

void attach_java_klass_ret_attr(llvm::CallBase* call,
                                ciType* ret_type,
                                llvm::LLVMContext& ctx) {
  if (!ret_type->is_klass()) {
    return;
  }
  ciKlass* ret_klass = ret_type->as_klass();
  if (!ret_klass->is_loaded() || is_unverified_interface(ret_klass)) {
    return;
  }
  Klass* enc = (Klass*)ret_klass->constant_encoding();
  call->addRetAttr(llvm::Attribute::get(ctx,
      llvm::jeandle::Attribute::JavaKlass,
      std::to_string((uintptr_t)enc)));
  if (is_effectively_final(ret_klass)) {
    call->addRetAttr(llvm::Attribute::get(ctx,
        llvm::jeandle::Attribute::JavaKlassExact));
  }
}

llvm::Function* JeandleFuncSig::create_llvm_func(ciMethod* method, llvm::Module& target_module, bool is_root, bool is_osr_entry) {
  std::string func_name = is_root ? root_method_name(method, is_osr_entry)
                                  : method_name_with_signature(method);

  llvm::Function* existing = target_module.getFunction(func_name);
  if (existing != nullptr) {
    assert(existing->getFnAttribute(llvm::jeandle::Attribute::JavaMethod).isStringAttribute(),
           "existing Java method function must carry a ciMethod pointer");
    if (!existing->isDeclaration()) {
      return existing;
    }
  }

  llvm::SmallVector<llvm::Type*> args;
  llvm::LLVMContext& context = target_module.getContext();

  ciSignature* sig = method->signature();
  if (!is_osr_entry) {
    // Receiver is the first argument.
    if (!method->is_static()) {
      args.push_back(JeandleType::java2llvm(BasicType::T_OBJECT, context));
    }

    for (int i = 0; i < sig->count(); i++) {
      args.push_back(JeandleType::java2llvm(sig->type_at(i)->basic_type(), context));
    }
  } else {
    // Address of osr buffer
    args.push_back(JeandleType::java2llvm(BasicType::T_ADDRESS, context));
  }

  llvm::FunctionType* func_type =
      llvm::FunctionType::get(JeandleType::java2llvm(sig->return_type()->basic_type(), context),
                              args,
                              false);
  // A direct call can declare its inlinee before the VM parses the body.
  // Install the same signature facts when completing such a declaration.
  llvm::Function* func = existing;
  if (func == nullptr) {
    func = llvm::Function::Create(func_type, llvm::Function::ExternalLinkage, func_name, target_module);
  }
  assert(func->getFunctionType() == func_type, "inconsistent Java method declaration");
  if (PreserveFramePointer) {
    func->addFnAttr("frame-pointer", "all");
  }
  func->addFnAttr(llvm::Attribute::get(context,
      llvm::jeandle::Attribute::JavaMethod,
      std::to_string(reinterpret_cast<uintptr_t>(method))));

  if (is_osr_entry) {
    func->addFnAttr(llvm::jeandle::Attribute::OSREntry);
  } else {
    // Java arguments contain concrete values, including nullable references.
    for (unsigned i = 0; i < func->arg_size(); i++) {
      func->addParamAttr(i, llvm::Attribute::NoUndef);
    }
    // Attach java-klass type attributes to parameters.
    int arg_idx = 0;
    if (!method->is_static()) {
      // Ordinary Java invocation checks the receiver before entering the method.
      func->addParamAttr(arg_idx, llvm::Attribute::NonNull);
      ciInstanceKlass* holder = method->holder();
      // Skip interface types: the verifier does not enforce interface types,
      // so a parameter declared as an interface could hold any Object at runtime.
      // This matches C2's ignore_interfaces behavior (see type.cpp TypePtr::interfaces).
      if (holder->is_loaded() && !is_unverified_interface(holder)) {
        // A live receiver includes all inherited instance fields. This lets
        // LICM speculate plain field loads once their addresses are invariant.
        func->addParamAttr(arg_idx, llvm::Attribute::getWithDereferenceableBytes(
            context, holder->layout_helper_size_in_bytes()));
        func->addParamAttr(arg_idx, llvm::Attribute::getWithAlignment(
            context, llvm::Align(MinObjAlignmentInBytes)));
        Klass* holder_klass = (Klass*)(holder->constant_encoding());
        func->addParamAttr(arg_idx, llvm::Attribute::get(context,
            llvm::jeandle::Attribute::JavaKlass,
            std::to_string((uintptr_t)holder_klass)));
        if (is_effectively_final(holder)) {
          func->addParamAttr(arg_idx, llvm::Attribute::get(context,
              llvm::jeandle::Attribute::JavaKlassExact));
        }
      }
      arg_idx++;
    }

    for (int i = 0; i < sig->count(); i++, arg_idx++) {
      ciType* type = sig->type_at(i);
      if (type->is_klass()) {
        ciKlass* klass = type->as_klass();
        // Skip interface types (see comment above for receiver).
        if (klass->is_loaded() && !is_unverified_interface(klass)) {
          Klass* klass_enc = (Klass*)(klass->constant_encoding());
          // A non-null argument includes the declared instance's fields, even
          // after inlining a method that uses it as its receiver.
          if (int size = dereferenceable_instance_bytes(klass)) {
            func->addParamAttr(arg_idx, llvm::Attribute::getWithDereferenceableOrNullBytes(
                context, size));
            func->addParamAttr(arg_idx, llvm::Attribute::getWithAlignment(
                context, llvm::Align(MinObjAlignmentInBytes)));
          }
          func->addParamAttr(arg_idx, llvm::Attribute::get(context,
              llvm::jeandle::Attribute::JavaKlass,
              std::to_string((uintptr_t)klass_enc)));
          if (is_effectively_final(klass)) {
            func->addParamAttr(arg_idx, llvm::Attribute::get(context,
                llvm::jeandle::Attribute::JavaKlassExact));
          }
        }
      }
    }

    // Attach java-klass type attribute to return value.
    ciType* ret_type = sig->return_type();
    if (ret_type->is_klass()) {
      ciKlass* ret_klass = ret_type->as_klass();
      // Skip interface types (see comment above for receiver).
      if (ret_klass->is_loaded() && !is_unverified_interface(ret_klass)) {
        Klass* ret_klass_enc = (Klass*)(ret_klass->constant_encoding());
        func->addRetAttr(llvm::Attribute::get(context,
            llvm::jeandle::Attribute::JavaKlass,
            std::to_string((uintptr_t)ret_klass_enc)));
        if (is_effectively_final(ret_klass)) {
          func->addRetAttr(llvm::Attribute::get(context,
              llvm::jeandle::Attribute::JavaKlassExact));
        }
      }
    }
  }

  setup_description(func, method);

  return func;
}

std::string JeandleFuncSig::method_name(ciMethod* method) {
  std::string class_name = std::string(method->holder()->name()->as_utf8());
  std::replace(class_name.begin(), class_name.end(), '/', '_');

  std::string method_name = std::string(method->name()->as_utf8());
  std::replace(method_name.begin(), method_name.end(), '/', '_');

  return class_name + "_" + method_name;
}

std::string JeandleFuncSig::method_name_with_signature(ciMethod* method) {
  std::string signature =
      std::string(method->signature()->as_symbol()->as_utf8());
  // The binary name does not distinguish classes defined by different class
  // loaders. Append the ciMethod identity so their LLVM symbols stay distinct.
  return method_name(method) + signature + "." +
         std::to_string(reinterpret_cast<uintptr_t>(method));
}

std::string JeandleFuncSig::root_method_name(ciMethod* method, bool is_osr_entry) {
  std::string signature = method_name_with_signature(method) + ".root";
  if (is_osr_entry) {
    signature = "__jeandle_osr." + signature;
  }
  return signature;
}

bool is_jeandle_negative_null_fault(address pc, void* fault_address) {
  intptr_t offset = reinterpret_cast<intptr_t>(fault_address);
  if (offset >= 0 || offset <= -static_cast<intptr_t>(os::vm_page_size())) {
    return false;
  }
  // LLVM accepts displacements on both sides of zero. Only recover a high
  // address fault when this exact instruction has a Jeandle fault-map entry.
  CodeBlob* cb = CodeCache::find_blob(pc);
  if (cb == nullptr || !cb->is_nmethod() || !cb->is_compiled_by_jeandle()) {
    return false;
  }
  CompiledMethod* cm = cb->as_compiled_method();
  return ImplicitExceptionTable(cm).continuation_offset(pc - cm->code_begin()) != 0;
}

bool is_jeandle_compiler_thread(Thread* t) {
  if (t == nullptr || !t->is_Compiler_thread()) {
    return false;
  }
  CompilerThread* ct = CompilerThread::cast(t);
  AbstractCompiler* compiler = ct->compiler();
  return compiler != nullptr && compiler->is_jeandle();
}

bool copy_requires_gc_barriers(bool tightly_coupled_alloc,
                               BasicType type) {
  assert(UseG1GC || UseSerialGC, "only Serial and G1 GC are supported");
  bool is_oop = is_reference_type(type);
  return is_oop && (!tightly_coupled_alloc || !ReduceInitialCardMarks);
}

int clone_payload_base_offset(bool is_array) {
  // Exclude the header but include array length to copy by 8 bytes words.
  // Can't use base_offset_in_bytes(bt) since basic type is unknown.
  int base_off = is_array ? arrayOopDesc::length_offset_in_bytes() :
                            instanceOopDesc::base_offset_in_bytes();
  // base_off:
  // 8  - 32-bit VM
  // 12 - 64-bit VM, compressed klass
  // 16 - 64-bit VM, normal klass
  if (base_off % BytesPerLong != 0) {
    assert(UseCompressedClassPointers, "");
    if (is_array) {
      // Exclude length to copy by 8 bytes words.
      base_off += sizeof(int);
    } else {
      // Include klass to copy by 8 bytes words.
      base_off = instanceOopDesc::klass_offset_in_bytes();
    }
    assert(base_off % BytesPerLong == 0, "expect 8 bytes alignment");
  }
  return base_off;
}
