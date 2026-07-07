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

#ifndef SHARE_JEANDLE_ABSTRACT_INTERPRETER_HPP
#define SHARE_JEANDLE_ABSTRACT_INTERPRETER_HPP

#include "jeandle/__llvmHeadersBegin__.hpp"
#include "llvm/ADT/DenseMap.h"
#include "llvm/ADT/SmallPtrSet.h"
#include "llvm/ADT/SmallVector.h"
#include "llvm/IR/BasicBlock.h"
#include "llvm/IR/IRBuilder.h"
#include "llvm/IR/LLVMContext.h"

#include "jeandle/jeandleCompilation.hpp"
#include "jeandle/jeandleParseContext.hpp"
#include "jeandle/jeandleProfile.hpp"
#include "jeandle/jeandleType.hpp"

#include "jeandle/__hotspotHeadersBegin__.hpp"
#include "ci/ciMethodBlocks.hpp"
#include "ci/ciTypeFlow.hpp"
#include "ci/compilerInterface.hpp"
#include "classfile/vmIntrinsics.hpp"
#include "memory/allocation.hpp"
#include "memory/universe.hpp"
#include "utilities/bitMap.inline.hpp"

#include <optional>

// Used by the abstract interpreter to trace JVM states.
class JeandleBasicBlock;
class JeandleIntrinsicLowering;
class JsrScopeData;
class JeandleVMState : public JeandleCompilationResourceObj {
 public:

  JeandleVMState(int max_stack, int max_locals, llvm::LLVMContext *context);

  JeandleVMState* copy(bool clear_stack = false);
  JeandleVMState* copy_for_exception_handler(llvm::Value* exception_oop);

  // Check with another JeandleVMState if all stack values are same types and locals sizes are the same.
  bool match(JeandleVMState* jvm);

  // Add incoming values for phi nodes. Return false if type check fails.
  bool update_phi_nodes(JeandleVMState* income_jvm, llvm::BasicBlock* income_block, bool is_osr);

  // Stack operations:

  size_t stack_size() const { return _stack.size(); }
  size_t max_stack() const { return _stack.capacity(); }

  llvm::Value* stack_at(int index) { return _stack[index].value(); }
  BasicType    stack_type_at(int index) { return _stack[index].actual_type(); }
  BasicType    stack_computational_type_at(int index) { return _stack[index].computational_type(); }

  void push(BasicType type, llvm::Value* value);
  llvm::Value* pop(BasicType type);

  void ipush(llvm::Value* value) { push(BasicType::T_INT, value); }
  llvm::Value* ipop() { return pop(BasicType::T_INT); }

  void lpush(llvm::Value* value) { push(BasicType::T_LONG, value); }
  llvm::Value* lpop() { return pop(BasicType::T_LONG); }

  void apush(llvm::Value* value) { push(BasicType::T_OBJECT, value); }
  llvm::Value* apop() { return pop(BasicType::T_OBJECT); }

  void fpush(llvm::Value* value) { push(BasicType::T_FLOAT, value); }
  llvm::Value* fpop() { return pop(BasicType::T_FLOAT); }

  void dpush(llvm::Value* value) { push(BasicType::T_DOUBLE, value); }
  llvm::Value* dpop() { return pop(BasicType::T_DOUBLE); }

  void addrpush(llvm::Value* value) { push(BasicType::T_ADDRESS, value); }
  llvm::Value* addrpop() { return pop(BasicType::T_ADDRESS); }

