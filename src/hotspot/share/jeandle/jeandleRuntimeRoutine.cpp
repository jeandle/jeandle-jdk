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
#include "llvm/ADT/ScopeExit.h"
#include "llvm/Bitcode/BitcodeReader.h"
#include "llvm/IR/InstIterator.h"
#include "llvm/IR/Intrinsics.h"
#include "llvm/Transforms/Utils/Cloning.h"

#include <mutex>

#include "jeandle/jeandleCallVM.hpp"
#include "jeandle/jeandleCompilation.hpp"
#include "jeandle/jeandleRuntimeRoutine.hpp"
#include "jeandle/jeandleStringSearch.hpp"
#include "jeandle/jeandleUtils.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "classfile/javaClasses.hpp"
#include "memory/oopFactory.hpp"
#include "oops/access.hpp"
#include "runtime/atomic.hpp"
#include "runtime/deoptimization.hpp"
#include "runtime/javaThread.inline.hpp"
#include "runtime/reflection.hpp"
#include "runtime/sharedRuntime.hpp"
#include "runtime/stubRoutines.hpp"
#include "runtime/frame.hpp"
#include "runtime/interfaceSupport.inline.hpp"
#if INCLUDE_JFR
#include "jfr/jfr.hpp"
#endif
#include "runtime/safepoint.hpp"
#include "runtime/synchronizer.hpp"
#include "runtime/vframeArray.hpp"