  // Untyped manipulation (for dup_x1, etc.)
  void raw_push(TypedValue tv) { _stack.push_back(tv); }
  TypedValue raw_pop() { TypedValue v = _stack.back(); _stack.pop_back(); return v; }
  // Peek by JVM stack slot depth; long/double occupy two slots and therefore
  // include a null placeholder at the higher slot.
  TypedValue raw_peek(size_t depth = 0) {
    assert(depth < _stack.size(), "depth out of range");
    return _stack[_stack.size() - depth - 1];
  }
  // Peek by logical operand depth; skips the null placeholder slot used by
  // long/double values in the operand stack representation.
  TypedValue peek_value(size_t value_depth = 0) {
    size_t seen = 0;
    for (size_t i = _stack.size(); i > 0; --i) {
      TypedValue tv = _stack[i - 1];
      if (tv.is_null()) {
        continue;
      }
      if (seen == value_depth) {
        return tv;
      }
      seen++;
    }
    ShouldNotReachHere();
    return TypedValue::null_value();
  }

  // Local variables operations:

  size_t locals_size() const { return _locals.size(); }
  size_t max_locals() const { return _locals.size(); }

  void invalidate_local(int index) { _locals[index] = TypedValue::null_value(); }
  void invalidate_debug_only_locals(MethodLivenessResult raw_liveness);

  llvm::Value* locals_at(int index) { return _locals[index].value(); }
  BasicType locals_type_at(int index) { return _locals[index].actual_type(); }
  BasicType locals_computational_type_at(int index) { return _locals[index].computational_type(); }
  void set_locals_at(int index, TypedValue value) { _locals[index] = value; }

  llvm::Value* iload(int index) { return load(BasicType::T_INT, index); }
  void istore(int index, llvm::Value* value) { store(BasicType::T_INT, index, value); }

  llvm::Value* lload(int index) { return load(BasicType::T_LONG, index); }
  void lstore(int index, llvm::Value* value) { store(BasicType::T_LONG, index, value); }

  llvm::Value* aload(int index) { return load(BasicType::T_OBJECT, index); }
  void astore(int index, llvm::Value* value) { store(BasicType::T_OBJECT, index, value); }

  llvm::Value* addrload(int index) { return load(BasicType::T_ADDRESS, index); }
  void addrstore(int index, llvm::Value* value) { store(BasicType::T_ADDRESS, index, value); }

  llvm::Value* load(BasicType type, int index);
  void store(BasicType type, int index, llvm::Value* value);

  llvm::Value* fload(int index) { return load(BasicType::T_FLOAT, index); }
  void fstore(int index, llvm::Value* value) { store(BasicType::T_FLOAT, index, value); }

  llvm::Value* dload(int index) { return load(BasicType::T_DOUBLE, index); }
  void dstore(int index, llvm::Value* value) { store(BasicType::T_DOUBLE, index, value); }

  // Locks operations:
  void push_lock(LockValue lock) { assert(!lock.is_null(), "null lock"); _locks.push_back(lock); }
  LockValue pop_lock() { LockValue v = _locks.back(); _locks.pop_back(); return v; }
  size_t locks_size() const { return _locks.size(); }
  LockValue lock_at(int index) { return _locks[index]; }

  llvm::SmallVector<llvm::Value*> deopt_args(llvm::IRBuilder<> &builder,
                                             MethodLivenessResult liveness,
                                             const JeandleParseContext& parse_context,
                                             int bci,
                                             bool should_reexecute = false);

  int interpreter_frame_size_in_bytes();
 private:
  llvm::SmallVector<TypedValue> _stack;
  llvm::SmallVector<TypedValue> _locals;
  llvm::SmallVector<LockValue> _locks;

  llvm::LLVMContext* _context;

  JeandleVMState(JeandleVMState* copy_from, bool clear_stack = false);
};

class JeandleBasicBlock : public JeandleCompilationResourceObj {
 public:
  JeandleBasicBlock(int block_id, int start_bci, int limit_bci, llvm::BasicBlock* llvm_block, ciBlock* ci_block);

  // Update the JeandleVMState according to the predecessor block's stack values and locals.
  bool merge_VM_state_from(JeandleVMState* vm_state, llvm::BasicBlock* incoming, ciMethod* method, bool is_osr);

  enum Flag {
    no_flag                       = 0,
    is_compiled                   = 1 << 0,
    is_on_work_list               = 1 << 1,
    is_loop_header                = 1 << 2,
    always_uncommon_trap          = 1 << 3,
    is_jsr_continuation           = 1 << 4,
  };

  void set(Flag f)                               { _flags |= f; }
  void clear(Flag f)                             { _flags &= ~f; }
  bool is_set(Flag f) const                      { return (_flags & f) != 0; }

  llvm::SmallVector<JeandleBasicBlock*, 8>& successors() { return _successors; }
  void add_successor(JeandleBasicBlock* successor) {
    assert(successor != nullptr, "successor can not be null");
    _successors.push_back(successor);
  }

  llvm::SmallVector<JeandleBasicBlock*, 8>& predecessors() { return _predecessors; }
  void add_predecessor(JeandleBasicBlock* predecessor) {
    assert(predecessor != nullptr, "predecessor can not be null");
    _predecessors.push_back(predecessor);
  }

  int reverse_post_order() const { return _reverse_post_order; }
  void set_reverse_post_order(int order) {  _reverse_post_order = order; }

  JeandleVMState* VM_state() { return _jvm; }
  void set_VM_state(JeandleVMState* jvm) { _jvm = jvm; }

  // A normal predecessor contributes one successful VM-state merge for each
  // incoming CFG edge. Exception handlers are kept conservative because their
  // incoming states are created at individual throwing bytecodes.
  bool is_ready() const {
    return _merged_predecessor_count == _predecessors.size();
  }

  int block_id() const { return _block_id; }
  int start_bci() const { return _start_bci; }
  int limit_bci() const { return _limit_bci; }

  llvm::BasicBlock* header_llvm_block() { return _header_llvm_block; }

  llvm::BasicBlock* tail_llvm_block() { return _tail_llvm_block; }
  void set_tail_llvm_block(llvm::BasicBlock* block) { _tail_llvm_block = block; }

  bool is_exception_handler() { return _ci_block != nullptr && _ci_block->is_handler(); }
  int exception_range_start_bci() { return _ci_block->ex_start_bci(); }
  int exception_range_limit_bci() { return _ci_block->ex_limit_bci(); }
  ciBlock* ci_block() const { return _ci_block; }
  bool ends_with_ret(ciMethod* method) const;

  void set_initial_jvm(JeandleVMState* initial_jvm) { _initial_jvm = initial_jvm; }

  JsrScopeData* jsr_scope() const { return _jsr_scope; }
  void set_jsr_scope(JsrScopeData* jsr_scope) { _jsr_scope = jsr_scope; }
  void clone_metadata_from(JeandleBasicBlock* block);

 private:
  int _block_id;
  int _flags;
  int _start_bci;
  int _limit_bci;
  int _reverse_post_order;

  JeandleVMState* _jvm;
  size_t _merged_predecessor_count;

  // Use vector to allow duplicate predecessors/successors, except for exception handlers.
  llvm::SmallVector<JeandleBasicBlock*, 8> _predecessors;
  llvm::SmallVector<JeandleBasicBlock*, 8> _successors;

  llvm::BasicBlock* _header_llvm_block;
  llvm::BasicBlock* _tail_llvm_block;
  ciBlock* _ci_block;

  // The JeandleVMState recording the initial state of a block entered through
  // PHIs. If another predecessor is visited after the block was interpreted,
  // use this state to update its entry PHIs.
  JeandleVMState* _initial_jvm;
  JsrScopeData* _jsr_scope;

  bool record_predecessor_merge(bool merged);
  void initialize_VM_state_from(JeandleVMState* incoming_state, llvm::BasicBlock* incoming_block, MethodLivenessResult liveness, bool is_osr);
};

class JsrScopeData : public JeandleCompilationResourceObj {
 public:
  JsrScopeData(JsrScopeData* parent,
               int jsr_entry_bci,
               JeandleBasicBlock* jsr_continuation,
               llvm::SmallVector<JeandleBasicBlock*>& bci2block,
               ciMethod* method,
               llvm::LLVMContext* context,
               llvm::Function* llvm_func);