#define GEN_ROUTINE_STUB(name, routine_address, return_type, ...)                                             \
  {                                                                                                           \
    ResourceMark rm;                                                                                          \
    llvm::LLVMContext context;                                                                                \
    auto generate = [&](llvm::Module& module, JeandleCompiledCode& code) {                                    \
      llvm::FunctionType* type = llvm::FunctionType::get(return_type, {__VA_ARGS__}, false);                  \
      JeandleCallVM::generate_call_VM(#name, CAST_FROM_FN_PTR(address, routine_address), type, module, code); \
    };                                                                                                        \
    JeandleCompilation compilation(target_machine, data_layout, CompilerThread::current()->env(),             \
                                   context, #name, generate);                                                 \
    if (compilation.error_occurred()) { return false; }                                                       \
    _routine_entry.insert({llvm::StringRef(#name), compilation.compiled_code()->routine_entry()});            \
  }

#define GEN_ASSEMBLY_ROUTINE_BLOB(name) \
  generate_##name();

#define REGISTER_DIRECT_ROUTINE(name, routine_address, reachable, is_leaf, return_type, ...) \
  _routine_entry.insert({llvm::StringRef(#name), (address)routine_address});                 \
  if (is_leaf && (address)routine_address != nullptr) {                                      \
    _gc_leaf_routines.insert((address)routine_address);                                      \
  }

llvm::StringMap<address> JeandleRuntimeRoutine::_routine_entry;
llvm::DenseSet<address> JeandleRuntimeRoutine::_gc_leaf_routines;

bool JeandleRuntimeRoutine::generate(llvm::TargetMachine* target_machine, llvm::DataLayout* data_layout) {
  // For each indirect routine, compile a runtime stub to wrap it.
  ALL_JEANDLE_INDIRECT_ROUTINES(GEN_ROUTINE_STUB);

  // Register direct routines.
  ALL_JEANDLE_DIRECT_ROUTINES(REGISTER_DIRECT_ROUTINE);

  // Generate assembly routines.
  ALL_JEANDLE_ASSEMBLY_ROUTINES(GEN_ASSEMBLY_ROUTINE_BLOB);
  return true;
}

// The hash JavaOp reads only the array and immutable layout/CPU constants.
// Specialize its element type once per VM and keep the whole range in one
// GC leaf. The array remains an oop at the call site, with no derived pointer
// live across a safepoint.
static void generate_hashcode_stub(llvm::Module& module, llvm::Function& kernel,
                                   const char* name, BasicType kind) {
  llvm::Type* i32 = llvm::Type::getInt32Ty(module.getContext());
  llvm::Type* oop_type = llvm::PointerType::get(module.getContext(), llvm::jeandle::AddrSpace::JavaHeapAddrSpace);
  auto* signature = llvm::FunctionType::get(i32, {oop_type, i32, i32, i32, i32}, false);
  JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(kernel.getFunctionType() == signature &&
      kernel.hasFnAttribute("gc-leaf-function") && kernel.doesNotThrow(), "unexpected hash kernel ABI");
  llvm::FunctionType* type = llvm::FunctionType::get(i32, signature->params().drop_back(), false);
  llvm::Function* stub = llvm::Function::Create(type, llvm::Function::ExternalLinkage, name, module);
  JeandleFuncSig::setup_description(stub, nullptr, true /* is_stub */);
  stub->setDoesNotThrow();
  llvm::ValueToValueMapTy values;
  for (llvm::Argument& arg : stub->args()) {
    values[kernel.getArg(arg.getArgNo())] = &arg;
  }
  values[kernel.getArg(4)] = llvm::ConstantInt::get(i32, kind);

  // Import only the constants and LLVM intrinsics used by the kernel.
  for (llvm::Instruction& inst : llvm::instructions(kernel)) {
    if (auto* call = llvm::dyn_cast<llvm::CallBase>(&inst)) {
      JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(call->getIntrinsicID() == llvm::Intrinsic::vector_reduce_add,
                                                "unexpected call in hash leaf");
    }
    for (llvm::Value* operand : inst.operands()) {
      auto* global = llvm::dyn_cast<llvm::GlobalValue>(operand);
      if (global == nullptr || values.count(global)) {
        continue;
      }
      if (auto* var = llvm::dyn_cast<llvm::GlobalVariable>(global)) {
        JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(var->isConstant() && var->hasInitializer() &&
            llvm::isa<llvm::ConstantInt>(var->getInitializer()), "unexpected hash kernel global");
        values[var] = new llvm::GlobalVariable(module, var->getValueType(), true,
            llvm::GlobalValue::PrivateLinkage, var->getInitializer(), var->getName());
      } else {
        auto* fn = llvm::dyn_cast<llvm::Function>(global);
        JEANDLE_ERROR_ASSERT_AND_RET_VOID_ON_FAIL(fn != nullptr && fn->isIntrinsic(), "unexpected hash kernel call");
        values[fn] = module.getOrInsertFunction(fn->getName(), fn->getFunctionType()).getCallee();
      }
    }
  }
  llvm::SmallVector<llvm::ReturnInst*, 4> returns;
  llvm::CloneAndPruneFunctionInto(stub, &kernel, values, true /* ModuleLevelChanges */, returns);
}

namespace {

struct HashCodeStub {
  BasicType kind;
  const char* name;
  std::once_flag once{};
  address volatile target = nullptr;
  volatile bool failed = false;
};

HashCodeStub hashcode_stubs[] = {
  {T_BOOLEAN, "jeandle_hashcode_boolean"},
  {T_CHAR,    "jeandle_hashcode_char"},
  {T_BYTE,    "jeandle_hashcode_byte"},
  {T_SHORT,   "jeandle_hashcode_short"},
  {T_INT,     "jeandle_hashcode_int"}
};

static address compile_hashcode_stub(const HashCodeStub& stub, llvm::MemoryBuffer& template_buffer,
                                     llvm::TargetMachine* target_machine, llvm::DataLayout* data_layout) {
  ResourceMark rm;
  // The optimized method need no longer contain the kernel or its constants.
  llvm::LLVMContext context;
  auto source = llvm::parseBitcodeFile(template_buffer.getMemBufferRef(), context);
  if (!source) {
    llvm::consumeError(source.takeError());
    return nullptr;
  }
  llvm::Function* kernel = (*source)->getFunction("jeandle.vectorized_hashcode");
  if (kernel == nullptr || kernel->isDeclaration()) {
    return nullptr;
  }

  // The nested compilation installs its own recorders. Restore the Java
  // method's metadata and dependencies before its code is finalized.
  ciEnv* env = ciEnv::current();
  void* outer = env->compiler_data();
  OopRecorder* oops = env->oop_recorder();
  DebugInformationRecorder* debug_info = env->debug_info();
  Dependencies* dependencies = env->dependencies();
  auto restore = llvm::make_scope_exit([&] {
    env->set_compiler_data(outer);
    env->set_oop_recorder(oops);
    env->set_debug_info(debug_info);
    env->set_dependencies(dependencies);
  });
  auto generate = [&](llvm::Module& module, JeandleCompiledCode&) {
    generate_hashcode_stub(module, *kernel, stub.name, stub.kind);
  };
  JeandleCompilation compilation(target_machine, data_layout, env, context, stub.name, generate, true /* is_leaf */);
  return compilation.error_occurred() ? nullptr : compilation.compiled_code()->routine_entry();
}

} // anonymous namespace

void JeandleRuntimeRoutine::declare_hashcode_stubs(llvm::Module& template_module) {
  llvm::Function* kernel = template_module.getFunction("jeandle.vectorized_hashcode");
  if (kernel == nullptr || kernel->isDeclaration()) {
    return;
  }
  // Keep the template and the symbol maps immutable once compilation starts.
  for (const auto& stub : hashcode_stubs) {
    _routine_entry.insert({stub.name, nullptr});
    kernel->addFnAttr("jeandle.hashcode-stub." + std::to_string(stub.kind), stub.name);
  }
}

bool JeandleRuntimeRoutine::ensure_hashcode_stubs(llvm::Module& module, llvm::MemoryBuffer& template_buffer,
                                                 llvm::TargetMachine* target_machine, llvm::DataLayout* data_layout) {
  // Only Java method compilation enters here. Compiler threads wait in
  // native state and a stub compilation cannot request another stub.
  assert(JeandleCompilation::current()->method() != nullptr, "must be a method compilation");
  for (auto& stub : hashcode_stubs) {
    llvm::Function* fn = module.getFunction(stub.name);
    if (fn == nullptr || fn->use_empty()) {
      continue;
    }
    std::call_once(stub.once, [&] {
      address target = compile_hashcode_stub(stub, template_buffer, target_machine, data_layout);
      if (target != nullptr) {
        Atomic::release_store(&stub.target, target);
      } else {
        Atomic::release_store(&stub.failed, true);
      }
    });
    if (Atomic::load_acquire(&stub.failed)) {
      return false;
    }
  }
  return true;
}

bool JeandleRuntimeRoutine::supports_hashcode(int kind) {
  // A failed installation leaves the kind on the ordinary Java path.
  for (const auto& stub : hashcode_stubs) {
    if (stub.kind == kind) {
      return !Atomic::load_acquire(&stub.failed);
    }
  }
  return false;
}

address JeandleRuntimeRoutine::hashcode_stub_entry(llvm::StringRef name) {
  for (const auto& stub : hashcode_stubs) {
    if (name == stub.name) {
      return Atomic::load_acquire(&stub.target);
    }
  }
  return nullptr;
}

bool JeandleRuntimeRoutine::is_hashcode_stub(address addr) {
  for (const auto& stub : hashcode_stubs) {
    if (addr != nullptr && addr == Atomic::load_acquire(&stub.target)) {
      return true;
    }
  }
  return false;
}

//=============================================================================
//                      Jeandle Runtime C/C++ Routines
//=============================================================================

// This should be called in an assertion at the start of Jeandle runtime routines
// which are entered from compiled code (all of them)
#ifdef ASSERT
static bool check_jeandle_compiled_frame(JavaThread* thread) {
  assert(thread->last_frame().is_runtime_frame(), "cannot call runtime directly from compiled code");
  RegisterMap map(thread,
                  RegisterMap::UpdateMap::skip,
                  RegisterMap::ProcessFrames::include,
                  RegisterMap::WalkContinuation::skip);
  frame caller = thread->last_frame().sender(&map);
  assert(caller.is_jeandle_compiled_frame(), "not being called from Jeandle compiled like code");
  return true;
}
#endif // ASSERT

JRT_LEAF(jint, JeandleRuntimeRoutine::check_secondary_supers(Klass* sub, Klass* super))
  return sub->is_subtype_of(super) ? 1 : 0;
JRT_END

JRT_LEAF(jint, JeandleRuntimeRoutine::string_indexof_linear(const uint8_t* src, jint src_count,
                                                            const uint8_t* tgt, jint tgt_count,
                                                            jint from, jint encoding, void* storage,
                                                            jint budget))
  // Match the fixed-size stack slot and resumption protocol in template.ll.
  static_assert(sizeof(JeandleStringSearch) <= 40 && alignof(JeandleStringSearch) <= 4);
  static_assert(JeandleStringSearch::more == -2);
  JeandleStringSearch* search = from >= 0 ? ::new (storage) JeandleStringSearch(from)
                                          : static_cast<JeandleStringSearch*>(storage);
  if ((encoding & 1) != 0) {
    const uint16_t* wide_src = reinterpret_cast<const uint16_t*>(src);
    if ((encoding & 2) != 0) {
      return search->advance(wide_src, src_count,
          reinterpret_cast<const uint16_t*>(tgt), tgt_count, budget);
    }
    return search->advance(wide_src, src_count, tgt, tgt_count, budget);
  }
  if ((encoding & 2) != 0) {
    return search->advance(src, src_count,
        reinterpret_cast<const uint16_t*>(tgt), tgt_count, budget);
  }
  return search->advance(src, src_count, tgt, tgt_count, budget);
JRT_END

JRT_ENTRY_NO_ASYNC(void, JeandleRuntimeRoutine::safepoint_handler(JavaThread* current))
  RegisterMap r_map(current,
                    RegisterMap::UpdateMap::skip,
                    RegisterMap::ProcessFrames::include,
                    RegisterMap::WalkContinuation::skip);
  frame trap_frame = current->last_frame().sender(&r_map);
  CodeBlob* trap_cb = trap_frame.cb();
  guarantee(trap_cb != nullptr && trap_cb->is_compiled_by_jeandle(), "safepoint handler must be called from jeandle compiled method");

  ThreadSafepointState* state = current->safepoint_state();
  state->set_at_poll_safepoint(true);

  SafepointMechanism::process_if_requested_with_exit_check(current, false /* check asyncs */);

  state->set_at_poll_safepoint(false);
  // Compiled polls have no exceptional exit. Deliver asynchronous exceptions
  // in the interpreter, preserving the registers needed for deoptimization.
  if (current->has_async_exception_condition()) {
    Deoptimization::deoptimize_frame(current, trap_frame.id());
    log_info(exceptions)("deferred async exception at Jeandle safepoint");
  }
JRT_END

// The JFR update only reads Thread fields and publishes native thread-local
// state. It neither allocates nor reaches a safepoint.
JRT_LEAF(void, JeandleRuntimeRoutine::jfr_on_set_current_thread(JavaThread* current, oopDesc* thread_obj))
  JFR_ONLY(Jfr::on_set_current_thread(current, thread_obj);)
JRT_END

JRT_BLOCK_ENTRY(void, JeandleRuntimeRoutine::monitor_notify(oopDesc* obj,
                                                             JavaThread* current))
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  if (!SafepointSynchronize::is_synchronizing() &&
      ObjectSynchronizer::quick_notify(obj, current, false)) {
    return;
  }
  JRT_BLOCK;
  Handle h_obj(current, obj);
  ObjectSynchronizer::notify(h_obj, CHECK);
  JRT_BLOCK_END;
JRT_END

JRT_BLOCK_ENTRY(void, JeandleRuntimeRoutine::monitor_notify_all(oopDesc* obj,
                                                                 JavaThread* current))
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  if (!SafepointSynchronize::is_synchronizing() &&
      ObjectSynchronizer::quick_notify(obj, current, true)) {
    return;
  }
  JRT_BLOCK;
  Handle h_obj(current, obj);
  ObjectSynchronizer::notifyall(h_obj, CHECK);
  JRT_BLOCK_END;
JRT_END

JRT_LEAF(address, JeandleRuntimeRoutine::get_exception_handler(JavaThread* current))
  return SharedRuntime::raw_exception_handler_for_return_address(current, current->exception_pc());
JRT_END

JRT_ENTRY_NO_ASYNC(address, JeandleRuntimeRoutine::search_landingpad(JavaThread* current))
  assert(current->exception_oop() != nullptr, "exception oop is found");

  address pc = current->exception_pc();

  nmethod* nm = CodeCache::find_nmethod(pc);
  assert(nm != nullptr, "No nmethod found in Jeandle exception handler");
  assert(pc > nm->code_begin(), "sanity check");

  // Reset reserved stack activation.
  current->stack_overflow_state()->reguard_stack();

  JeandleExceptionHandlerTable exception_table(nm);
  uint64_t handler_pc_offset = exception_table.find_handler(static_cast<uint64_t>(pc - nm->code_begin()));

  return nm->code_begin() + handler_pc_offset;
JRT_END

// Array allocation. It's a copy of OptoRuntime::new_array_C
JRT_BLOCK_ENTRY(void, JeandleRuntimeRoutine::new_array(Klass* array_type, int len, JavaThread* current))
  JRT_BLOCK;
#ifndef PRODUCT
  SharedRuntime::_new_array_ctr++;            // new array requires GC
#endif
  assert(check_jeandle_compiled_frame(current), "incorrect caller");

  if (log_is_enabled(Debug, jeandle, alloc)) {
    ResourceMark rm;
    log_debug(jeandle, alloc)("Slow path allocation for %s (length=%d)", array_type->external_name(), len);
  }

  // Scavenge and allocate an instance.
  oop result;

  if (array_type->is_typeArray_klass()) {
    // The oopFactory likes to work with the element type.
    // (We could bypass the oopFactory, since it doesn't add much value.)
    BasicType elem_type = TypeArrayKlass::cast(array_type)->element_type();
    result = oopFactory::new_typeArray(elem_type, len, THREAD);
  } else {
    // We already hold the ObjArrayKlass; call its allocate() directly instead
    // of routing through oopFactory::new_objArray, which would unwrap us to the
    // element InstanceKlass and then re-resolve the array_klass via
    // InstanceKlass::array_klass(1) (an acquire-load on array_klasses).
    // OptoRuntime::new_array_C kept that detour because it is a cold fallback
    // in C2 (inline TLAB bump-pointer handles the hot path); in Jeandle's
    // _newArray lowering this runtime call is the hot path and the redundant
    // re-lookup was measurable (~13% slower than the non-intrinsic invoke
    // path on String[] allocation, AArch64).
    Handle holder(current, array_type->klass_holder()); // keep the array klass alive
    result = ObjArrayKlass::cast(array_type)->allocate(len, THREAD);
  }

  // Pass oops back through thread local storage.  Our apparent type to Java
  // is that we return an oop, but we can block on exit from this routine and
  // a GC can trash the oop in C's return register.  The generated stub will
  // fetch the oop from TLS after any possible GC.
  // TODO : deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(result);
  JRT_BLOCK_END;

  // inform GC that we won't do card marks for initializing writes.
  SharedRuntime::on_slowpath_allocation_exit(current);
JRT_END

// Array allocation from a component-type mirror (java.lang.Class).
// Called as the slow path when the cached array_klass field in the mirror is null.
// Delegates to Reflection::reflect_new_array which handles klass resolution, primitive
// types, dimension limit checks, and NegativeArraySizeException / NullPointerException.
//
// Unlike C2, which calls back into the Java method Array.newInstance() via a
// CallStaticJavaNode (eventually reaching JVM_NewArray -> Reflection::reflect_new_array),
// Jeandle calls Reflection::reflect_new_array directly. This avoids the overhead of
// JNI transitions (Java -> native -> VM) and JNI handle marshalling. The two approaches
// are functionally equivalent: both end up invoking the same underlying allocation logic
// with identical exception semantics (NPE, NegativeArraySizeException, dimension limits).
// The only minor difference is that JVMTI VMObjectAlloc events are not posted here,
// but note that C2's intrinsified fast path (AllocateArrayNode) also skips those events,
// so this is consistent with standard JIT intrinsification behavior.
JRT_BLOCK_ENTRY(void, JeandleRuntimeRoutine::new_array_from_mirror(oopDesc* mirror, int length, JavaThread* current))
  JRT_BLOCK
#ifndef PRODUCT
    SharedRuntime::_new_array_ctr++;
#endif
    assert(check_jeandle_compiled_frame(current), "incorrect caller");
    Handle h_mirror(current, mirror);
    oop result = Reflection::reflect_new_array(h_mirror(), length, THREAD);
    if (!HAS_PENDING_EXCEPTION) {
      current->set_vm_result(result);
    }
  JRT_BLOCK_END;
  SharedRuntime::on_slowpath_allocation_exit(current);
JRT_END

// It's a copy of OptoRuntime::new_instance_C
JRT_BLOCK_ENTRY(void, JeandleRuntimeRoutine::new_instance(Klass* klass, JavaThread* current))
  JRT_BLOCK;
#ifndef PRODUCT
    SharedRuntime::_new_instance_ctr++;         // new instance requires GC
#endif
    assert(check_jeandle_compiled_frame(current), "incorrect caller");

    if (log_is_enabled(Debug, jeandle, alloc)) {
      ResourceMark rm;
      log_debug(jeandle, alloc)("Slow path allocation for %s", klass->external_name());
    }

    // These checks are cheap to make and support reflective allocation.
    int lh = klass->layout_helper();
    // This entry can receive an ArrayKlass, so do not assume that the Klass is
    // an InstanceKlass before querying instance-only fields or casting it.
    if (!Klass::layout_helper_is_instance(lh) ||
        Klass::layout_helper_needs_slow_path(lh) ||
        !InstanceKlass::cast(klass)->is_initialized()) {
      Handle holder(current, klass->klass_holder()); // keep the klass alive
      klass->check_valid_for_instantiation(false, THREAD);
      if (!HAS_PENDING_EXCEPTION) {
        InstanceKlass::cast(klass)->initialize(THREAD);
      }
    }

    if (!HAS_PENDING_EXCEPTION) {
      // Scavenge and allocate an instance.
      Handle holder(current, klass->klass_holder()); // keep the klass alive
      oop result = InstanceKlass::cast(klass)->allocate_instance(THREAD);
      current->set_vm_result(result);

      // Pass oops back through thread local storage.  Our apparent type to Java
      // is that we return an oop, but we can block on exit from this routine and
      // a GC can trash the oop in C's return register.  The generated stub will
      // fetch the oop from TLS after any possible GC.
    }

    // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  JRT_BLOCK_END;

  // inform GC that we won't do card marks for initializing writes.
  SharedRuntime::on_slowpath_allocation_exit(current);
JRT_END

// Note: multianewarray for one dimension is handled by JeandleRuntimeRoutine::new_array.

// It's a copy of OptoRuntime::multianewarray2_C
// multianewarray for 2 dimensions
JRT_ENTRY(void, JeandleRuntimeRoutine::multianewarray2(Klass* elem_type, int len1, int len2, JavaThread* current))
#ifndef PRODUCT
  SharedRuntime::_multi2_ctr++;
#endif
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  assert(elem_type->is_klass(), "not a class");
  jint dims[2];
  dims[0] = len1;
  dims[1] = len2;
  Handle holder(current, elem_type->klass_holder()); // keep the klass alive
  oop obj = ArrayKlass::cast(elem_type)->multi_allocate(2, dims, THREAD);
  // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(obj);
JRT_END

// It's a copy of OptoRuntime::multianewarray3_C
// multianewarray for 3 dimensions
JRT_ENTRY(void, JeandleRuntimeRoutine::multianewarray3(Klass* elem_type, int len1, int len2, int len3, JavaThread* current))
#ifndef PRODUCT
  SharedRuntime::_multi3_ctr++;
#endif
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  assert(elem_type->is_klass(), "not a class");
  jint dims[3];
  dims[0] = len1;
  dims[1] = len2;
  dims[2] = len3;
  Handle holder(current, elem_type->klass_holder()); // keep the klass alive
  oop obj = ArrayKlass::cast(elem_type)->multi_allocate(3, dims, THREAD);
  // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(obj);
JRT_END

// It's a copy of OptoRuntime::multianewarray4_C
// multianewarray for 4 dimensions
JRT_ENTRY(void, JeandleRuntimeRoutine::multianewarray4(Klass* elem_type, int len1, int len2, int len3, int len4, JavaThread* current))
#ifndef PRODUCT
  SharedRuntime::_multi4_ctr++;
#endif
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  assert(elem_type->is_klass(), "not a class");
  jint dims[4];
  dims[0] = len1;
  dims[1] = len2;
  dims[2] = len3;
  dims[3] = len4;
  Handle holder(current, elem_type->klass_holder()); // keep the klass alive
  oop obj = ArrayKlass::cast(elem_type)->multi_allocate(4, dims, THREAD);
  // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(obj);
JRT_END

// It's a copy of OptoRuntime::multianewarray5_C
// multianewarray for 5 dimensions
JRT_ENTRY(void, JeandleRuntimeRoutine::multianewarray5(Klass* elem_type, int len1, int len2, int len3, int len4, int len5, JavaThread* current))
#ifndef PRODUCT
  SharedRuntime::_multi5_ctr++;
#endif
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  assert(elem_type->is_klass(), "not a class");
  jint dims[5];
  dims[0] = len1;
  dims[1] = len2;
  dims[2] = len3;
  dims[3] = len4;
  dims[4] = len5;
  Handle holder(current, elem_type->klass_holder()); // keep the klass alive
  oop obj = ArrayKlass::cast(elem_type)->multi_allocate(5, dims, THREAD);
  // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(obj);
JRT_END

// It's a copy of OptoRuntime::multianewarrayN_C
JRT_ENTRY(void, JeandleRuntimeRoutine::multianewarrayN(Klass* elem_type, arrayOopDesc* dims, JavaThread* current))
  assert(check_jeandle_compiled_frame(current), "incorrect caller");
  assert(elem_type->is_klass(), "not a class");
  assert(oop(dims)->is_typeArray(), "not an array");

  ResourceMark rm;
  jint len = dims->length();
  assert(len > 0, "Dimensions array should contain data");
  jint *c_dims = NEW_RESOURCE_ARRAY(jint, len);
  ArrayAccess<>::arraycopy_to_native<>(dims, typeArrayOopDesc::element_offset<jint>(0),
                                       c_dims, len);

  Handle holder(current, elem_type->klass_holder()); // keep the klass alive
  oop obj = ArrayKlass::cast(elem_type)->multi_allocate(len, c_dims, THREAD);
  // TODO: deoptimize_caller_frame(current, HAS_PENDING_EXCEPTION);
  current->set_vm_result(obj);
JRT_END

JRT_ENTRY(jint, JeandleRuntimeRoutine::instanceof_unloaded_or_null(Method* method, int cp_index, Klass* ex_klass, JavaThread* current))
  ResourceMark rm(current);
  constantPoolHandle cp(current, method->constants());
  // This may trigger class loading.
  Klass* catch_klass = cp->klass_at(cp_index, current);
  // If klass_at fails, the pending exception remains on the thread
  // and the stub's forward_exception_block will handle it automatically.
  if (HAS_PENDING_EXCEPTION) {
    return 0;
  }
  if (ex_klass != nullptr && ex_klass->is_subtype_of(catch_klass)) {
    return 1;
  }
  return 0;
JRT_END

JRT_LEAF(void, JeandleRuntimeRoutine::clone(oopDesc* src, oopDesc* dst,
                                          size_t object_heap_word_count))
  HeapAccess<>::clone(src, dst, object_heap_word_count);
JRT_END