  JsrScopeData* parent() const { return _parent; }
  int jsr_entry_bci() const { return _jsr_entry_bci; }
  int jsr_return_address_local() const { return _jsr_ret_addr_local; }
  void set_jsr_return_address_local(int local) { _jsr_ret_addr_local = local; }
  JeandleBasicBlock* jsr_continuation() const { return _jsr_continuation; }

  llvm::SmallVector<JeandleBasicBlock*>& bci2block() { return _bci2block; }
  JeandleBasicBlock* block_at(int bci);
  bool remove_dead_blocks();

 private:
  JsrScopeData* _parent;
  int _jsr_entry_bci;
  int _jsr_ret_addr_local;
  JeandleBasicBlock* _jsr_continuation;
  llvm::SmallVector<JeandleBasicBlock*> _bci2block;
  llvm::DenseMap<JeandleBasicBlock*, JeandleBasicBlock*> _original_to_clone;
  llvm::SmallVector<JeandleBasicBlock*> _created_blocks;
  ciMethod* _method;
  llvm::LLVMContext* _context;
  llvm::Function* _llvm_func;
};

class BasicBlockBuilder : public JeandleCompilationResourceObj {
 public:
  BasicBlockBuilder(ciMethod* method, int entry_bci, llvm::LLVMContext* context, llvm::Function* llvm_func);

  llvm::SmallVector<JeandleBasicBlock*>& bci2block() { return _bci2block; }

  JeandleBasicBlock* entry_block() { return _entry_block; }
  bool has_loops() const { return _has_loops; }

  static void connect_block(JeandleBasicBlock* child_block, JeandleBasicBlock* parent_block) {
    assert(child_block != nullptr && parent_block != nullptr, "connecting nullptr");
    child_block->add_predecessor(parent_block);
    parent_block->add_successor(child_block);
  }

  bool remove_dead_blocks();

 private:
  llvm::SmallVector<JeandleBasicBlock*> _bci2block;
  ciMethod* _method;
  ciMethodBlocks* _ci_blocks;
  llvm::LLVMContext* _context;
  llvm::Function* _llvm_func;
  JeandleBasicBlock* _entry_block; // a dummy block holding initial stack/locals state.

  // For loop marking and ordering.
  // Traversal-only edges: a ret's actual continuation is resolved in its JSR scope.
  struct JsrEdges {
    llvm::SmallPtrSet<JeandleBasicBlock*, 4> rets;
    llvm::SmallVector<JeandleBasicBlock*, 4> continuations;
  };
  std::optional<JsrEdges> _jsr_edges;
  ResourceBitMap _active;
  ResourceBitMap _visited;
  bool _has_loops = false;
  int _next_block_order;
  int _entry_bci;

  void generate_blocks();
  void setup_exception_handlers();
  void setup_control_flow();
  JeandleBasicBlock* make_block_at(int bci, JeandleBasicBlock* current);

  void mark_loops();
  void mark_loops(JeandleBasicBlock* block);

  void mark_unloaded_catch_klass();

  bool is_osr() { return _entry_bci != InvocationEntryBci; }
};

// Convert java bytecodes to llvm ir.
class JeandleAbstractInterpreter : public StackObj {
 public:
  JeandleAbstractInterpreter(const JeandleParseContext& parse_context,
                             int entry_bci,
                             llvm::Module& target_module,
                             JeandleCompiledCode& code,
                             uint* trap_hist);

 private:
  friend class JeandleIntrinsicLowering;
  friend class JeandlePreserveReexecuteState;

  JeandleParseContext _parse_context;
  ciMethod* _method;
  JeandleProfile _profile; // Read-only view of the method's MDO.
  llvm::Function* _llvm_func;
  int _entry_bci;
  llvm::LLVMContext* _context;
  ciBytecodeStream _bytecodes;
  llvm::Module& _module;
  JeandleCompiledCode& _compiled_code;
  BasicBlockBuilder* _block_builder;
  llvm::IRBuilder<> _ir_builder;

  /* C2 JVMState::should_reexecute equivalent for the current intrinsic scope. */
  bool _should_reexecute = false;

  // Constructor ordering belongs to the entry receiver, even if local 0 changes.
  llvm::Value* _constructor_receiver = nullptr;
  bool _wrote_final = false;
  bool _wrote_fields = false;
  // Instance volatile writes, for the constructor-freeze leg required only
  // on non-multi-copy-atomic CPUs (C2 Parse::_wrote_volatile). The leg is
  // unreachable on every multi-copy-atomic target, where
  // support_IRIW_for_not_multiple_copy_atomic_cpu is a false constant.
  bool _wrote_volatile = false;
  bool _wrote_stable = false;
  // Record true bytecode returns, before synchronized unlock, until all writes
  // have been parsed. Helper returns for exceptions and deopt are excluded.
  llvm::SmallVector<llvm::Instruction*> _normal_return_anchors;

  // The JeandleBasicBlock and its JeandleVMState currently being interpreted.
  JeandleBasicBlock* _block;
  JeandleVMState* _jvm;
  JsrScopeData* _jsr_scope_data;

  // When do_if_branch prunes a never-taken edge into an uncommon_trap, the
  // cold Java successor receives no LLVM edge from this block and must be
  // skipped by the post-loop successor merge. Reset at the start of every
  // block.
  JeandleBasicBlock* _pruned_successor;

  // Contains all blocks to interpret. Sorted by reverse-post-order.
  llvm::SmallVector<JeandleBasicBlock*> _work_list;
  llvm::SmallVector<JsrScopeData*> _jsr_scopes;

  // Some bytecodes, such as jsr/ret, manually merge their real successors.
  bool _skip_block_successors;

  // Object & Lock for synchronized method
  LockValue _sync_lock;

  // Cumulative traps
  uint* _trap_hist;

  struct LoopCheckEntry {
    JeandleBasicBlock* header;
    JeandleBasicBlock* predecessor;
    int resume_bci;
    uint64_t count;
    bool open;
  };
  llvm::SmallVector<LoopCheckEntry, 8> _loop_check_entries;
  llvm::DenseMap<JeandleBasicBlock*, unsigned> _loop_check_entry_for_block;

  void prepare_loop_check_entries();
  llvm::BasicBlock* create_loop_check_entry(JeandleBasicBlock* header, JeandleBasicBlock* predecessor,
                                          llvm::BasicBlock* incoming, JeandleVMState* state);
  bool has_loop_check_permission(int bci);
  bool interpret_pure_bytecode(Bytecodes::Code code);

  // Reuse BasicLock stack slots within the current LLVM function: each monitor
  // nesting level maps to a fixed slot. Inline currently cannot reuse BasicLock
  // slots across caller/callee functions because the slot is a function-local
  // alloca. A later LLVM pass should hoist or merge these slots after inlining.
  llvm::SmallVector<llvm::Value*> _basic_lock_slots;

  bool needs_new_basic_lock_slot(int monitor_nest_level) {
    return (int)_basic_lock_slots.size() <= monitor_nest_level;
  };

  void add_basic_lock_slot(llvm::Value* basic_lock) {
    assert(basic_lock != nullptr, "basic_lock should not be nullptr");
    return _basic_lock_slots.push_back(basic_lock);
  };

  llvm::Value* basic_lock_slot_at(int index) {
    assert(index >= 0 && index < (int)_basic_lock_slots.size(), "index out of bound");
    return _basic_lock_slots[index];
  };

  bool is_osr() { return _entry_bci != InvocationEntryBci; }

  void initialize_VM_state();
  void initialize_VM_state_from_osr_buffer(JeandleVMState* initial_jvm, llvm::Value* osr_buffer);
  void check_interpreter_type(ciTypeFlow::Block* osr_entry_block,
                              MethodLivenessResult* live_locals,
                              const ResourceBitMap* live_oops);
  llvm::Value* ensure_orig_pc_slot();
  void interpret();
  void interpret_block(JeandleBasicBlock* block);

  void add_to_work_list(JeandleBasicBlock* block);
  void add_to_work_list(JeandleBasicBlock* block, JsrScopeData* jsr_scope);

  llvm::SmallVector<JeandleBasicBlock*>& current_bci2block();
  JeandleBasicBlock* block_at(int bci);
  bool parsing_jsr() const { return _jsr_scope_data != nullptr; }
  JsrScopeData* push_scope_for_jsr(JeandleBasicBlock* jsr_continuation, int jsr_dest_bci);
  bool remove_dead_jsr_blocks();

  // Bytecode related process:
  void load_constant();
  void do_aload(int index);
  void do_astore(int index);
  void increment();
  void if_zero(llvm::CmpInst::Predicate p);
  void if_icmp(llvm::CmpInst::Predicate p);
  void if_acmp(llvm::CmpInst::Predicate p);
  void if_null(llvm::CmpInst::Predicate p);
  // Shared emission for if_* helpers. Either prunes a strict-zero edge into
  // an uncommon_trap, or emits a two-way branch with MDO weights. It consumes
  // the if operands after emitting a pruned trap's deopt bundle but before
  // merging normal Java successors.
  void do_if_branch(llvm::Value* cond, unsigned operands);
  bool path_is_suitable_for_unstable_if_prune(int bci, JeandleProfile::BranchCounts counts);
  void attach_branch_weights(llvm::BranchInst* br, int bci);
  void attach_switch_weights(llvm::SwitchInst* switch_inst, int bci);
  void fcmp(BasicType type, bool true_if_unordered);
  void lcmp();
  void merge_into_exception_handler(JeandleBasicBlock* handler_block);
  void goto_bci(int bci);
  void jsr(int dest);
  void ret(int index);
  void lookup_switch();
  void table_switch();
  void invoke();
  llvm::BasicBlock* check_link_to_receiver(ciMethod* target, const ciTypeStackSlotEntries* profile);
  static bool is_intrinsic_enabled(vmIntrinsics::ID id);
  bool try_lower_intrinsic(const ciMethod* target);

  // Emit a Java call with pre-built argument values. Does NOT touch the JVM
  // stack — the caller manages stack discipline. call_does_dispatch is the
  // result of call-site target analysis and may differ from the bytecode kind.
  llvm::InvokeInst* emit_java_call(ciMethod* target,
                                   ciKlass* declared_holder,
                                   const ciSignature* method_signature,
                                   llvm::ArrayRef<llvm::Value*> args,
                                   bool has_receiver,
                                   bool is_method_handle_invoke,
                                   Bytecodes::Code bc,
                                   bool call_does_dispatch,
                                   bool deoptimize_on_exception = false,
                                   bool result_is_non_null = false);
  void stack_op(Bytecodes::Code code);
  void shift_op(BasicType type, Bytecodes::Code code);
  bool guard_profiled_type(llvm::Value* obj, ciKlass* target);
  void checkcast();
  void instanceof(int klass_index);
  void arith_op(BasicType type, Bytecodes::Code code);

  llvm::CallInst*   call_java_op(llvm::StringRef java_op,
                                 llvm::ArrayRef<llvm::Value*> args,
                                 llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle = {});
  llvm::InvokeInst* call_java_op_ex(llvm::StringRef java_op, llvm::ArrayRef<llvm::Value*> args,
                                    llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle = {},
                                    bool deoptimize_on_exception = false);
  llvm::CallInst*   create_call(llvm::FunctionCallee callee,
                                llvm::ArrayRef<llvm::Value*> arg,
                                llvm::CallingConv::ID calling_conv,
                                llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle = {});
  llvm::InvokeInst* create_call_ex(llvm::FunctionCallee callee,
                                   llvm::ArrayRef<llvm::Value*> arg,
                                   llvm::CallingConv::ID calling_conv,
                                   llvm::ArrayRef<llvm::OperandBundleDef> deopt_bundle = {},
                                   bool deoptimize_on_exception = false);

  llvm::OperandBundleDef create_current_deopt_bundle();

  void add_safepoint_poll();
  void add_return_safepoint_poll();

  llvm::SmallVector<JeandleBasicBlock*>& bci2block() { return _block_builder->bci2block(); }

  llvm::Value* load_oop_constant(ciObject* object);
  TypedValue constant_to_value(ciConstant con);

  // Implementation of _get* and _put* bytecodes.
  void do_getstatic() { do_field_access(true, true); }
  void do_getfield() { do_field_access(true, false); }
  void do_putstatic() { do_field_access(false, true); }
  void do_putfield() { do_field_access(false, false); }

  // Common code for making initial checks and forming addresses.
  void do_field_access(bool is_get, bool is_static);

  // Helper methods for field access.
  llvm::Value* compute_instance_field_address(llvm::Value* obj, int offset);
  llvm::Value* compute_static_field_address(ciInstanceKlass* holder, int offset);
  llvm::Value* load_from_address(llvm::Value* addr, BasicType type,
                                 llvm::AtomicOrdering ordering, bool is_java_value = false);
  void store_to_address(llvm::Value* addr, llvm::Value* value, BasicType type,
                        llvm::AtomicOrdering ordering);

  void do_get_xxx(ciField* field, bool is_static);
  void do_put_xxx(ciField* field, bool is_static);

  void arraylength();
  llvm::Value* load_object_klass(llvm::Value* obj);
  llvm::Value* get_layout_helper(llvm::Value* klass, jint& constant_value);

  // Implementation of array *aload and *astore bytecodes.
  void do_array_load(BasicType basic_type);
  void do_array_store(BasicType basic_type);
  llvm::Value* do_array_load_inner(BasicType basic_type, llvm::Type* load_type);
  void do_array_store_inner(BasicType basic_type, llvm::Type* store_type, llvm::Value* value);
  void array_store_check(llvm::Value* value, llvm::Value* array_ref);
  llvm::Value* compute_array_element_address(BasicType basic_type, llvm::Type* type);

  typedef struct {
    llvm::BasicBlock* _unwind_dest;
    llvm::BasicBlock* _normal_dest;
  } DispatchedDest;

  DispatchedDest dispatch_exception_for_invoke(
      bool deoptimize_on_exception = false); // Dispatch exceptions raised by invoke.
  // Generate a series of IR to dispatch an exception to its handler.
  void dispatch_exception_to_handler(llvm::Value* exception_oop, llvm::LandingPadInst* landingpad = nullptr);
  void throw_exception(llvm::Value* exception_oop, llvm::LandingPadInst* landingpad = nullptr);
  void uncommon_trap_if_should_post_on_exceptions(Deoptimization::DeoptReason reason);
  bool has_exception_handler();
  bool builtin_throw_is_hot(Deoptimization::DeoptReason reason);
  void create_check_branch(llvm::Value* ok, llvm::BasicBlock* pass, llvm::BasicBlock* fail,
                           Deoptimization::DeoptReason reason, bool hot, bool allow_widen = true);
  void builtin_throw(Deoptimization::DeoptReason reason, llvm::BasicBlock* insert_block) {
    builtin_throw(reason, insert_block, builtin_throw_is_hot(reason), nullptr);
  }
  void builtin_throw(Deoptimization::DeoptReason reason, llvm::BasicBlock* insert_block,
                     bool treat_throw_as_hot, llvm::Value* original_check);

  void newarray(int element_type);
  void anewarray(int klass_index);
  void do_unified_newarray(Klass* array_klass);
  void multianewarray();

  // Builds the call to the jeandle.new_array JavaOp for the bytecode path, folding the
  // size/base/max args from array_klass->layout_helper() into i32 constants so the fast path
  // in template.ll collapses tight. Used by do_unified_newarray and multianewarray's
  // dimensions-array allocation. The reflection path (JeandleIntrinsicLowering::lower_new_array)
  // decodes layout_helper at runtime instead and shares emit_array_size_in_bytes.
  llvm::Value* emit_array_length(llvm::Value* array_oop);
  // The uninitialized/defer_initialization_membar pair serves tightly coupled
  // initializers (see the jeandle.new_array template): the caller overwrites
  // every payload byte before the array escapes and re-issues the publication
  // barrier itself, so the allocation skips the bulk zeroing.
  llvm::InvokeInst* emit_jeandle_newarray(
      llvm::Value* array_klass, llvm::Value* length,
      llvm::Value** return_size_val = nullptr,
      bool deoptimize_on_exception = false,
      bool uninitialized = false,
      bool defer_initialization_membar = false);

  // Builds the array size_in_bytes expression shared by the bytecode and reflection
  // allocation paths. Mirrors C2's GraphKit::new_array size computation.
  llvm::Value* emit_array_size_in_bytes(llvm::Value* length, llvm::Value* log2_element_size,
                                        llvm::Value* header_size, jint round_mask);

  llvm::InvokeInst* new_instance(
      llvm::Value* klass, llvm::Value* extra_slow_test,
      llvm::Value** return_size_val = nullptr,
      bool deoptimize_on_exception = false);

  // Implementation of _new
  void do_new();

  void shared_lock(LockValue lock);
  void shared_unlock(LockValue lock);
  void monitorenter();
  void monitorexit();

  // Emit the single complete monitorenter JavaOp (fast+slow path folded into
  // the JavaOp body). Shared by the common path and the
  // DiagnoseSyncOnValueBasedClasses path in shared_lock.
  void emit_monitorenter_java_op(LockValue lock);

  // Assert that an object is non-null: continue on the non-null path and
  // route the null path to the null-check failure handler.
  void null_check(llvm::Value* obj, bool allow_widen = true);
  // Assert that an object is null: keep the null path and deoptimize the
  // unexpected non-null path.
  void null_assert(llvm::Value* obj);

  void zero_check(llvm::Value* divisor);

  void array_access_check(llvm::Value* array_oop, llvm::Value* index);

  void uncommon_trap(Deoptimization::DeoptReason, Deoptimization::DeoptAction,
                     llvm::BasicBlock* insert_block = nullptr, llvm::Value* original_check = nullptr);
  void uncommon_trap(int trap_request, llvm::BasicBlock* insert_block = nullptr, llvm::Value* original_check = nullptr);

  void return_current(llvm::Value* value);

  // Register finalizers on return from Object::<init>
  void call_register_finalizer();

  void clinit_barrier(ciInstanceKlass* ik, ciMethod* context);
  void guard_klass_being_initialized(llvm::Value* klass);
  void guard_init_thread(llvm::Value* klass);

  void accumulate_trap_counts_from_mdo(ciMethod *method);
  uint trap_count(uint r) const {
    assert(r < MethodData::_trap_hist_limit, "trap reason overflow");
    return _trap_hist[r];
  }
  void set_trap_count(uint r, uint c) {
    assert(r < MethodData::_trap_hist_limit, "trap reason overflow");
    _trap_hist[r] = c;
  }
  bool too_many_traps(ciMethod *method, int bci, Deoptimization::DeoptReason reason);
  bool too_many_traps(Deoptimization::DeoptReason reason);
};

// C2 PreserveReexecuteState equivalent. Keep the reexecute marker scoped so
// every deopt bundle emitted while lowering an intrinsic observes one state.
// The Jeandle prefix avoids colliding with C2's global helper of the same name.
class JeandlePreserveReexecuteState : public StackObj {
 public:
  explicit JeandlePreserveReexecuteState(JeandleAbstractInterpreter* interp);
  ~JeandlePreserveReexecuteState();

 private:
  JeandleAbstractInterpreter* _interp;
  bool _saved;
};

#endif // SHARE_JEANDLE_ABSTRACT_INTERPRETER_HPP
