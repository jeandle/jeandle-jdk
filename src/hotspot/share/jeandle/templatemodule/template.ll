;
; Copyright (c) 2025, the Jeandle-JDK Authors. All Rights Reserved.
; DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.

; This code is free software; you can redistribute it and/or modify it
; under the terms of the GNU General Public License version 2 only, as
; published by the Free Software Foundation.

; This code is distributed in the hope that it will be useful, but WITHOUT
; ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
; FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
; version 2 for more details (a copy is included in the LICENSE file that
; accompanied this code).

; You should have received a copy of the GNU General Public License version
; 2 along with this work; if not, write to the Free Software Foundation,
; Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
;

; This file defines some LLVM functions which we call them "JavaOp". Each JavaOp represents a high-level java
; operation. These functions will be used by some passes to do Java-related optimizations. After corresponding
; optimizations, JavaOp will be inlined(lowered) by JavaOperationLower passes.

; =============================================================================================================
; Declare these runtime-related constants as global variables. The VM will define them as constants during
; Jeandle compiler initialization time.
;

; We use a null personality function for exception handlers.
@jeandle.personality = global ptr null

; Kept opaque until scoped loop-check optimization consumes the checkpoint.
declare noundef i1 @jeandle.loop.anchor.condition() nounwind willreturn memory(inaccessiblemem: readwrite)

; Resolved after inlining when the consumers of the profiled argument are known.
declare noundef i1 @jeandle.argument.null.profile(ptr addrspace(1) nocapture, i1) nounwind willreturn memory(inaccessiblemem: readwrite)

; Debug mode
@DEBUG_MODE = external global i1

; Widest usable vector width for the string kernels (AVX-512 VL+BW with a 64
; byte MaxVectorSize on x86, false elsewhere). Constant at JVM start; kernels
; branch on it so the optimizer folds away the unused width.
@VM_Version.string_vector_512bit = external global i1

; Widest usable vector width for the array-hash kernels (AVX-512F with a 64
; byte MaxVectorSize on x86, false elsewhere); same constant-folding model.
@VM_Version.hashcode_vector_512bit = external global i1

; System word size
@WordSize = external global i64

; Byte offsets of Array<Klass*> structure fields.
@KlassArray.base_offset_in_bytes = external global i32
@KlassArray.length_offset_in_bytes = external global i32

; Byte offsets of arrayOopDesc structure fields.
@arrayOopDesc.length_offset_in_bytes = external global i32
; Per-element-type array base offset. Consumed by the LLVM-side partial escape
; analyzer (VMConstants::fromModule) so it can compute element addresses for
; virtualised arrays. The .int member predates the others.
@arrayOopDesc.base_offset_in_bytes.boolean = external global i32
@arrayOopDesc.base_offset_in_bytes.byte    = external global i32
@arrayOopDesc.base_offset_in_bytes.char    = external global i32
@arrayOopDesc.base_offset_in_bytes.short   = external global i32
@arrayOopDesc.base_offset_in_bytes.int     = external global i32
@arrayOopDesc.base_offset_in_bytes.long    = external global i32
@arrayOopDesc.base_offset_in_bytes.float   = external global i32
@arrayOopDesc.base_offset_in_bytes.double  = external global i32
@arrayOopDesc.base_offset_in_bytes.object  = external global i32
; Per-element-type array element size in bytes. Same delivery model; consumed
; by VMConstants::fromModule alongside the base offsets.
@arrayOopDesc.element_size.boolean = external global i32
@arrayOopDesc.element_size.byte    = external global i32
@arrayOopDesc.element_size.char    = external global i32
@arrayOopDesc.element_size.short   = external global i32
@arrayOopDesc.element_size.int     = external global i32
@arrayOopDesc.element_size.long    = external global i32
@arrayOopDesc.element_size.float   = external global i32
@arrayOopDesc.element_size.double  = external global i32
@arrayOopDesc.element_size.object  = external global i32

; JVM access flag bits from accessFlags.hpp, injected by the VM.
@AccessFlags.jvm_acc_public = external global i32
@AccessFlags.jvm_acc_final = external global i32
@AccessFlags.jvm_acc_abstract = external global i32
@AccessFlags.jvm_acc_interface = external global i32
@AccessFlags.jvm_acc_is_hidden_class = external global i32
@AccessFlags.jvm_acc_written_flags = external global i32

; Byte offsets for Klass structure fields.
@Klass.access_flags_offset = external global i32
@Klass.super_offset = external global i32
@Klass.java_mirror_offset = external global i32
@Klass.layout_helper_offset = external global i32
@Klass.modifier_flags_offset = external global i32
@java_lang_Object.klass = external global i64
@java_lang_Class.klass = external global i64
@Klass.secondary_super_cache_offset = external global i32
@Klass.secondary_supers_offset = external global i32
@JeandleRuntimeRoutine.check_secondary_supers = external global i64
@Klass.super_check_offset_offset = external global i32
@ObjArrayKlass.element_klass_offset = external global i32

; InstanceKlass initialization state used by klass_is_initialized.
@InstanceKlass.init_state_offset = external global i32
@InstanceKlass.fully_initialized = external global i8

; Byte offsets for oopDesc structure fields.
@oopDesc.klass_offset_in_bytes = external global i32
@oopDesc.mark_offset_in_bytes = external global i32
@instanceOopDesc.base_offset_in_bytes = external global i32

; Byte offsets for JavaThread structure fields.
@JavaThread.tlab_end_offset = external global i64
@JavaThread.tlab_top_offset = external global i64
@JavaThread.tlab_pf_top_offset = external global i64

; Byte offsets for markWord structure fields.
@markWord.prototype_value = external global i64

; Global vm options
@VMOptions.UseTLAB = external global i1
@VMOptions.ZeroTLAB = external global i1
@VMOptions.ReduceBulkZeroing = external global i1
@VMOptions.ReduceInitialCardMarks = external global i1
@Jeandle.FreshArrayCopyRequiresGCBarriers = external global i1
@VMOptions.AllocateInstancePrefetchLines = external global i32
@VMOptions.AllocatePrefetchLines = external global i32
; Heap layout switches consumed by VMConstants::fromModule on the LLVM side.
@VMOptions.UseCompressedClassPointers = external global i1
@VMOptions.UseCompressedOops = external global i1

; Arraycopy optimization thresholds supplied by HotSpot at startup.
@VMOptions.ArrayOperationPartialInlineSize = external global i32
@VMOptions.ArrayCopyLoadStoreMaxElem = external global i32

; Byte offsets for java.lang.ref.Reference instance fields.
@java_lang_ref_Reference.referent_offset = external global i32

; Byte offset of the represented Klass* in java.lang.Class.
@java_lang_Class.klass_offset = external global i32

; Byte offset of the cached array klass in java.lang.Class (injected field).
; Stores the array Klass* for this component type once the array type has been loaded.
; Zero/null means the array klass has not yet been resolved.
@java_lang_Class.array_klass_offset = external global i32

; Byte offsets for BasicLock structure fields.
@BasicLock.displaced_header_offset_in_bytes = external global i32

; Byte offsets for JavaThread structure fields.
@JavaThread.held_monitor_count_offset = external global i32
@JavaThread.lock_stack_end = external global i32
@JavaThread.lock_stack_top_offset = external global i32

; Byte offsets for ObjectMonitor structure fields.
@ObjectMonitor.EntryList_offset_no_monitor_value = external global i32
@ObjectMonitor.cxq_offset_no_monitor_value = external global i32
@ObjectMonitor.owner_offset_no_monitor_value = external global i32
@ObjectMonitor.recursions_offset_no_monitor_value = external global i32
@ObjectMonitor.succ_offset_no_monitor_value = external global i32
@ObjectMonitor.ANONYMOUS_OWNER = external global i64

; Static constants in markWord
@markWord.clear_lock_mask = external global i64
@markWord.monitor_value = external global i64
@markWord.unlocked_value = external global i64
@markWord.unused_mark_value = external global i64

; Global definitions
@JVM_ACC_IS_VALUE_BASED_CLASS = external global i32
@JVM_ACC_HAS_FINALIZER = external global i32
@oopSize = external global i32
@check_recursive_mask_value = external global i64

; Byte offsets for G1ThreadLocalData structure fields.
@G1ThreadLocalData.satb_mark_queue_active_offset = external global i32
@G1ThreadLocalData.satb_mark_queue_index_offset = external global i32
@G1ThreadLocalData.satb_mark_queue_buffer_offset = external global i32
@G1ThreadLocalData.dirty_card_queue_index_offset = external global i32
@G1ThreadLocalData.dirty_card_queue_buffer_offset = external global i32

; Card table constants
@CardTable.card_shift = external global i64
@ci_card_table_address = external global i64
@HeapRegion.LogOfHRGrainBytes = external global i64
@G1CardTable.g1_young_card_val = external global i8
@G1CardTable.dirty_card_val = external global i8

; Address for G1BarrierSetRuntime functions.
@G1BarrierSetRuntime.write_ref_field_pre_entry = external global i64
@G1BarrierSetRuntime.write_ref_field_post_entry = external global i64

; Address for the monitorexit slow-path routine (SharedRuntime::complete_monitor_unlocking_C).
; It is a direct routine with reachable=false, so the monitorexit slow paths call it via this
; baked absolute address (load + inttoptr + indirect call) rather than a PC-relative branch.
@SharedRuntime.complete_monitor_unlocking_C = external global i64

; Address for the string-indexOf linear fallback (JeandleRuntimeRoutine::string_indexof_linear).
; Like the monitorexit routine above, it is a libjvm function outside the code cache and a
; direct routine with reachable=false: the search kernel calls it through this baked absolute
; address rather than a PC-relative branch to a routine-call relocation.
@JeandleRuntimeRoutine.string_indexof_linear = external global i64
@Jeandle.string_equals_batch = external global i64

declare hotspotcc void @jeandle.membar_allocation_init(ptr addrspace(1) captures(none)) nounwind willreturn "gc-leaf-function"

declare hotspotcc void @jeandle.clone_payload(ptr addrspace(1), i64, ptr addrspace(1), i64, i64, i1)

; Helpers marked "jeandle.template-helper" have only IR callers. The inline
; parser can look up other JavaOps by name while materializing a callee.
; After inlining, LLVM can prune private JavaOps with no live IR users.
; Keep private entry points that acquire callers from later passes until lowering.
@llvm.used = appending addrspace(1) global [12 x ptr] [
  ptr @jeandle.card_table_barrier,
  ptr @jeandle.g1_pre_barrier,
  ptr @jeandle.g1_post_barrier,
  ptr @jeandle.pre_barrier,
  ptr @jeandle.pre_barrier_loaded,
  ptr @jeandle.g1_pre_barrier_loaded_narrow,
  ptr @jeandle.post_barrier,
  ptr @jeandle.encode_heap_oop,
  ptr @jeandle.decode_heap_oop,
  ptr @jeandle.clone_payload,
  ptr @jeandle.new_array,
  ptr @jeandle.zero_heap_words
], section "llvm.metadata"

declare hotspotcc ptr addrspace(0) @jeandle.decode_klass(i32)
declare hotspotcc i32 @jeandle.encode_klass(ptr addrspace(0))

declare hotspotcc ptr addrspace(1) @jeandle.decode_heap_oop(ptr addrspace(3))
declare hotspotcc ptr addrspace(3) @jeandle.encode_heap_oop(ptr addrspace(1))

; Load klass pointer from oop
; lower-phase=1: survive JavaOperationLower(0) so the call reaches PEA, which
; folds it via foldLoadKlass (a virtual object's klass is a compile-time
; constant). At lower-phase=0 the body is expanded before PEA, exposing a raw
; load of the object's klass header; resolveAccess returns nullopt for header
; offsets and processLoad marks the object ineligible — defeating
; virtualization for any virtual receiver whose klass is inspected (e.g. the
; load_klass inside instanceof's expansion on a virtual receiver). Non-virtual
; receivers are unaffected: the call survives to JavaOperationLower(1) and the
; same body is inlined there.
; Receiver operations consume checked oops. Their parameter attributes express
; that contract; callers still perform the Java null check before the call.
define hotspotcc noundef nonnull ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) noundef nonnull nocapture %oop) noinline "lower-phase"="1" #0 {
  %klass_offset = load i32, ptr @oopDesc.klass_offset_in_bytes
  %klass_addr = getelementptr inbounds i8, ptr addrspace(1) %oop, i32 %klass_offset

  %use_compressed = load i1, ptr @VMOptions.UseCompressedClassPointers
  br i1 %use_compressed, label %compressed, label %uncompressed

compressed:
  %narrow = load atomic i32, ptr addrspace(1) %klass_addr unordered, align 4
  %decoded = call hotspotcc ptr addrspace(0) @jeandle.decode_klass(i32 %narrow)
  ret ptr addrspace(0) %decoded

uncompressed:
  %wide = load atomic ptr addrspace(0), ptr addrspace(1) %klass_addr unordered, align 8, !nonnull !3, !noundef !3
  ret ptr addrspace(0) %wide
}

; Test whether a previously loaded dynamic Klass is exactly the expected Klass.
; Profile devirtualization shares one phase-1 load across all exact checks for
; a receiver. JavaType traces actual_klass back to that load for path-sensitive
; type propagation before JavaOperationLower(1) expands both operations.
define hotspotcc i1 @jeandle.check_exact_klass(ptr addrspace(0) noundef nonnull nocapture %expected_klass, ptr addrspace(0) noundef nonnull nocapture %actual_klass) noinline "lower-phase"="1" #0 {
  %is_exact = icmp eq ptr addrspace(0) %actual_klass, %expected_klass
  ret i1 %is_exact
}

; Load the reference Klass represented by a java.lang.Class mirror. Primitive
; mirrors contain a null Klass*. Keeping this as a phase-1 JavaOp lets
; ConstantFieldFolding answer the query from a constant mirror before exposing
; the VM-injected field load.
define hotspotcc ptr addrspace(0) @jeandle.load_mirror_klass(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass_offset = load i32, ptr @java_lang_Class.klass_offset
  %klass_addr = getelementptr inbounds i8, ptr addrspace(1) %mirror, i32 %klass_offset
  %klass = load atomic ptr addrspace(0), ptr addrspace(1) %klass_addr unordered, align 8
  ret ptr addrspace(0) %klass
}

; Semantic Klass queries remain visible to constant folding until phase 1.
define hotspotcc i32 @jeandle.klass_modifiers(ptr noundef nonnull nocapture readonly %klass) noinline memory(read) "lower-phase"="1" #0 {
entry:
  %offset = load i32, ptr @Klass.modifier_flags_offset
  %address = getelementptr inbounds i8, ptr %klass, i32 %offset
  %flags = load atomic i32, ptr %address unordered, align 4
  ret i32 %flags
}

define hotspotcc i32 @jeandle.klass_access_flags(ptr noundef nonnull nocapture readonly %klass, i32 %mask) noinline memory(read) "lower-phase"="1" #0 {
entry:
  %offset = load i32, ptr @Klass.access_flags_offset
  %address = getelementptr inbounds i8, ptr %klass, i32 %offset
  %flags = load atomic i32, ptr %address unordered, align 4
  %masked = and i32 %flags, %mask
  ret i32 %masked
}

define private hotspotcc ptr @jeandle.klass_super(ptr noundef nonnull nocapture readonly %klass) noinline memory(read) "lower-phase"="1" #0 {
entry:
  %offset = load i32, ptr @Klass.super_offset
  %address = getelementptr inbounds i8, ptr %klass, i32 %offset
  %super = load atomic ptr, ptr %address unordered, align 8
  ret ptr %super
}

define private hotspotcc noundef nonnull ptr addrspace(1) @jeandle.klass_mirror(ptr noundef nonnull nocapture readonly %klass) noinline memory(read) "lower-phase"="1" #0 {
entry:
  %offset = load i32, ptr @Klass.java_mirror_offset
  %address = getelementptr inbounds i8, ptr %klass, i32 %offset
  %handle = load atomic ptr, ptr %address unordered, align 8, !nonnull !3, !noundef !3
  %mirror = load atomic ptr addrspace(1), ptr %handle unordered, align 8, !nonnull !3, !noundef !3
  ret ptr addrspace(1) %mirror
}

; Load Klass::layout_helper from a Klass pointer. Keeping this as a phase-1
; JavaOp lets ConstantFieldFolding answer the query while the Klass is still a
; compile-time constant; unresolved queries lower to the ordinary VM load.
define hotspotcc i32 @jeandle.layout_helper(ptr addrspace(0) noundef nonnull nocapture readonly %klass) noinline "lower-phase"="1" #0 {
entry:
  %layout_helper_offset = load i32, ptr @Klass.layout_helper_offset
  %layout_helper_addr = getelementptr inbounds i8, ptr addrspace(0) %klass, i32 %layout_helper_offset
  %layout_helper = load atomic i32, ptr addrspace(0) %layout_helper_addr unordered, align 4
  ret i32 %layout_helper
}

; Resolve the array Klass for a nonnull component mirror. A constant mirror
; can use the compiler's ciArrayKlass query; dynamic mirrors use the acquire
; load of the cache, with null requesting the Java allocation fallback.
define private hotspotcc ptr @jeandle.load_mirror_array_klass(ptr addrspace(1) nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %offset = load i32, ptr @java_lang_Class.array_klass_offset
  %addr = getelementptr inbounds i8, ptr addrspace(1) %mirror, i32 %offset
  %klass = load atomic ptr, ptr addrspace(1) %addr acquire, align 8
  ret ptr %klass
}

; Keep complete Class properties visible until mirror merges are simplified.
define private hotspotcc i32 @jeandle.class_is_array(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %primitive_result, label %reference
primitive_result:
  ret i32 0
reference:
  %layout = call hotspotcc i32 @jeandle.layout_helper(ptr %klass)
  %test = icmp slt i32 %layout, 0
  %result = zext i1 %test to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.class_is_interface(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %primitive_result, label %reference
primitive_result:
  ret i32 0
reference:
  %mask = load i32, ptr @AccessFlags.jvm_acc_interface
  %flags = call hotspotcc i32 @jeandle.klass_access_flags(ptr %klass, i32 %mask)
  %test = icmp ne i32 %flags, 0
  %result = zext i1 %test to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.class_is_primitive(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  %result = zext i1 %primitive to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.class_is_hidden(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %primitive_result, label %reference
primitive_result:
  ret i32 0
reference:
  %mask = load i32, ptr @AccessFlags.jvm_acc_is_hidden_class
  %flags = call hotspotcc i32 @jeandle.klass_access_flags(ptr %klass, i32 %mask)
  %test = icmp ne i32 %flags, 0
  %result = zext i1 %test to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.class_get_modifiers(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %primitive_result, label %reference
primitive_result:
  %public = load i32, ptr @AccessFlags.jvm_acc_public
  %final = load i32, ptr @AccessFlags.jvm_acc_final
  %abstract = load i32, ptr @AccessFlags.jvm_acc_abstract
  %public_final = or i32 %public, %final
  %primitive_flags = or i32 %public_final, %abstract
  ret i32 %primitive_flags
reference:
  %result = call hotspotcc i32 @jeandle.klass_modifiers(ptr %klass)
  ret i32 %result
}

define private hotspotcc i32 @jeandle.class_get_access_flags(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %primitive_result, label %reference
primitive_result:
  %public = load i32, ptr @AccessFlags.jvm_acc_public
  %final = load i32, ptr @AccessFlags.jvm_acc_final
  %abstract = load i32, ptr @AccessFlags.jvm_acc_abstract
  %public_final = or i32 %public, %final
  %primitive_flags = or i32 %public_final, %abstract
  ret i32 %primitive_flags
reference:
  %mask = load i32, ptr @AccessFlags.jvm_acc_written_flags
  %flags = call hotspotcc i32 @jeandle.klass_access_flags(ptr %klass, i32 %mask)
  ret i32 %flags
}

; Java superclass semantics remain visible through mirror merges and loops.
define private hotspotcc ptr addrspace(1) @jeandle.class_get_superclass(ptr addrspace(1) noundef nonnull nocapture readonly %mirror) noinline "lower-phase"="1" #0 {
entry:
  %klass = call hotspotcc ptr @jeandle.load_mirror_klass(ptr addrspace(1) %mirror)
  %primitive = icmp eq ptr %klass, null
  br i1 %primitive, label %null_result, label %reference
reference:
  %mask = load i32, ptr @AccessFlags.jvm_acc_interface
  %flags = call hotspotcc i32 @jeandle.klass_access_flags(ptr %klass, i32 %mask)
  %interface = icmp ne i32 %flags, 0
  br i1 %interface, label %null_result, label %non_interface
non_interface:
  %result = call hotspotcc ptr addrspace(1) @jeandle.klass_get_superclass(ptr %klass)
  ret ptr addrspace(1) %result
null_result:
  ret ptr addrspace(1) null
}

; Java superclass of a concrete object Klass, which cannot be an interface or
; primitive. Arrays return Object independently of their internal super chain.
define hotspotcc ptr addrspace(1) @jeandle.klass_get_superclass(ptr noundef nonnull nocapture readonly %klass) noinline memory(read) "lower-phase"="1" #0 {
entry:
  %layout = call hotspotcc i32 @jeandle.layout_helper(ptr %klass)
  %array = icmp slt i32 %layout, 0
  br i1 %array, label %array_result, label %ordinary
array_result:
  %object_bits = load i64, ptr @java_lang_Object.klass
  %object_klass = inttoptr i64 %object_bits to ptr
  %object_mirror = call hotspotcc ptr addrspace(1) @jeandle.klass_mirror(ptr %object_klass)
  ret ptr addrspace(1) %object_mirror
ordinary:
  %super = call hotspotcc ptr @jeandle.klass_super(ptr %klass)
  %root = icmp eq ptr %super, null
  br i1 %root, label %null_result, label %super_result
super_result:
  %super_mirror = call hotspotcc ptr addrspace(1) @jeandle.klass_mirror(ptr %super)
  ret ptr addrspace(1) %super_mirror
null_result:
  ret ptr addrspace(1) null
}

; Query a Klass' current initialization state. Keeping this opaque through
; phase 0 lets ConstantFieldFolding replace the query with true for a constant
; Klass already known by the VM to be initialized. Otherwise phase 1 lowers it
; to the runtime state load, preserving later class initialization.
define private hotspotcc i1 @jeandle.klass_is_initialized(ptr addrspace(0) noundef nonnull nocapture readonly %klass) noinline "lower-phase"="1" #0 {
entry:
  %init_state_offset = load i32, ptr @InstanceKlass.init_state_offset
  %init_state_addr = getelementptr inbounds i8, ptr addrspace(0) %klass, i32 %init_state_offset
  %init_state = load volatile i8, ptr addrspace(0) %init_state_addr, align 1
  %fully_initialized = load i8, ptr @InstanceKlass.fully_initialized
  %is_initialized = icmp eq i8 %init_state, %fully_initialized
  ret i1 %is_initialized
}

; Load the element Klass from an ObjArrayKlass.
define hotspotcc noundef nonnull ptr addrspace(0) @jeandle.load_array_element_klass(ptr addrspace(0) noundef nonnull nocapture %array_klass) noinline "lower-phase"="1" #0 {
  %element_klass_offset = load i32, ptr @ObjArrayKlass.element_klass_offset
  %element_klass_addr = getelementptr inbounds i8, ptr addrspace(0) %array_klass, i32 %element_klass_offset
  %element_klass = load atomic ptr addrspace(0), ptr addrspace(0) %element_klass_addr unordered, align 8, !nonnull !3, !noundef !3
  ret ptr addrspace(0) %element_klass
}

; This is the slow path for subtype checking when the fast path fails.
define private hotspotcc i1 @jeandle.check_klass_subtype_slow_path(ptr addrspace(0) noundef nonnull nocapture %sub_klass, ptr addrspace(0) noundef nonnull nocapture %super_klass) noinline "lower-phase"="1" #0 {
entry:
  ; Load secondary_supers array and secondary_super_cache.
  %secondary_supers_offset = load i32, ptr @Klass.secondary_supers_offset
  %secondary_supers_addr = getelementptr inbounds i8, ptr addrspace(0) %sub_klass, i32 %secondary_supers_offset
  %secondary_supers = load atomic ptr addrspace(0), ptr addrspace(0) %secondary_supers_addr unordered, align 8, !nonnull !3, !noundef !3

  ; Load length and base address of secondary_supers array.
  %length_offset = load i32, ptr @KlassArray.length_offset_in_bytes
  %length_addr = getelementptr inbounds i8, ptr addrspace(0) %secondary_supers, i32 %length_offset
  %length = load atomic i32, ptr addrspace(0) %length_addr unordered, align 4
  %base_offset = load i32, ptr @KlassArray.base_offset_in_bytes
  %base_addr = getelementptr inbounds i8, ptr addrspace(0) %secondary_supers, i32 %base_offset

  ; Keep the common short scan inline. For larger class hierarchies use
  ; HotSpot's allocation-free metadata lookup, including its cache update.
  %short = icmp ule i32 %length, 8
  br i1 %short, label %scan_loop, label %lookup

lookup:
  %lookup_address = load i64, ptr @JeandleRuntimeRoutine.check_secondary_supers
  %callee = inttoptr i64 %lookup_address to ptr
  %found = call i32 %callee(ptr %sub_klass, ptr %super_klass) #0
  %match = icmp ne i32 %found, 0
  ret i1 %match

scan_loop:
  ; Scan the secondary_supers until the super_klass is found, if not found, then return false.
  %index = phi i32 [0, %entry], [%next_index, %continue_loop]
  %current_ptr = phi ptr [%base_addr, %entry], [%next_ptr, %continue_loop]

  ; Check loop end
  %scan_done = icmp eq i32 %index, %length
  br i1 %scan_done, label %return_false, label %loop_body

loop_body:
  %current_klass = load atomic ptr addrspace(0), ptr addrspace(0) %current_ptr unordered, align 8, !nonnull !3, !noundef !3
  %is_match = icmp eq ptr addrspace(0) %super_klass, %current_klass
  br i1 %is_match, label %return_true, label %continue_loop

continue_loop:
  %next_index = add i32 %index, 1
  %next_ptr = getelementptr ptr, ptr addrspace(0) %base_addr, i32 %next_index
  br label %scan_loop

return_true:
  ; Success, cache the super klass we found.
  %secondary_super_cache_offset = load i32, ptr @Klass.secondary_super_cache_offset
  %secondary_super_cache_addr = getelementptr inbounds i8, ptr addrspace(0) %sub_klass, i32 %secondary_super_cache_offset
  store atomic ptr addrspace(0) %super_klass, ptr addrspace(0) %secondary_super_cache_addr unordered, align 8

  ret i1 true

return_false:
  ret i1 false
}

; The supplied offset must be Klass::super_check_offset() for %super_klass.
; ConstantFieldFolding selects this form only after proving the target Klass.
define hotspotcc i1 @jeandle.check_klass_subtype_with_offset(ptr addrspace(0) noundef nonnull nocapture %sub_klass, ptr addrspace(0) noundef nonnull nocapture %super_klass, i32 %super_check_offset) "lower-phase"="1" #0 {
entry:
  ; Load super_check klass from _primary_supers of the sub_klass.
  %super_check_addr = getelementptr inbounds i8, ptr addrspace(0) %sub_klass, i32 %super_check_offset
  %super_check = load atomic ptr addrspace(0), ptr addrspace(0) %super_check_addr unordered, align 8

  %is_super_match = icmp eq ptr %super_klass, %super_check
  ; Match C2's static subtype-check heuristic without adding branch_weights to
  ; the pre-optimization module, where they would be confused with MDO profile.
  %is_super_match_likely = call i1 @llvm.expect.with.probability.i1(i1 %is_super_match, i1 true, double 8.300000e-01)
  br i1 %is_super_match_likely, label %return_true, label %check_secondary_supers

check_secondary_supers:
  ; Check if there are secondary supers.
  %secondary_super_cache_offset = load i32, ptr @Klass.secondary_super_cache_offset
  %has_secondary = icmp eq i32 %super_check_offset, %secondary_super_cache_offset
  %has_secondary_unlikely = call i1 @llvm.expect.with.probability.i1(i1 %has_secondary, i1 false, double 6.300000e-01)
  br i1 %has_secondary_unlikely, label %check_same_klass, label %return_false

check_same_klass:
  ; Primary supers contain the klass itself; secondary supers may not.
  %is_same_klass = icmp eq ptr addrspace(0) %sub_klass, %super_klass
  br i1 %is_same_klass, label %return_true, label %slow_path

slow_path:
  %is_subtype_slow = call hotspotcc i1 @jeandle.check_klass_subtype_slow_path(ptr addrspace(0) %sub_klass, ptr addrspace(0) %super_klass)
  br i1 %is_subtype_slow, label %return_true, label %return_false

return_true:
  ret i1 true
return_false:
  ret i1 false
}

define hotspotcc i1 @jeandle.checkcast_nonnull_with_offset(ptr addrspace(0) noundef nonnull nocapture %super_klass, ptr addrspace(1) noundef nonnull nocapture %oop, i32 %super_check_offset) noinline "lower-phase"="1" #0 {
entry:
  %sub_klass = call hotspotcc ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) nonnull %oop)
  %is_subtype = call hotspotcc i1 @jeandle.check_klass_subtype_with_offset(ptr addrspace(0) %sub_klass, ptr addrspace(0) %super_klass, i32 %super_check_offset)
  ret i1 %is_subtype
}

; Check if the sub_klass extends from the super_klass using both primary and secondary supers.
; Fast path: checks primary super chain.
; Slow path: scans secondary supers array if needed.
define hotspotcc i1 @jeandle.check_klass_subtype(ptr addrspace(0) noundef nonnull nocapture %sub_klass, ptr addrspace(0) noundef nonnull nocapture %super_klass) "lower-phase"="1" #0 {
entry:
  %is_same_klass = icmp eq ptr addrspace(0) %sub_klass, %super_klass
  br i1 %is_same_klass, label %return_true, label %check_primary_supers

check_primary_supers:
  ; Load super_check_offset_offset
  %super_check_offset_offset = load i32, ptr @Klass.super_check_offset_offset
  %super_check_offset_addr = getelementptr inbounds i8, ptr addrspace(0) %super_klass, i32 %super_check_offset_offset
  %super_check_offset = load atomic i32, ptr addrspace(0) %super_check_offset_addr unordered, align 4

  ; Load super_check klass from _primary_supers of the sub_klass.
  %super_check_addr = getelementptr inbounds i8, ptr addrspace(0) %sub_klass, i32 %super_check_offset
  %super_check = load atomic ptr addrspace(0), ptr addrspace(0) %super_check_addr unordered, align 8

  %is_super_match = icmp eq ptr %super_klass, %super_check
  ; Match C2's static subtype-check heuristic without adding branch_weights to
  ; the pre-optimization module, where they would be confused with MDO profile.
  %is_super_match_likely = call i1 @llvm.expect.with.probability.i1(i1 %is_super_match, i1 true, double 8.300000e-01)
  br i1 %is_super_match_likely, label %return_true, label %check_secondary_supers

check_secondary_supers:
  ; Check if there are secondary supers.
  %secondary_super_cache_offset = load i32, ptr @Klass.secondary_super_cache_offset
  %has_secondary = icmp eq i32 %super_check_offset, %secondary_super_cache_offset
  %has_secondary_unlikely = call i1 @llvm.expect.with.probability.i1(i1 %has_secondary, i1 false, double 6.300000e-01)
  br i1 %has_secondary_unlikely, label %slow_path, label %return_false

slow_path:
  %is_subtype_slow = call hotspotcc i1 @jeandle.check_klass_subtype_slow_path(ptr addrspace(0) %sub_klass, ptr addrspace(0) %super_klass)
  br i1 %is_subtype_slow, label %return_true, label %return_false

return_true:
  ret i1 true
return_false:
  ret i1 false
}

define hotspotcc i1 @jeandle.check_instanceof(ptr addrspace(0) noundef nonnull nocapture %super_klass, ptr addrspace(1) noundef nonnull nocapture %oop) noinline "lower-phase"="1" #0 {
entry:
  %sub_klass = call hotspotcc ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) nonnull %oop)
  %is_subtype = call hotspotcc i1 @jeandle.check_klass_subtype(ptr addrspace(0) %sub_klass, ptr addrspace(0) %super_klass)
  ret i1 %is_subtype
}

; Implementation of Java instanceof operation.
define hotspotcc i32 @jeandle.instanceof(ptr addrspace(0) noundef nonnull nocapture %super_klass, ptr addrspace(1) nocapture %oop) noinline "lower-phase"="0" #0 {
entry:
  %is_null = icmp eq ptr addrspace(1) %oop, null
  br i1 %is_null, label %return_false, label %check_subtype

return_false:
  ret i32 0

check_subtype:
  %is_subtype = call hotspotcc i1 @jeandle.check_instanceof(ptr addrspace(0) %super_klass, ptr addrspace(1) nocapture nonnull %oop)
  %is_subtype_ext = zext i1 %is_subtype to i32
  ret i32 %is_subtype_ext
}

; Runtime exception stubs may return null. Non-null allocation results are
; expressed on the frontend invoke's normal result, not on these raw returns.
declare hotspotcc ptr addrspace(1) @new_instance(ptr, ptr)
declare hotspotcc void @jeandle.zero_half_heap_word(ptr addrspace(1) align 4)
declare hotspotcc void @jeandle.zero_heap_words(ptr addrspace(1) align 8, i32)
declare hotspotcc void @jeandle.allocation_prefetch(ptr addrspace(1), ptr addrspace(1), i32)

; Implementation of Java new object
define private hotspotcc ptr addrspace(1) @jeandle.new_instance(ptr noundef nonnull %klass, i32 %size_in_bytes, i1 %initial_slow_test) noinline "lower-phase"="1" "jeandle.not-guaranteed-safepoint" {
entry:
  ; The caller may already know that this allocation requires the runtime.
  ; Share that path with a TLAB exhaustion instead of creating another call.
  br i1 %initial_slow_test, label %alloc_slow_path, label %check_tlab

check_tlab:
  %use_tlab = load i1, ptr @VMOptions.UseTLAB
  br i1 %use_tlab, label %test_tlab, label %alloc_slow_path

test_tlab:
  %tlab_top_offset = load i64, ptr @JavaThread.tlab_top_offset
  %tlab_end_offset = load i64, ptr @JavaThread.tlab_end_offset

  %tlab_top_ptr = inttoptr i64 %tlab_top_offset to ptr addrspace(2)
  %tlab_end_ptr = inttoptr i64 %tlab_end_offset to ptr addrspace(2)

  %tlab_old_top = load ptr addrspace(1), ptr addrspace(2) %tlab_top_ptr, align 8
  %tlab_end = load ptr addrspace(1), ptr addrspace(2) %tlab_end_ptr, align 8

  %tlab_new_top = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %size_in_bytes
  %if_tlab_full = icmp uge ptr addrspace(1) %tlab_new_top, %tlab_end
  br i1 %if_tlab_full, label %alloc_slow_path, label %alloc_fast_path

alloc_slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %slow_alloc_obj = call hotspotcc ptr addrspace(1) @new_instance(ptr %klass, ptr %current_thread) [ "deopt"() ]
  br label %return_block

alloc_fast_path:
  %instance_prefetch_lines = load i32, ptr @VMOptions.AllocateInstancePrefetchLines
  call hotspotcc void @jeandle.allocation_prefetch(ptr addrspace(1) %tlab_old_top,
                                                    ptr addrspace(1) %tlab_new_top,
                                                    i32 %instance_prefetch_lines)
  store ptr addrspace(1) %tlab_new_top, ptr addrspace(2) %tlab_top_ptr, align 8
  %mark_word_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %mark_word_offset

  %klass_offset = load i32, ptr @oopDesc.klass_offset_in_bytes
  %klass_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %klass_offset

  %prototype_value = load i64, ptr @markWord.prototype_value

  store i64 %prototype_value, ptr addrspace(1) %mark_word_addr, align 8

  %use_compressed_klass = load i1, ptr @VMOptions.UseCompressedClassPointers
  br i1 %use_compressed_klass, label %store_narrow_klass, label %store_wide_klass

store_narrow_klass:
  %narrow_klass = call hotspotcc i32 @jeandle.encode_klass(ptr %klass)
  store i32 %narrow_klass, ptr addrspace(1) %klass_addr, align 4
  br label %post_klass_store

store_wide_klass:
  store ptr %klass, ptr addrspace(1) %klass_addr, align 8
  br label %post_klass_store

post_klass_store:
  %zero_tlab = load i1, ptr @VMOptions.ZeroTLAB
  %skip_clear = and i1 %use_tlab, %zero_tlab
  br i1 %skip_clear, label %initialization_membar, label %clear_memory

clear_memory:
  %base_offset = load i32, ptr @instanceOopDesc.base_offset_in_bytes
  %base_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %base_offset
  %payload_size = sub i32 %size_in_bytes, %base_offset
  %base_low_bits = and i32 %base_offset, 7
  %needs_4_byte_head = icmp eq i32 %base_low_bits, 4
  br i1 %needs_4_byte_head, label %clear_4_byte_head, label %clear_words

clear_4_byte_head:
  call hotspotcc void @jeandle.zero_half_heap_word(ptr addrspace(1) %base_addr)
  %aligned_base_addr = getelementptr i8, ptr addrspace(1) %base_addr, i32 4
  %aligned_payload_size = sub i32 %payload_size, 4
  br label %clear_words

clear_words:
  %clear_base_addr = phi ptr addrspace(1) [ %base_addr, %clear_memory ], [ %aligned_base_addr, %clear_4_byte_head ]
  %clear_payload_size = phi i32 [ %payload_size, %clear_memory ], [ %aligned_payload_size, %clear_4_byte_head ]
  %payload_words = lshr exact i32 %clear_payload_size, 3
  call hotspotcc void @jeandle.zero_heap_words(ptr addrspace(1) %clear_base_addr, i32 %payload_words)
  br label %initialization_membar

initialization_membar:
  ; Publish object initialization with a StoreStore barrier. This orders the
  ; header and zeroing stores without imposing the LoadStore part of release.
  call hotspotcc void @jeandle.membar_allocation_init(ptr addrspace(1) %tlab_old_top)
  br label %return_block

return_block:
  %obj = phi ptr addrspace(1) [ %tlab_old_top, %initialization_membar ], [ %slow_alloc_obj, %alloc_slow_path ]
  ret ptr addrspace(1) %obj
}

; Implementation of Java arraylength operation.
; lower-phase=1: survive JavaOperationLower(0) so the call reaches PEA, which
; folds it via foldArrayLength (a virtual array's length is a compile-time
; constant). The frontend emits this op both for the arraylength bytecode and
; for bounds checks, so every virtual array's element access benefits.
; processLoad's length-offset fold remains as the fallback for any raw
; length-header load (e.g. produced by hand-written IR). Non-virtual receivers
; are unaffected: the call survives to JavaOperationLower(1) and the same body
; is inlined there.
define private hotspotcc noundef range(i32 0, -2147483648) i32 @jeandle.arraylength(ptr addrspace(1) noundef nonnull nocapture readonly %array_oop) noinline willreturn memory(read) "lower-phase"="1" #0 {
entry:
  %length_offset = load i32, ptr @arrayOopDesc.length_offset_in_bytes
  %length_addr = getelementptr inbounds i8, ptr addrspace(1) %array_oop, i32 %length_offset
  %length = load atomic i32, ptr addrspace(1) %length_addr unordered, align 4, !range !0, !noundef !3, !jeandle.array.length !4
  ret i32 %length
}

declare hotspotcc ptr @jeandle.current_thread()
declare hotspotcc void @jeandle.safepoint_poll()
declare i32 @llvm.umin.i32(i32, i32)
declare i32 @llvm.umax.i32(i32, i32)
declare i64 @llvm.umax.i64(i64, i64)
declare i64 @llvm.umin.i64(i64, i64)
declare hotspotcc ptr addrspace(1) @new_array(ptr, i32, ptr)
declare hotspotcc void @SharedRuntime_register_finalizer(ptr, ptr addrspace(1))

; Shared pseudo operation for System.arraycopy, Arrays.copyOf[Range] and clone.
; Array copies use element indices/counts; instance and raw-array payload clones
; use byte offsets, a Java-long payload count and object byte sizes instead.
; This is not a JavaOp:
; CopySpecialization must expand every call before JavaOperationLower(1),
; so this declaration must not carry a lower-phase attribute.
declare hotspotcc void @jeandle.copy(
    ptr addrspace(1), i64, ptr addrspace(1), i64, i64,
    ptr addrspace(0), ptr addrspace(0), i64, i64
)

; Slow-path runtime routines for monitor JavaOps. The LOCKING routine is an
; indirect routine called via a JIT stub (hotspotcc); declared here and
; resolved at link time via a routine-call reloc to the stub. The UNLOCKING
; routine is a direct leaf (reachable=false) whose far C++ address cannot be
; reached by a PC-relative jump, so it is NOT declared here; the monitorexit
; slow paths call it via a baked absolute-address global
; (@SharedRuntime.complete_monitor_unlocking_C) defined in
; jeandleRuntimeDefinedJavaOps.cpp — same pattern as the G1 barrier globals.
declare hotspotcc void @SharedRuntime_complete_monitor_locking_C(ptr addrspace(1), ptr addrspace(0), ptr)

; IR-level runtime target that RewriteStatepointsForGC lowers each
; llvm.experimental.deoptimize call onto (RewriteStatepointsForGC.cpp). Declared
; here rather than synthesized per-method so every compilation module starts with
; it. The `hotspotcc` convention (= CallingConv::Hotspot_JIT) MUST match the
; uncommon_trap_blob entry resolved at JIT link time (jeandleRuntimeRoutine.hpp);
; do not simplify to the default CC -- RS4GC would otherwise synthesize a
; default-CC declaration and the lowered call would mismatch the runtime entry.
declare hotspotcc void @__llvm_deoptimize(i32)

; Arraycopy stub entry points resolved by jeandleRuntimeRoutine.hpp.
declare hotspotcc void @SharedRuntime_slow_arraycopy_C(ptr addrspace(1), i32, ptr addrspace(1), i32, i32, ptr)
declare i32 @StubRoutines_generic_arraycopy(ptr addrspace(1), i32, ptr addrspace(1), i32, i32)
declare i32 @StubRoutines_checkcast_arraycopy(ptr addrspace(1), ptr addrspace(1), i64, i64, ptr addrspace(0))
declare i32 @StubRoutines_checkcast_arraycopy_uninit(ptr addrspace(1), ptr addrspace(1), i64, i64, ptr addrspace(0))
declare void @StubRoutines_oop_arraycopy(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_oop_arraycopy_uninit(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_arrayof_oop_arraycopy(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_arrayof_oop_arraycopy_uninit(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_oop_disjoint_arraycopy(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_oop_disjoint_arraycopy_uninit(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_arrayof_oop_disjoint_arraycopy(ptr addrspace(1), ptr addrspace(1), i64)
declare void @StubRoutines_arrayof_oop_disjoint_arraycopy_uninit(ptr addrspace(1), ptr addrspace(1), i64)

; jbyte
declare void @StubRoutines_jbyte_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jbyte_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_jbyte_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jbyte_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind

; jshort
declare void @StubRoutines_jshort_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jshort_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_jshort_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jshort_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind

; jint
declare void @StubRoutines_jint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_jint_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jint_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind

; jlong
declare void @StubRoutines_jlong_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jlong_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_jlong_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind
declare void @StubRoutines_arrayof_jlong_disjoint_arraycopy(
    ptr addrspace(1) readonly captures(none) %src,
    ptr addrspace(1) writeonly captures(none) %dest,
    i64 %count
) memory(argmem: readwrite) nounwind


; Unified array allocation JavaOp.  Both bytecode (newarray/anewarray) and intrinsic
; (_newArray / Array.newInstance) paths call this function.
; LLVM passes identify array allocation by matching on this function name.
; %zero_start is the HeapWord-aligned fast-path clear start, normally the
; header size. A post-PEA validated copy may advance it over the copied prefix
; and defer publication until the copy completes. Slow allocations always
; initialize their entire payload; ZeroTLAB allocations need no extra clear.
; The trailing flags serve tightly coupled initializers such as the string
; toBytes copy: %uninitialized skips the bulk payload zeroing because the
; caller overwrites every byte before the array can escape, and
; %defer_initialization_membar moves the fast path's publication barrier to
; that initializer, which re-issues it once the payload is complete.
define private hotspotcc nonnull ptr addrspace(1) @jeandle.new_array(ptr noundef nonnull %array_klass, i32 %length, i32 %size_in_bytes, i32 %zero_start, i32 %length_limit, i1 %uninitialized, i1 %defer_initialization_membar) noinline "lower-phase"="1" "jeandle.not-guaranteed-safepoint" {
entry:
  ; Fast-path length cap. %length_limit is a size-derived bound (FastAllocateSizeLimit, scaled
  ; by element size on the caller side) chosen so %size_in_bytes cannot overflow i32 -- it is
  ; NOT arrayOopDesc::max_array_length(), which is ~max_jint on LP64 and would let a large
  ; length wrap the size computation. The unsigned compare also routes a negative %length
  ; (e.g. -1) to the slow path, where the runtime raises NegativeArraySizeException.
  %too_long = icmp ugt i32 %length, %length_limit
  br i1 %too_long, label %array_slow_path, label %check_tlab

check_tlab:
  %use_tlab = load i1, ptr @VMOptions.UseTLAB
  br i1 %use_tlab, label %test_tlab, label %array_slow_path

test_tlab:
  %tlab_top_offset = load i64, ptr @JavaThread.tlab_top_offset
  %tlab_end_offset = load i64, ptr @JavaThread.tlab_end_offset

  %tlab_top_ptr = inttoptr i64 %tlab_top_offset to ptr addrspace(2)
  %tlab_end_ptr = inttoptr i64 %tlab_end_offset to ptr addrspace(2)

  %tlab_old_top = load ptr addrspace(1), ptr addrspace(2) %tlab_top_ptr, align 8
  %tlab_end = load ptr addrspace(1), ptr addrspace(2) %tlab_end_ptr, align 8

  %tlab_new_top = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %size_in_bytes
  %if_tlab_full = icmp uge ptr addrspace(1) %tlab_new_top, %tlab_end
  br i1 %if_tlab_full, label %array_slow_path, label %array_fast_path

array_slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %slow_array_oop = call hotspotcc ptr addrspace(1) @new_array(ptr %array_klass, i32 %length, ptr %current_thread) [ "deopt"() ]
  br label %array_return

array_fast_path:
  %array_prefetch_lines = load i32, ptr @VMOptions.AllocatePrefetchLines
  call hotspotcc void @jeandle.allocation_prefetch(ptr addrspace(1) %tlab_old_top,
                                                    ptr addrspace(1) %tlab_new_top,
                                                    i32 %array_prefetch_lines)
  store ptr addrspace(1) %tlab_new_top, ptr addrspace(2) %tlab_top_ptr, align 8

  ; Header: mark word, klass pointer, length. No inter-field barriers; the
  ; trailing StoreStore barrier publishes the whole object as a unit.
  %mark_word_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %mark_word_offset

  %klass_offset = load i32, ptr @oopDesc.klass_offset_in_bytes
  %klass_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %klass_offset

  %length_offset = load i32, ptr @arrayOopDesc.length_offset_in_bytes
  %length_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %length_offset

  %prototype_value = load i64, ptr @markWord.prototype_value

  store i64 %prototype_value, ptr addrspace(1) %mark_word_addr, align 8
  %array_use_compressed_klass = load i1, ptr @VMOptions.UseCompressedClassPointers
  br i1 %array_use_compressed_klass, label %array_store_narrow_klass, label %array_store_wide_klass

array_store_narrow_klass:
  %array_narrow_klass = call hotspotcc i32 @jeandle.encode_klass(ptr %array_klass)
  store i32 %array_narrow_klass, ptr addrspace(1) %klass_addr, align 4
  br label %array_post_klass_store

array_store_wide_klass:
  store ptr %array_klass, ptr addrspace(1) %klass_addr, align 8
  br label %array_post_klass_store

array_post_klass_store:
  ; Length is always a 4-byte signed int regardless of UseCompressedClassPointers, but the
  ; length offset itself is CCP-aware on the C++ side (arrayOopDesc::length_offset_in_bytes
  ; shifts when narrow klass is stored), so this single store covers both layouts.
  store i32 %length, ptr addrspace(1) %length_addr, align 4

  %zero_tlab = load i1, ptr @VMOptions.ZeroTLAB
  %tlab_is_zeroed = and i1 %use_tlab, %zero_tlab
  ; A tightly coupled initializer overwrites the payload in full before the
  ; array escapes, so its allocation needs no bulk zeroing here.
  %payload_is_empty = icmp eq i32 %zero_start, %size_in_bytes
  %deferred_payload_is_empty = and i1 %defer_initialization_membar, %payload_is_empty
  %already_initialized = or i1 %uninitialized, %tlab_is_zeroed
  %skip_clear = or i1 %already_initialized, %deferred_payload_is_empty
  br i1 %skip_clear, label %array_after_payload_init, label %array_clear_memory

array_clear_memory:
  ; The clear start is HeapWord-aligned. Reuse the platform-aware zeroing
  ; JavaOp used by new_instance for constant and variable word counts.
  %base_addr = getelementptr i8, ptr addrspace(1) %tlab_old_top, i32 %zero_start
  %payload_size = sub i32 %size_in_bytes, %zero_start
  %payload_words = lshr exact i32 %payload_size, 3
  call hotspotcc void @jeandle.zero_heap_words(
      ptr addrspace(1) %base_addr, i32 %payload_words)
  br label %array_after_payload_init

array_after_payload_init:
  ; Only a tightly coupled initialization may defer this fast-path barrier.
  ; The initializer re-issues it after its payload stores; the normal VM
  ; slow allocation path above always publishes on its own.
  br i1 %defer_initialization_membar, label %array_return, label %array_init_membar

array_init_membar:
  ; Publish array initialization with a StoreStore barrier.
  call hotspotcc void @jeandle.membar_allocation_init(ptr addrspace(1) %tlab_old_top)
  br label %array_return

array_return:
  %array_oop = phi ptr addrspace(1) [ %tlab_old_top, %array_after_payload_init ], [ %tlab_old_top, %array_init_membar ], [ %slow_array_oop, %array_slow_path ]
  ret ptr addrspace(1) %array_oop
}

; Declaration of Java card table barrier.
; Phase 9 barrier JavaOps are lowered after RS4GC. They materialize raw
; addresses derived from oops, such as card-table addresses, which RS4GC does
; not track. Keeping them opaque until phase 9 prevents O3 from reusing those
; raw derived addresses across safepoints.
declare hotspotcc void @jeandle.card_table_barrier(ptr addrspace(1) %addr)

define private hotspotcc void @jeandle.g1_satb_enqueue(ptr addrspace(1) noundef nonnull %pre_val) "lower-phase"="1" "jeandle-java-heap-write"="none" #0 {
entry:
  %index_offset = load i32, ptr @G1ThreadLocalData.satb_mark_queue_index_offset
  %buffer_offset = load i32, ptr @G1ThreadLocalData.satb_mark_queue_buffer_offset
  %index_adr = inttoptr i32 %index_offset to ptr addrspace(2)
  %buffer_adr = inttoptr i32 %buffer_offset to ptr addrspace(2)
  %index = load i64, ptr addrspace(2) %index_adr
  %buffer = load ptr, ptr addrspace(2) %buffer_adr
  %is_zero = icmp eq i64 %index, 0
  br i1 %is_zero, label %buffer_is_full, label %store_in_buffer

buffer_is_full:
  %callee_addr = load i64, ptr @G1BarrierSetRuntime.write_ref_field_pre_entry
  %callee = inttoptr i64 %callee_addr to ptr
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call void %callee(ptr addrspace(1) %pre_val, ptr %current_thread) #0
  br label %done

store_in_buffer:
  %wordsize = load i64, ptr @WordSize
  %next_index = sub i64 %index, %wordsize
  %log_addr = getelementptr inbounds i8, ptr %buffer, i64 %next_index
  store atomic ptr addrspace(1) %pre_val, ptr %log_addr unordered, align 8
  store atomic i64 %next_index, ptr addrspace(2) %index_adr unordered, align 8
  br label %done

done:
  ret void
}

; Implementation of Java g1 pre barrier.
define private hotspotcc void @jeandle.g1_pre_barrier(ptr addrspace(1) %addr) noinline "lower-phase"="9" "jeandle-java-heap-write"="none" #0 {
entry:
  %marking_offset = load i32, ptr @G1ThreadLocalData.satb_mark_queue_active_offset
  %marking_adr = inttoptr i32 %marking_offset to ptr addrspace(2)
  %marking = load i8, ptr addrspace(2) %marking_adr
  %is_not_marking = icmp eq i8 %marking, 0
  br i1 %is_not_marking, label %done, label %load_pre_value

done:
  ret void

load_pre_value:
  %use_compressed = load i1, ptr @VMOptions.UseCompressedOops
  br i1 %use_compressed, label %compressed, label %uncompressed

compressed:
  %narrow_val = load atomic ptr addrspace(3), ptr addrspace(1) %addr unordered, align 4
  %narrow_is_null = icmp eq ptr addrspace(3) %narrow_val, null
  br i1 %narrow_is_null, label %done, label %decode_narrow

decode_narrow:
  %pre_val_c = addrspacecast ptr addrspace(3) %narrow_val to ptr addrspace(1)
  br label %enqueue
  
uncompressed:
  %pre_val_u = load atomic ptr addrspace(1), ptr addrspace(1) %addr unordered, align 8
  %wide_is_null = icmp eq ptr addrspace(1) %pre_val_u, null
  br i1 %wide_is_null, label %done, label %enqueue

enqueue:
  %pre_val = phi ptr addrspace(1) [ %pre_val_c, %decode_narrow ], [ %pre_val_u, %uncompressed ]
  call hotspotcc void @jeandle.g1_satb_enqueue(ptr addrspace(1) %pre_val)
  ret void
}

; Implementation of Java g1 pre barrier loaded.
define private hotspotcc void @jeandle.g1_pre_barrier_loaded(ptr addrspace(1) %pre_val) noinline "lower-phase"="9" "jeandle-java-heap-write"="none" #0 {
entry:
  %marking_offset = load i32, ptr @G1ThreadLocalData.satb_mark_queue_active_offset
  %marking_adr = inttoptr i32 %marking_offset to ptr addrspace(2)
  %marking = load i8, ptr addrspace(2) %marking_adr
  %is_not_marking = icmp eq i8 %marking, 0
  br i1 %is_not_marking, label %done, label %check_null

done:
  ret void

check_null:
  %is_null = icmp eq ptr addrspace(1) %pre_val, null
  br i1 %is_null, label %done, label %enqueue

enqueue:
  call hotspotcc void @jeandle.g1_satb_enqueue(ptr addrspace(1) %pre_val)
  ret void
}

define private hotspotcc void @jeandle.g1_pre_barrier_loaded_narrow(ptr addrspace(3) %narrow_val) noinline "lower-phase"="9" "jeandle-java-heap-write"="none" #0 {
entry:
  %marking_offset = load i32, ptr @G1ThreadLocalData.satb_mark_queue_active_offset
  %marking_adr = inttoptr i32 %marking_offset to ptr addrspace(2)
  %marking = load i8, ptr addrspace(2) %marking_adr
  %is_not_marking = icmp eq i8 %marking, 0
  br i1 %is_not_marking, label %done, label %check_null

done:
  ret void

check_null:
  %is_null = icmp eq ptr addrspace(3) %narrow_val, null
  br i1 %is_null, label %done, label %enqueue

enqueue:
  %pre_val = addrspacecast ptr addrspace(3) %narrow_val to ptr addrspace(1)
  call hotspotcc void @jeandle.g1_satb_enqueue(ptr addrspace(1) %pre_val)
  ret void
}

; Implementation of Java g1 post barrier.
define private hotspotcc void @jeandle.g1_post_barrier(ptr addrspace(1) %addr, ptr addrspace(1) captures(none) %oop) noinline "lower-phase"="9" "jeandle-java-heap-write"="none" #0 {
entry:
  %index_offset = load i32, ptr @G1ThreadLocalData.dirty_card_queue_index_offset
  %buffer_offset = load i32, ptr @G1ThreadLocalData.dirty_card_queue_buffer_offset
  %index_adr = inttoptr i32 %index_offset to ptr addrspace(2)
  %buffer_adr = inttoptr i32 %buffer_offset to ptr addrspace(2)
  %addr.int = ptrtoint ptr addrspace(1) %addr to i64
  %card_shift = load i64, ptr @CardTable.card_shift
  %card_offset = lshr i64 %addr.int, %card_shift
  %ci_card_table_address = load i64, ptr @ci_card_table_address
  %card_base_addr = inttoptr i64 %ci_card_table_address to ptr
  %card_adr = getelementptr inbounds i8, ptr %card_base_addr, i64 %card_offset
  %oop.int = ptrtoint ptr addrspace(1) %oop to i64
  %xor_val = xor i64 %addr.int, %oop.int
  %hr_grain_bytes = load i64, ptr @HeapRegion.LogOfHRGrainBytes
  %xor_res = lshr i64 %xor_val, %hr_grain_bytes
  %is_zero = icmp eq i64 %xor_res, 0
  br i1 %is_zero, label %post_barrier_done, label %same_region_filtered

post_barrier_done:
  ret void

same_region_filtered:
  %is_null = icmp eq ptr addrspace(1) %oop, null
  br i1 %is_null, label %post_barrier_done, label %val_nullptr_filtered

val_nullptr_filtered:
  %card_value = load atomic i8, ptr %card_adr unordered, align 1
  %young_card = load i8, ptr @G1CardTable.g1_young_card_val
  %is_young = icmp eq i8 %card_value, %young_card
  br i1 %is_young, label %post_barrier_done, label %young_card_filtered

young_card_filtered:
  ; Order the oop store before the following card reload (StoreLoad).
  ; A release fence would not provide the required ordering.
  fence seq_cst
  %card_val_reload = load atomic i8, ptr %card_adr unordered, align 1
  %dirty_card = load i8, ptr @G1CardTable.dirty_card_val
  %is_dirty = icmp eq i8 %card_val_reload, %dirty_card
  br i1 %is_dirty, label %post_barrier_done, label %store_dirty_block

store_dirty_block:
  store atomic i8 0, ptr %card_adr release, align 1
  %index = load i64, ptr addrspace(2) %index_adr
  %is_full = icmp eq i64 %index, 0
  br i1 %is_full, label %buffer_is_full, label %store_in_buffer

buffer_is_full:
  %callee_addr = load i64, ptr @G1BarrierSetRuntime.write_ref_field_post_entry
  %callee = inttoptr i64 %callee_addr to ptr
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call void %callee(ptr %card_adr, ptr %current_thread) #0
  br label %post_barrier_done

store_in_buffer:
  %wordsize = load i64, ptr @WordSize
  %next_index = sub i64 %index, %wordsize
  %buffer = load ptr, ptr addrspace(2) %buffer_adr
  %log_addr = getelementptr inbounds i8, ptr %buffer, i64 %next_index
  store atomic ptr %card_adr, ptr %log_addr unordered, align 8
  store atomic i64 %next_index, ptr addrspace(2) %index_adr unordered, align 8
  br label %post_barrier_done
}

; Declaration of Java pre barrier.
declare hotspotcc void @jeandle.pre_barrier(ptr addrspace(1) %addr)

; SATB barrier for an old value supplied by an atomic reference update.
declare hotspotcc void @jeandle.pre_barrier_loaded(ptr addrspace(1) %oop)

; Declaration of Java post barrier.
declare hotspotcc void @jeandle.post_barrier(ptr addrspace(1) %addr, ptr addrspace(1) nocapture %oop)

; Identity marker for Java type narrowing.
; Semantically returns the same oop. The java-klass return attribute is attached
; at call sites, not here.
define hotspotcc ptr addrspace(1) @jeandle.assume_java_type(ptr addrspace(1) %oop) noinline "lower-phase"="1" #0 {
entry:
  ret ptr addrspace(1) %oop
}

; Implementation of Java checkcast operation
define hotspotcc i1 @jeandle.checkcast(ptr addrspace(0) noundef nonnull nocapture %super_klass, ptr addrspace(1) nocapture %oop) noinline "lower-phase"="0" #0 {
entry:
  %is_null = icmp eq ptr addrspace(1) %oop, null
  br i1 %is_null, label %return_true, label %check_subtype

return_true:
  ret i1 true

check_subtype:
  %is_subtype = call hotspotcc i1 @jeandle.check_instanceof(ptr addrspace(0) %super_klass, ptr addrspace(1) nocapture nonnull %oop)

  ret i1 %is_subtype
}

; Implementation of array store check operation
; lower-phase=1: survive JavaOperationLower(0) so the call reaches PEA, which
; folds it via foldArrayStoreCheck (eliding it for provably-compatible values
; and for primitive arrays). At lower-phase=0 the body is expanded before PEA,
; exposing a raw load of the array's klass header; resolveAccess returns
; nullopt for header offsets and processLoad marks the array ineligible —
; defeating array virtualization for EVERY aastore into an Object[] (the
; frontend emits this check for every reference array store).
define private hotspotcc i1 @jeandle.array_store_check(ptr addrspace(1) nocapture %oop, ptr addrspace(1) noundef nonnull nocapture %array_oop) noinline "lower-phase"="1" #0 {
entry:
  %is_null = icmp eq ptr addrspace(1) %oop, null
  br i1 %is_null, label %return_true, label %check_subtype

return_true:
  ret i1 true

check_subtype:
  %array_klass = call hotspotcc ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) %array_oop)
  %element_klass = call hotspotcc ptr addrspace(0) @jeandle.load_array_element_klass(ptr addrspace(0) %array_klass)
  %is_subtype = call hotspotcc i1 @jeandle.check_instanceof(ptr addrspace(0) %element_klass, ptr addrspace(1) nocapture nonnull %oop)

  ret i1 %is_subtype
}

; Implementation of Java idiv operation
; Java round uses ties toward positive infinity and saturates on overflow/NaN.
; Preserve the semantic call through high-tier optimization, then expand before
; O3. The shift is evaluated only in its valid LLVM range.
declare i32 @llvm.fptosi.sat.i32.f32(float)
define private hotspotcc i32 @jeandle.round.float(float %a) noinline nounwind willreturn memory(none) "gc-leaf-function" "lower-phase"="1" {
entry:
  %bits = bitcast float %a to i32
  %raw_exp = lshr i32 %bits, 23
  %exponent = and i32 %raw_exp, 255
  %shift = sub i32 149, %exponent
  %in_range = icmp ult i32 %shift, 32
  br i1 %in_range, label %round_significand, label %round_cast
round_significand:
  %fraction = and i32 %bits, 8388607
  %significand = or i32 %fraction, 8388608
  %negative = icmp slt i32 %bits, 0
  %negated = sub i32 0, %significand
  %signed_significand = select i1 %negative, i32 %negated, i32 %significand
  %shifted = ashr i32 %signed_significand, %shift
  %biased = add i32 %shifted, 1
  %rounded = ashr i32 %biased, 1
  ret i32 %rounded
round_cast:
  %converted = call i32 @llvm.fptosi.sat.i32.f32(float %a)
  ret i32 %converted
}

declare i64 @llvm.fptosi.sat.i64.f64(double)
define private hotspotcc i64 @jeandle.round.double(double %a) noinline nounwind willreturn memory(none) "gc-leaf-function" "lower-phase"="1" {
entry:
  %bits = bitcast double %a to i64
  %raw_exp = lshr i64 %bits, 52
  %exponent = and i64 %raw_exp, 2047
  %shift = sub i64 1074, %exponent
  %in_range = icmp ult i64 %shift, 64
  br i1 %in_range, label %round_significand, label %round_cast
round_significand:
  %fraction = and i64 %bits, 4503599627370495
  %significand = or i64 %fraction, 4503599627370496
  %negative = icmp slt i64 %bits, 0
  %negated = sub i64 0, %significand
  %signed_significand = select i1 %negative, i64 %negated, i64 %significand
  %shifted = ashr i64 %signed_significand, %shift
  %biased = add i64 %shifted, 1
  %rounded = ashr i64 %biased, 1
  ret i64 %rounded
round_cast:
  %converted = call i64 @llvm.fptosi.sat.i64.f64(double %a)
  ret i64 %converted
}

define hotspotcc i32 @jeandle.idiv(i32 %dividend, i32 %divisor) noinline "lower-phase"="0" #0 {
entry:
  ; Check if dividend == Integer.MIN_VALUE (-2147483648)
  %is_min_int = icmp eq i32 %dividend, -2147483648
  br i1 %is_min_int, label %check_divisor, label %normal_idiv

check_divisor:
  %is_minus_one = icmp eq i32 %divisor, -1
  br i1 %is_minus_one, label %return_min_int, label %normal_idiv

return_min_int:
  ret i32 -2147483648

normal_idiv:
  %result = sdiv i32 %dividend, %divisor
  ret i32 %result
}

; Implementation of Java irem operation
define hotspotcc i32 @jeandle.irem(i32 %dividend, i32 %divisor) noinline "lower-phase"="0" #0 {
entry:
  ; Check if dividend == Integer.MIN_VALUE (-2147483648)
  %is_min_int = icmp eq i32 %dividend, -2147483648
  br i1 %is_min_int, label %check_divisor, label %normal_irem

check_divisor:
  %is_minus_one = icmp eq i32 %divisor, -1
  br i1 %is_minus_one, label %return_zero, label %normal_irem

return_zero:
  ret i32 0

normal_irem:
  %result = srem i32 %dividend, %divisor
  ret i32 %result
}

; Implementation of Java ldiv operation
define hotspotcc i64 @jeandle.ldiv(i64 %dividend, i64 %divisor) noinline "lower-phase"="0" #0 {
entry:
  ; Check if dividend == Long.MIN_VALUE (-9223372036854775808)
  %is_min_long = icmp eq i64 %dividend, -9223372036854775808
  br i1 %is_min_long, label %check_divisor, label %normal_ldiv

check_divisor:
  %is_minus_one = icmp eq i64 %divisor, -1
  br i1 %is_minus_one, label %return_min_long, label %normal_ldiv

return_min_long:
  ret i64 -9223372036854775808

normal_ldiv:
  %result = sdiv i64 %dividend, %divisor
  ret i64 %result
}

; Implementation of Java lrem operation
define hotspotcc i64 @jeandle.lrem(i64 %dividend, i64 %divisor) noinline "lower-phase"="0" #0 {
entry:
  ; Check if dividend == Long.MIN_VALUE (-9223372036854775808)
  %is_min_long = icmp eq i64 %dividend, -9223372036854775808
  br i1 %is_min_long, label %check_divisor, label %normal_lrem

check_divisor:
  %is_minus_one = icmp eq i64 %divisor, -1
  br i1 %is_minus_one, label %return_zero, label %normal_lrem

return_zero:
  ret i64 0

normal_lrem:
  %result = srem i64 %dividend, %divisor
  ret i64 %result
}

; Check if the object is value based
; lower-phase=1: survive JavaOperationLower(0) so the call reaches PEA, which
; folds it via foldCheckIfValueBased (collapsing it to a constant when the
; receiver's exact klass is known — always the case for a virtual object).
; At lower-phase=0 the body's raw klass-header load marks the receiver
; ineligible, defeating monitor elision for every value-based-candidate
; receiver.
define private hotspotcc i1 @jeandle.check_if_value_based(ptr addrspace(1) noundef nonnull nocapture %obj) "lower-phase"="1" #0 {
entry:
  %obj_klass = call hotspotcc ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) %obj)
  %access_flags_offset = load i32, ptr @Klass.access_flags_offset
  %access_flags_addr = getelementptr inbounds i8, ptr addrspace(0) %obj_klass, i32 %access_flags_offset
  %access_flags = load i32, ptr addrspace(0) %access_flags_addr
  %is_value_based_mask = load i32, ptr @JVM_ACC_IS_VALUE_BASED_CLASS
  %masked_value = and i32 %access_flags, %is_value_based_mask
  %is_value_based = icmp ne i32 %masked_value, 0
  ret i1 %is_value_based
}

; Register finalizer for an object only when its exact klass requires it.
; lower-phase=1: survive JavaOperationLower(0) so the call reaches PEA, which
; folds it via foldRegisterFinalizerIfNeeded (eliding it for non-finalizer
; klasses). At lower-phase=0 the body is expanded before PEA, exposing a raw
; load of the object's klass header; resolveAccess returns nullopt for header
; offsets and processLoad markIneligible's the object — defeating virtualization
; for EVERY allocation (every alloc has this finalizer check).
define private hotspotcc void @jeandle.register_finalizer_if_needed(ptr addrspace(1) noundef nonnull %obj) noinline "lower-phase"="1" {
entry:
  %obj_klass = call hotspotcc ptr addrspace(0) @jeandle.load_klass(ptr addrspace(1) %obj)
  %access_flags_offset = load i32, ptr @Klass.access_flags_offset
  %access_flags_addr = getelementptr inbounds i8, ptr addrspace(0) %obj_klass, i32 %access_flags_offset
  %access_flags = load i32, ptr addrspace(0) %access_flags_addr
  %has_finalizer_mask = load i32, ptr @JVM_ACC_HAS_FINALIZER
  %masked_value = and i32 %access_flags, %has_finalizer_mask
  %has_finalizer = icmp ne i32 %masked_value, 0
  br i1 %has_finalizer, label %register_finalizer, label %return

register_finalizer:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call hotspotcc void @SharedRuntime_register_finalizer(ptr %current_thread, ptr addrspace(1) %obj)
  br label %return

return:
  ret void
}

; Check if the lock is inflated
define hotspotcc i1 @jeandle.check_inflated(i64 %mark_word) "jeandle.template-helper" "lower-phase"="0" #0 {
entry:
  %markWord_monitor_value = load i64, ptr @markWord.monitor_value
  %masked_value = and i64 %mark_word, %markWord_monitor_value
  %is_inflated = icmp ne i64 %masked_value, 0
  ret i1 %is_inflated
}

; Try to acquire the monitor lock when the lock is inflated
define hotspotcc i1 @jeandle.try_acquire_monitor_lock(i64 %mark_word, ptr addrspace(0) noundef nonnull nocapture %lock) "jeandle.template-helper" "lower-phase"="0" #0 {
entry:
  %monitor_ptr = inttoptr i64 %mark_word to ptr
  %owner_offset_no_monitor_value = load i32, ptr @ObjectMonitor.owner_offset_no_monitor_value
  %owner_addr = getelementptr inbounds i8, ptr %monitor_ptr, i32 %owner_offset_no_monitor_value
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %current_thread_as_int = ptrtoint ptr %current_thread to i64
  %monitor_cas = cmpxchg ptr %owner_addr, i64 0, i64 %current_thread_as_int acq_rel monotonic, align 8
  %displaced_header_offset = load i32, ptr @BasicLock.displaced_header_offset_in_bytes
  %destory_lock_record_addr = getelementptr inbounds i8, ptr %lock, i32 %displaced_header_offset
  %unused_mark_value = load i64, ptr @markWord.unused_mark_value
  store i64 %unused_mark_value, ptr %destory_lock_record_addr, align 8
  %monitor_acquied = extractvalue { i64, i1 } %monitor_cas, 1
  br i1 %monitor_acquied, label %return_true, label %check_recursive_monitor

check_recursive_monitor:
  %monitor_owner = extractvalue { i64, i1 } %monitor_cas, 0
  %is_recursive_monitor_lock = icmp eq i64 %monitor_owner, %current_thread_as_int
  br i1 %is_recursive_monitor_lock, label %increase_recursions, label %return_false

increase_recursions:
  %recursions_offset_no_monitor_value = load i32, ptr @ObjectMonitor.recursions_offset_no_monitor_value
  %recursions_addr = getelementptr inbounds i8, ptr %monitor_ptr, i32 %recursions_offset_no_monitor_value
  %recursions = load i64, ptr %recursions_addr, align 8
  %new_recursions = add i64 %recursions, 1
  store i64 %new_recursions, ptr %recursions_addr, align 8
  br label %return_true

return_true:
  ret i1 true

return_false:
  ret i1 false
}

; Increment held_monitor_count in JavaThread
define hotspotcc void @jeandle.increment_lock_count() "jeandle.template-helper" "lower-phase"="0" #0 {
entry:
  %held_monitor_count_offset = load i32, ptr @JavaThread.held_monitor_count_offset
  %held_monitor_count_offset_zext = zext i32 %held_monitor_count_offset to i64
  %held_monitor_count_addr = inttoptr i64 %held_monitor_count_offset_zext to ptr addrspace(2)
  %held_monitor_count = load i64, ptr addrspace(2) %held_monitor_count_addr, align 8
  %new_held_monitor_count = add i64 %held_monitor_count, 1
  store i64 %new_held_monitor_count, ptr addrspace(2) %held_monitor_count_addr, align 8
  ret void
}

; Decrement held_monitor_count in JavaThread
define hotspotcc void @jeandle.decrement_lock_count() "jeandle.template-helper" "lower-phase"="0" #0 {
entry:
  %held_monitor_count_offset = load i32, ptr @JavaThread.held_monitor_count_offset
  %held_monitor_count_offset_zext = zext i32 %held_monitor_count_offset to i64
  %held_monitor_count_addr = inttoptr i64 %held_monitor_count_offset_zext to ptr addrspace(2)
  %held_monitor_count = load i64, ptr addrspace(2) %held_monitor_count_addr, align 8
  %new_held_monitor_count = sub i64 %held_monitor_count, 1
  store i64 %new_held_monitor_count, ptr addrspace(2) %held_monitor_count_addr, align 8
  ret void
}

; clear the lock stack top oop in debug mode
define hotspotcc void @jeandle.clear_oop_in_lock_stack_top(i32 %lock_stack_top) "jeandle.template-helper" "lower-phase"="0" #0 {
entry:
  %is_debug = load i1, ptr @DEBUG_MODE
  br i1 %is_debug, label %debug_path, label %release_path

debug_path:
  %lock_stack_top_zext = zext i32 %lock_stack_top to i64
  %clear_oop_addr = inttoptr i64 %lock_stack_top_zext to ptr addrspace(2)
  store atomic i64 0, ptr addrspace(2) %clear_oop_addr unordered, align 8
  ret void

release_path:
  ret void
}

; Monitor enter/exit JavaOps are lower-phase=1 so they survive
; JavaOperationLower(0) (which runs before PEA) and reach PEA as a single
; opaque call each. PEA then folds balanced monitorenter/monitorexit pairs on
; virtual receivers (foldMonitorEnter/foldMonitorExit) and, on a deopt,
; records the lock as eliminated (deopt descriptor MonitorType index=1 with a
; VORef owner), which HotSpot re-acquires via relock_objects. At lower-phase=0
; the body is inlined before PEA into raw mark-word cmpxchg memory ops that
; PEA cannot recognize, so no lock would ever be elided. (Same lever already
; used by register_finalizer_if_needed and the allocation intrinsics.)
;
; Implementation of monitorenter when LockingMode == 0. A complete JavaOp:
; the fast path attempts the lock; every failure path falls through to the
; slow path, which delegates to the SharedRuntime slow routine. The fast path
; increments held_monitor_count on success; the slow path does NOT (the runtime
; routine manages its own counter), preserving the pre-refactor semantics.
; Fast path implementation of monitorenter when LockingMode == 0
define private hotspotcc void @jeandle.monitorenter_with_monitor_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %is_inflated = call hotspotcc i1 @jeandle.check_inflated(i64 %mark_word)
  br i1 %is_inflated, label %monitor_lock_fast_path, label %slow_path

monitor_lock_fast_path:
  %acquired = call hotspotcc i1 @jeandle.try_acquire_monitor_lock(i64 %mark_word, ptr addrspace(0) %lock)
  br i1 %acquired, label %increment_lock_count_and_return, label %slow_path

increment_lock_count_and_return:
  call hotspotcc void @jeandle.increment_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call hotspotcc void @SharedRuntime_complete_monitor_locking_C(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread)
  ret void
}

; Implementation of monitorenter when LockingMode == 1. Complete JavaOp:
; thin-lock fast path (with recursive-owner check); all failures go to slow_path.
; Fast path implementation of monitorenter when LockingMode == 1
define private hotspotcc void @jeandle.monitorenter_with_thin_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %is_inflated = call hotspotcc i1 @jeandle.check_inflated(i64 %mark_word)
  br i1 %is_inflated, label %monitor_lock_fast_path, label %thin_lock_path

thin_lock_path:
  %markWord_unlocked_value = load i64, ptr @markWord.unlocked_value
  %unlocked_mark_word = or i64 %mark_word, %markWord_unlocked_value
  store i64 %unlocked_mark_word, ptr %lock, align 8
  %lock_as_int = ptrtoint ptr %lock to i64
  %thin_lock_cas = cmpxchg ptr addrspace(1) %mark_word_addr, i64 %unlocked_mark_word, i64 %lock_as_int acq_rel monotonic, align 8
  %thin_lock_acquired = extractvalue { i64, i1 } %thin_lock_cas, 1
  br i1 %thin_lock_acquired, label %increment_lock_count_and_return, label %check_recursive_thin_lock

check_recursive_thin_lock:
  %stack_top = call hotspotcc i64 @jeandle.get_stack_pointer()
  %thin_lock_owner = extractvalue { i64, i1 } %thin_lock_cas, 0
  %offset_from_sp = sub i64 %thin_lock_owner, %stack_top
  %check_recursive_mask_value = load i64, ptr @check_recursive_mask_value
  %recursive_masked_value = and i64 %offset_from_sp, %check_recursive_mask_value
  store i64 %recursive_masked_value, ptr %lock, align 8
  %is_recursive_thin_lock = icmp eq i64 %recursive_masked_value, 0
  br i1 %is_recursive_thin_lock, label %increment_lock_count_and_return, label %slow_path

monitor_lock_fast_path:
  %acquired = call hotspotcc i1 @jeandle.try_acquire_monitor_lock(i64 %mark_word, ptr addrspace(0) %lock)
  br i1 %acquired, label %increment_lock_count_and_return, label %slow_path

increment_lock_count_and_return:
  call hotspotcc void @jeandle.increment_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call hotspotcc void @SharedRuntime_complete_monitor_locking_C(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread)
  ret void
}

; Implementation of monitorenter when LockingMode == 2. Complete JavaOp:
; lightweight-lock fast path (CAS + lock-stack push); all failures (stack full,
; CAS lost, inflated-monitor acquire fail) go to slow_path.
; Fast path implementation of monitorenter when LockingMode == 2
define private hotspotcc void @jeandle.monitorenter_with_lightweight_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %is_inflated = call hotspotcc i1 @jeandle.check_inflated(i64 %mark_word)
  br i1 %is_inflated, label %monitor_lock_fast_path, label %lightweight_lock_path

lightweight_lock_path:
  %lock_stack_top_offset = load i32, ptr @JavaThread.lock_stack_top_offset
  %lock_stack_top_offset_zext = zext i32 %lock_stack_top_offset to i64
  %lock_stack_top_addr = inttoptr i64 %lock_stack_top_offset_zext to ptr addrspace(2)
  %lock_stack_top = load i32, ptr addrspace(2) %lock_stack_top_addr, align 4
  %lock_stack_end = load i32, ptr @JavaThread.lock_stack_end
  %is_lock_stack_full = icmp sge i32 %lock_stack_top, %lock_stack_end
  br i1 %is_lock_stack_full, label %slow_path, label %lightweight_lock

lightweight_lock:
  %markWord_clear_lock_mask = load i64, ptr @markWord.clear_lock_mask
  %mark_word_clear_lock = and i64 %mark_word, %markWord_clear_lock_mask
  %markWord_unlocked_value = load i64, ptr @markWord.unlocked_value
  %unlocked_mark_word = or i64 %mark_word_clear_lock, %markWord_unlocked_value
  %lightweight_lock_cas = cmpxchg ptr addrspace(1) %mark_word_addr, i64 %unlocked_mark_word, i64 %mark_word_clear_lock acq_rel monotonic, align 8
  %lightweight_lock_acquired = extractvalue { i64, i1 } %lightweight_lock_cas, 1
  br i1 %lightweight_lock_acquired, label %push_oop_to_lock_stack, label %slow_path

push_oop_to_lock_stack:
  %lock_stack_top_zext = zext i32 %lock_stack_top to i64
  %store_oop_addr = inttoptr i64 %lock_stack_top_zext to ptr addrspace(2)
  store atomic ptr addrspace(1) %obj, ptr addrspace(2) %store_oop_addr unordered, align 8
  %oopSize = load i32, ptr @oopSize
  %lock_stack_top_increased = add i32 %lock_stack_top, %oopSize
  store i32 %lock_stack_top_increased, ptr addrspace(2) %lock_stack_top_addr, align 4
  br label %increment_lock_count_and_return

monitor_lock_fast_path:
  %acquired = call hotspotcc i1 @jeandle.try_acquire_monitor_lock(i64 %mark_word, ptr addrspace(0) %lock)
  br i1 %acquired, label %increment_lock_count_and_return, label %slow_path

increment_lock_count_and_return:
  call hotspotcc void @jeandle.increment_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  call hotspotcc void @SharedRuntime_complete_monitor_locking_C(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread)
  ret void
}

; Implementation of monitorexit when LockingMode == 0. Complete JavaOp: the
; fast path releases the lock and decrements held_monitor_count on success;
; failure falls through to the slow path. The slow path does NOT call
; decrement_lock_count (the pre-refactor user-IR slow path did not either);
; the runtime routine handles release on its own.
; Fast path implementation of monitorexit when LockingMode == 0
define private hotspotcc void @jeandle.monitorexit_with_monitor_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %released = call hotspotcc i1 @jeandle.try_release_monitor_lock(i64 %mark_word)
  br i1 %released, label %decrement_lock_count_and_return, label %slow_path

decrement_lock_count_and_return:
  call hotspotcc void @jeandle.decrement_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %callee_addr = load i64, ptr @SharedRuntime.complete_monitor_unlocking_C
  %callee = inttoptr i64 %callee_addr to ptr
  call void %callee(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread) #0
  ret void
}

; Implementation of monitorexit when LockingMode == 1. Complete JavaOp: thin
; recursive-unlock fast path, else inflated release, else thin-unlock CAS;
; all failures fall through to slow_path.
; Fast path implementation of monitorexit when LockingMode == 1
define private hotspotcc void @jeandle.monitorexit_with_thin_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %displaced_header_offset = load i32, ptr @BasicLock.displaced_header_offset_in_bytes
  %displaced_header_addr = getelementptr inbounds i8, ptr %lock, i32 %displaced_header_offset
  %displaced_header = load i64, ptr %displaced_header_addr, align 8
  %is_recursive_stack_unlock = icmp eq i64 %displaced_header, 0
  br i1 %is_recursive_stack_unlock, label %decrement_lock_count_and_return, label %check_if_lock_is_inflated

check_if_lock_is_inflated:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %is_inflated = call hotspotcc i1 @jeandle.check_inflated(i64 %mark_word)
  br i1 %is_inflated, label %monitor_unlock_fast_path, label %thin_unlock_path

thin_unlock_path:
  %lock_as_int = ptrtoint ptr %lock to i64
  %thin_lock_cas = cmpxchg ptr addrspace(1) %mark_word_addr, i64 %lock_as_int, i64 %displaced_header acq_rel monotonic, align 8
  %thin_lock_released = extractvalue { i64, i1 } %thin_lock_cas, 1
  br i1 %thin_lock_released, label %decrement_lock_count_and_return, label %slow_path

monitor_unlock_fast_path:
  %released = call hotspotcc i1 @jeandle.try_release_monitor_lock(i64 %mark_word)
  br i1 %released, label %decrement_lock_count_and_return, label %slow_path

decrement_lock_count_and_return:
  call hotspotcc void @jeandle.decrement_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %callee_addr = load i64, ptr @SharedRuntime.complete_monitor_unlocking_C
  %callee = inttoptr i64 %callee_addr to ptr
  call void %callee(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread) #0
  ret void
}

; Implementation of monitorexit when LockingMode == 2. Complete JavaOp:
; lightweight-unlock fast path (CAS + lock-stack pop); inflated release with an
; anonymous-owner guard. All failures fall through to slow_path.
; Fast path implementation of monitorexit when LockingMode == 2
define private hotspotcc void @jeandle.monitorexit_with_lightweight_lock(ptr addrspace(1) noundef nonnull nocapture %obj, ptr addrspace(0) noundef nonnull nocapture %lock) "lower-phase"="1" #0 {
entry:
  %mark_offset = load i32, ptr @oopDesc.mark_offset_in_bytes
  %mark_word_addr = getelementptr inbounds i8, ptr addrspace(1) %obj, i32 %mark_offset
  %mark_word = load atomic i64, ptr addrspace(1) %mark_word_addr unordered, align 8
  %is_inflated = call hotspotcc i1 @jeandle.check_inflated(i64 %mark_word)
  br i1 %is_inflated, label %check_anonymous_owner, label %lightweight_unlock_path

lightweight_unlock_path:
  %markWord_unlocked_value = load i64, ptr @markWord.unlocked_value
  %unlocked_mark_word = or i64 %mark_word, %markWord_unlocked_value
  %lightweight_lock_cas = cmpxchg ptr addrspace(1) %mark_word_addr, i64 %mark_word, i64 %unlocked_mark_word acq_rel monotonic, align 8
  %lightweight_lock_released = extractvalue { i64, i1 } %lightweight_lock_cas, 1
  br i1 %lightweight_lock_released, label %pop_oop_from_lock_stack, label %slow_path

pop_oop_from_lock_stack:
  %lock_stack_top_offset = load i32, ptr @JavaThread.lock_stack_top_offset
  %lock_stack_top_offset_zext = zext i32 %lock_stack_top_offset to i64
  %lock_stack_top_addr = inttoptr i64 %lock_stack_top_offset_zext to ptr addrspace(2)
  %lock_stack_top = load i32, ptr addrspace(2) %lock_stack_top_addr, align 4
  %oopSize = load i32, ptr @oopSize
  %new_lock_stack_top = sub i32 %lock_stack_top, %oopSize
  store i32 %new_lock_stack_top, ptr addrspace(2) %lock_stack_top_addr, align 4
  call hotspotcc void @jeandle.clear_oop_in_lock_stack_top(i32 %new_lock_stack_top)
  br label %decrement_lock_count_and_return

check_anonymous_owner:
  %monitor_ptr = inttoptr i64 %mark_word to ptr
  %owner_offset_no_monitor_value = load i32, ptr @ObjectMonitor.owner_offset_no_monitor_value
  %owner_addr = getelementptr inbounds i8, ptr %monitor_ptr, i32 %owner_offset_no_monitor_value
  %owner = load atomic volatile i64, ptr %owner_addr unordered, align 8
  %anonymous_owner_mask = load i64, ptr @ObjectMonitor.ANONYMOUS_OWNER
  %masked_owner = and i64 %owner, %anonymous_owner_mask
  %is_anonymous_owner = icmp ne i64 %masked_owner, 0
  br i1 %is_anonymous_owner, label %slow_path, label %monitor_unlock_fast_path

monitor_unlock_fast_path:
  %released = call hotspotcc i1 @jeandle.try_release_monitor_lock(i64 %mark_word)
  br i1 %released, label %decrement_lock_count_and_return, label %slow_path

decrement_lock_count_and_return:
  call hotspotcc void @jeandle.decrement_lock_count()
  ret void

slow_path:
  %current_thread = call hotspotcc ptr @jeandle.current_thread()
  %callee_addr = load i64, ptr @SharedRuntime.complete_monitor_unlocking_C
  %callee = inttoptr i64 %callee_addr to ptr
  call void %callee(ptr addrspace(1) %obj, ptr addrspace(0) %lock, ptr %current_thread) #0
  ret void
}

; String bulk kernels
;
; All ranges are validated by the frontend. Searches may return without
; polling, so they cannot cover an enclosing loop's safepoint poll. Scalar
; accesses retain Java's unordered semantics; vectors follow the bulk-array
; intrinsic contract. No operand aliasing attributes are inferred.
; Private kernels defer optional optimization until phase1 forces inlining;
; their callers then optimize normally with concrete encoding and layout.

; Preserve a byte-backed UTF16 character until constant and virtual contents
; can be consumed. Material characters keep one native-endian atomic read.
define private hotspotcc i16 @jeandle.string_getchar(ptr addrspace(1) noundef nonnull nocapture readonly %array, i32 %index) noinline "lower-phase"="1" #0 memory(read) {
entry:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %data = getelementptr inbounds i8, ptr addrspace(1) %array, i32 %base
  %address = getelementptr inbounds i16, ptr addrspace(1) %data, i32 %index
  %character = load atomic i16, ptr addrspace(1) %address unordered, align 2
  ret i16 %character
}

define private hotspotcc i32 @jeandle.string_equals(ptr addrspace(1) noundef nonnull nocapture readonly %a, ptr addrspace(1) noundef nonnull nocapture readonly %b, i32 %bytes) noinline optnone "lower-phase"="1" #0 memory(read) {
entry:
  %identical.raw = icmp eq ptr addrspace(1) %a, %b
  %identical = freeze i1 %identical.raw
  br i1 %identical, label %equal, label %compare
equal:
  ret i32 1
compare:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %ap = getelementptr i8, ptr addrspace(1) %a, i32 %base
  %bp = getelementptr i8, ptr addrspace(1) %b, i32 %base
  %n = zext i32 %bytes to i64
  %diff = call hotspotcc i32 @jeandle.memcmp(ptr addrspace(1) %ap, ptr addrspace(1) %bp, i64 %n)
  %same = icmp eq i32 %diff, 0
  %result = zext i1 %same to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.string_compare(ptr addrspace(1) noundef nonnull nocapture readonly %a, i32 %aCount, ptr addrspace(1) noundef nonnull nocapture readonly %b, i32 %bCount, i32 %encoding) noinline optnone "lower-phase"="1" #0 memory(read) {
entry:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %ap = getelementptr i8, ptr addrspace(1) %a, i32 %base
  %bp = getelementptr i8, ptr addrspace(1) %b, i32 %base
  %abit = and i32 %encoding, 1
  %bbit = and i32 %encoding, 2
  %au = icmp ne i32 %abit, 0
  %bu = icmp ne i32 %bbit, 0
  %result = call hotspotcc i32 @jeandle.string_compare_data(ptr addrspace(1) %ap, i32 %aCount, ptr addrspace(1) %bp, i32 %bCount, i1 %au, i1 %bu)
  ret i32 %result
}

; The first batch has matched. Poll before each remaining batch and derive
; both data addresses from their Java array bases in address space 1.
define private hotspotcc i32 @jeandle.string_compare_remaining(ptr addrspace(1) noundef nonnull %a, ptr addrspace(1) noundef nonnull %b, i32 %count, i32 %batch, i32 %encoding, i1 %equality) noinline optnone nounwind "lower-phase"="1" {
entry:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %ashift = and i32 %encoding, 1
  %bshift = lshr i32 %encoding, 1
  %au = icmp ne i32 %ashift, 0
  %bu = icmp ne i32 %bshift, 0
  br label %chunk
chunk:
  %start = phi i32 [ %batch, %entry ], [ %end, %matched ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %ap = getelementptr i8, ptr addrspace(1) %a, i32 %base
  %bp = getelementptr i8, ptr addrspace(1) %b, i32 %base
  %ao = shl i32 %start, %ashift
  %bo = shl i32 %start, %bshift
  %ad = getelementptr i8, ptr addrspace(1) %ap, i32 %ao
  %bd = getelementptr i8, ptr addrspace(1) %bp, i32 %bo
  %remaining = sub nuw i32 %count, %start
  %size = call i32 @llvm.umin.i32(i32 %remaining, i32 %batch)
  br i1 %equality, label %compare.bytes, label %compare.characters
compare.bytes:
  %bytes = zext i32 %size to i64
  %byte.diff = call hotspotcc i32 @jeandle.memcmp(ptr addrspace(1) %ad, ptr addrspace(1) %bd, i64 %bytes)
  br label %check
compare.characters:
  %char.diff = call hotspotcc i32 @jeandle.string_compare_data(ptr addrspace(1) %ad, i32 %size, ptr addrspace(1) %bd, i32 %size, i1 %au, i1 %bu)
  br label %check
check:
  %diff = phi i32 [ %byte.diff, %compare.bytes ], [ %char.diff, %compare.characters ]
  %equal = icmp eq i32 %diff, 0
  br i1 %equal, label %matched, label %done
matched:
  %end = add nuw i32 %start, %size
  %more = icmp ult i32 %end, %count
  br i1 %more, label %chunk, label %done
done:
  ret i32 %diff
}



declare ptr addrspace(1) @memchr(ptr addrspace(1) readonly, i32, i64) #0 nofree willreturn memory(argmem: read)

; Read exactly two complete code units. Mixed-width comparisons widen the
; Latin1 lanes in native order; same-width byte pairs need no widening.
define private hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %data, i32 %index, i1 %utf16, i1 %mixed) noinline optnone "lower-phase"="1" #0 memory(argmem: read) {
entry:
  %offset = zext i32 %index to i64
  br i1 %utf16, label %words, label %bytes
words:
  %wp = getelementptr i16, ptr addrspace(1) %data, i64 %offset
  %word = load i32, ptr addrspace(1) %wp, align 1
  ret i32 %word
bytes:
  %bp = getelementptr i8, ptr addrspace(1) %data, i64 %offset
  br i1 %mixed, label %widen, label %narrow
widen:
  %lanes = load <2 x i8>, ptr addrspace(1) %bp, align 1
  %wide = zext <2 x i8> %lanes to <2 x i16>
  %packed = bitcast <2 x i16> %wide to i32
  ret i32 %packed
narrow:
  %pair = load i16, ptr addrspace(1) %bp, align 1
  %result = zext i16 %pair to i32
  ret i32 %result
}

; Four UTF16 code units fit in one scalar register. Latin1 input is widened
; in native order when confirming a wide-source candidate.
define private hotspotcc i64 @jeandle.string_load_quad(ptr addrspace(1) %data, i32 %index, i1 %utf16) noinline optnone "lower-phase"="1" #0 memory(argmem: read) {
entry:
  %offset = zext i32 %index to i64
  br i1 %utf16, label %words, label %bytes
words:
  %wp = getelementptr i16, ptr addrspace(1) %data, i64 %offset
  %word = load i64, ptr addrspace(1) %wp, align 1
  ret i64 %word
bytes:
  %bp = getelementptr i8, ptr addrspace(1) %data, i64 %offset
  %lanes = load <4 x i8>, ptr addrspace(1) %bp, align 1
  %wide = zext <4 x i8> %lanes to <4 x i16>
  %packed = bitcast <4 x i16> %wide to i64
  ret i64 %packed
}

define private hotspotcc i32 @jeandle.string_indexof(ptr addrspace(1) noundef nonnull %src, i32 %srcCount, ptr addrspace(1) noundef nonnull %tgt, i32 %tgtCount, i32 %from, i32 %encoding) noinline optnone "lower-phase"="1" nounwind "jeandle.not-guaranteed-safepoint" {
entry:
  ; Integer-only JeandleStringSearch state. An entry alloca remains a fixed
  ; frame slot even when this invocation is inlined into a loop.
  %linear.state = alloca [10 x i32], align 4
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %sp = getelementptr i8, ptr addrspace(1) %src, i32 %base
  %tp = getelementptr i8, ptr addrspace(1) %tgt, i32 %base
  %sbit = and i32 %encoding, 1
  %tbit = and i32 %encoding, 2
  %su = icmp ne i32 %sbit, 0
  %tu = icmp ne i32 %tbit, 0
  %latin = icmp eq i32 %encoding, 0
  %same.encoding = icmp eq i1 %su, %tu
  %count64 = zext i32 %tgtCount to i64
  %byte.shift = zext i1 %su to i64
  %compare.bytes = shl i64 %count64, %byte.shift
  %little = icmp eq i16 bitcast (<16 x i1> <i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i16), 1
  %limit = sub i32 %srcCount, %tgtCount
  %fits = icmp sle i32 %from, %limit
  br i1 %fits, label %prepare, label %miss
prepare:
  %first = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 0, i1 %tu)
  %single = icmp eq i32 %tgtCount, 1
  br i1 %single, label %one, label %packed.check
one:
  %outside.latin1 = icmp ugt i32 %first, 255
  %source.latin1 = xor i1 %su, true
  %impossible = and i1 %outside.latin1, %source.latin1
  br i1 %impossible, label %miss, label %one.search
one.search:
  br i1 %su, label %one.word, label %one.byte
one.word:
  %one.result = call hotspotcc i32 @jeandle.string_find_char(ptr addrspace(1) %sp, i32 %first, i32 %from, i32 %srcCount, i1 %su) [ "deopt"() ]
  ret i32 %one.result
one.byte:
  %one.from = zext i32 %from to i64
  %one.end = zext i32 %srcCount to i64
  %one.batch = load i64, ptr @Jeandle.string_equals_batch
  br label %one.chunk
one.chunk:
  %one.pos = phi i64 [ %one.from, %one.byte ], [ %one.next, %one.poll ]
  %one.base = getelementptr i8, ptr addrspace(1) %sp, i64 %one.pos
  %one.left = sub nuw i64 %one.end, %one.pos
  %one.count = call i64 @llvm.umin.i64(i64 %one.left, i64 %one.batch)
  %one.found = call ptr addrspace(1) @memchr(ptr addrspace(1) %one.base, i32 %first, i64 %one.count) #0 nobuiltin
  %one.missed = icmp eq ptr addrspace(1) %one.found, null
  br i1 %one.missed, label %one.advance, label %one.hit
one.advance:
  %one.next = add nuw i64 %one.pos, %one.count
  %one.more = icmp ult i64 %one.next, %one.end
  br i1 %one.more, label %one.poll, label %miss
one.poll:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  br label %one.chunk
one.hit:
  %one.address = ptrtoint ptr addrspace(1) %one.found to i64
  %one.source = ptrtoint ptr addrspace(1) %sp to i64
  %one.offset = sub i64 %one.address, %one.source
  %one.index = trunc i64 %one.offset to i32
  ret i32 %one.index
packed.check:
  %packed.small = icmp ule i32 %tgtCount, 4
  br i1 %packed.small, label %packed.width, label %pair.dispatch
packed.width:
  %packed.mixed = xor i1 %su, %tu
  %packed.candidates = sub i32 %limit, %from
  %packed.short = icmp ult i32 %packed.candidates, 16
  %packed.available = sub i32 %srcCount, %from
  %packed.full.window = icmp uge i32 %packed.available, 16
  %packed.use.filter = and i1 %packed.short, %packed.full.window
  ; Wide four-unit candidates use one full register. Narrow candidates keep
  ; the pair confirmation shared with the two- and three-unit cases.
  %packed.four.units = icmp eq i32 %tgtCount, 4
  %packed.four = and i1 %packed.four.units, %su
  br i1 %packed.four, label %packed.quad.prepare, label %packed.prepare
packed.quad.prepare:
  %packed.needle = call hotspotcc i64 @jeandle.string_load_quad(ptr addrspace(1) %tp, i32 0, i1 %tu)
  br label %packed.quad.loop
packed.quad.loop:
  %packed.quad.pos = phi i32 [ %from, %packed.quad.prepare ], [ %packed.quad.next, %packed.quad.advance ]
  %packed.quad.value = call hotspotcc i64 @jeandle.string_load_quad(ptr addrspace(1) %sp, i32 %packed.quad.pos, i1 %su)
  %packed.quad.equal = icmp eq i64 %packed.quad.value, %packed.needle
  br i1 %packed.quad.equal, label %packed.quad.found, label %packed.quad.failed
packed.quad.found:
  ret i32 %packed.quad.pos
packed.quad.failed:
  br i1 %packed.use.filter, label %packed.filter, label %packed.quad.continue
packed.quad.continue:
  br i1 %packed.short, label %packed.quad.advance, label %pair.dispatch
packed.quad.advance:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %packed.quad.next = add i32 %packed.quad.pos, 1
  %packed.quad.more = icmp sle i32 %packed.quad.next, %limit
  br i1 %packed.quad.more, label %packed.quad.loop, label %miss, !llvm.loop !1
packed.prepare:
  ; The first and last pairs cover every character of a 2..4-unit needle.
  ; The validated complete candidate bounds both loads, even at array ends.
  %packed.tail = sub i32 %tgtCount, 2
  %packed.first = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %tp, i32 0, i1 %tu, i1 %packed.mixed)
  %packed.last = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %tp, i32 %packed.tail, i1 %tu, i1 %packed.mixed)
  %packed.probe.end = add i32 %from, %packed.tail
  %packed.probe.a = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %sp, i32 %from, i1 %su, i1 %packed.mixed)
  %packed.probe.b = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %sp, i32 %packed.probe.end, i1 %su, i1 %packed.mixed)
  %packed.probe.eq0 = icmp eq i32 %packed.probe.a, %packed.first
  %packed.probe.eq1 = icmp eq i32 %packed.probe.b, %packed.last
  %packed.probe.equal = and i1 %packed.probe.eq0, %packed.probe.eq1
  br i1 %packed.probe.equal, label %packed.probe.found, label %packed.probe.failed
packed.probe.found:
  ret i32 %from
packed.probe.failed:
  br i1 %packed.short, label %packed.filter.check, label %pair.dispatch
packed.filter.check:
  br i1 %packed.full.window, label %packed.filter, label %packed.loop.check
packed.filter:
  ; At most sixteen complete starts remain. Both sixteen-unit windows are
  ; inside the source: the first starts at from and the second ends at
  ; srcCount. Align endpoint bits with start bits before confirming a lane.
  br i1 %su, label %packed.filter.words, label %packed.filter.bytes
packed.filter.bytes:
  %packed.filter.ptr = getelementptr i8, ptr addrspace(1) %sp, i32 %from
  %packed.filter.data = load <16 x i8>, ptr addrspace(1) %packed.filter.ptr, align 1
  %packed.filter.char = trunc i32 %first to i8
  %packed.filter.seed = insertelement <16 x i8> poison, i8 %packed.filter.char, i32 0
  %packed.filter.splat = shufflevector <16 x i8> %packed.filter.seed, <16 x i8> poison, <16 x i32> zeroinitializer
  %packed.filter.matches = icmp eq <16 x i8> %packed.filter.data, %packed.filter.splat
  %packed.filter.byte.mask = bitcast <16 x i1> %packed.filter.matches to i16
  br label %packed.filter.first
packed.filter.words:
  %packed.filter.word.data = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %from, i1 true)
  %packed.filter.word.char = trunc i32 %first to i16
  %packed.filter.word.seed = insertelement <16 x i16> poison, i16 %packed.filter.word.char, i32 0
  %packed.filter.word.splat = shufflevector <16 x i16> %packed.filter.word.seed, <16 x i16> poison, <16 x i32> zeroinitializer
  %packed.filter.word.matches = icmp eq <16 x i16> %packed.filter.word.data, %packed.filter.word.splat
  %packed.filter.word.mask = bitcast <16 x i1> %packed.filter.word.matches to i16
  br label %packed.filter.first
packed.filter.first:
  %packed.filter.first.bits = phi i16 [ %packed.filter.byte.mask, %packed.filter.bytes ], [ %packed.filter.word.mask, %packed.filter.words ]
  %packed.filter.first.reverse = call i16 @llvm.bitreverse.i16(i16 %packed.filter.first.bits)
  %packed.filter.first.ordered = select i1 %little, i16 %packed.filter.first.bits, i16 %packed.filter.first.reverse
  %packed.filter.first.wide = zext i16 %packed.filter.first.ordered to i32
  %packed.filter.valid.count = add i32 %packed.candidates, 1
  %packed.filter.valid.one = shl i32 1, %packed.filter.valid.count
  %packed.filter.valid.mask = sub i32 %packed.filter.valid.one, 1
  %packed.filter.valid.first = and i32 %packed.filter.first.wide, %packed.filter.valid.mask
  ; The initial complete packed probe has already rejected the first start.
  %packed.filter.starts = and i32 %packed.filter.valid.first, -2
  %packed.filter.any.first = icmp ne i32 %packed.filter.starts, 0
  br i1 %packed.filter.any.first, label %packed.filter.last.prepare, label %miss
packed.filter.last.prepare:
  %packed.filter.last.offset = sub i32 %tgtCount, 1
  %packed.filter.last.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %packed.filter.last.offset, i1 %tu)
  %packed.filter.end = sub i32 %srcCount, 16
  br i1 %su, label %packed.filter.last.words, label %packed.filter.last.bytes
packed.filter.last.bytes:
  %packed.filter.last.ptr = getelementptr i8, ptr addrspace(1) %sp, i32 %packed.filter.end
  %packed.filter.last.data = load <16 x i8>, ptr addrspace(1) %packed.filter.last.ptr, align 1
  %packed.filter.last.byte = trunc i32 %packed.filter.last.char to i8
  %packed.filter.last.seed = insertelement <16 x i8> poison, i8 %packed.filter.last.byte, i32 0
  %packed.filter.last.splat = shufflevector <16 x i8> %packed.filter.last.seed, <16 x i8> poison, <16 x i32> zeroinitializer
  %packed.filter.last.matches = icmp eq <16 x i8> %packed.filter.last.data, %packed.filter.last.splat
  %packed.filter.last.byte.mask = bitcast <16 x i1> %packed.filter.last.matches to i16
  br label %packed.filter.done
packed.filter.last.words:
  %packed.filter.last.word.data = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %packed.filter.end, i1 true)
  %packed.filter.last.word = trunc i32 %packed.filter.last.char to i16
  %packed.filter.last.word.seed = insertelement <16 x i16> poison, i16 %packed.filter.last.word, i32 0
  %packed.filter.last.word.splat = shufflevector <16 x i16> %packed.filter.last.word.seed, <16 x i16> poison, <16 x i32> zeroinitializer
  %packed.filter.last.word.matches = icmp eq <16 x i16> %packed.filter.last.word.data, %packed.filter.last.word.splat
  %packed.filter.last.word.mask = bitcast <16 x i1> %packed.filter.last.word.matches to i16
  br label %packed.filter.done
packed.filter.done:
  %packed.filter.last.bits = phi i16 [ %packed.filter.last.byte.mask, %packed.filter.last.bytes ], [ %packed.filter.last.word.mask, %packed.filter.last.words ]
  %packed.filter.last.reverse = call i16 @llvm.bitreverse.i16(i16 %packed.filter.last.bits)
  %packed.filter.last.ordered = select i1 %little, i16 %packed.filter.last.bits, i16 %packed.filter.last.reverse
  %packed.filter.last.wide = zext i16 %packed.filter.last.ordered to i32
  %packed.filter.shift = sub i32 15, %packed.candidates
  %packed.filter.aligned = lshr i32 %packed.filter.last.wide, %packed.filter.shift
  %packed.filter.mask = and i32 %packed.filter.starts, %packed.filter.aligned
  %packed.filter.two = icmp eq i32 %tgtCount, 2
  br label %packed.filter.loop
packed.filter.loop:
  %packed.filter.pending = phi i32 [ %packed.filter.mask, %packed.filter.done ], [ %packed.filter.rest, %packed.filter.next ]
  %packed.filter.any = icmp ne i32 %packed.filter.pending, 0
  br i1 %packed.filter.any, label %packed.filter.candidate, label %miss
packed.filter.candidate:
  %packed.filter.lane = call i32 @llvm.cttz.i32(i32 %packed.filter.pending, i1 true)
  %packed.filter.pos = add i32 %from, %packed.filter.lane
  br i1 %packed.filter.two, label %packed.filter.found, label %packed.filter.middle
packed.filter.middle:
  ; Endpoints prove a two-unit match. For three or four units, the middle
  ; pair plus those endpoints covers every unit of the complete candidate.
  %packed.filter.middle.pos = add i32 %packed.filter.pos, 1
  %packed.filter.middle.source = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %sp, i32 %packed.filter.middle.pos, i1 %su, i1 %packed.mixed)
  %packed.filter.middle.target = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %tp, i32 1, i1 %tu, i1 %packed.mixed)
  %packed.filter.middle.equal = icmp eq i32 %packed.filter.middle.source, %packed.filter.middle.target
  br i1 %packed.filter.middle.equal, label %packed.filter.found, label %packed.filter.next
packed.filter.found:
  ret i32 %packed.filter.pos
packed.filter.next:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %packed.filter.minus.one = sub i32 %packed.filter.pending, 1
  %packed.filter.rest = and i32 %packed.filter.pending, %packed.filter.minus.one
  br label %packed.filter.loop, !llvm.loop !1
packed.loop.check:
  %packed.start = add i32 %from, 1
  %packed.has.next = icmp sle i32 %packed.start, %limit
  br i1 %packed.has.next, label %packed.loop, label %miss
packed.loop:
  %packed.pos = phi i32 [ %packed.start, %packed.loop.check ], [ %packed.next, %packed.advance ]
  %packed.end = add i32 %packed.pos, %packed.tail
  %packed.a = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %sp, i32 %packed.pos, i1 %su, i1 %packed.mixed)
  %packed.eq0 = icmp eq i32 %packed.a, %packed.first
  %packed.b = call hotspotcc i32 @jeandle.string_load_pair(ptr addrspace(1) %sp, i32 %packed.end, i1 %su, i1 %packed.mixed)
  %packed.eq1 = icmp eq i32 %packed.b, %packed.last
  %packed.equal = and i1 %packed.eq0, %packed.eq1
  br i1 %packed.equal, label %packed.found, label %packed.advance
packed.found:
  ret i32 %packed.pos
packed.advance:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %packed.next = add i32 %packed.pos, 1
  %packed.more = icmp sle i32 %packed.next, %limit
  br i1 %packed.more, label %packed.loop, label %miss, !llvm.loop !1
pair.dispatch:
  ; Charge failed confirmations by the bytes examined, including a partial
  ; final batch. Give a filter learned after a multi-batch mismatch one
  ; more confirmation before paying for Two-Way preprocessing.
  ; Mixed-width comparisons report only equality, so count full attempts.
  %batch = load i64, ptr @Jeandle.string_equals_batch
  %first.batch = call i64 @llvm.umin.i64(i64 %compare.bytes, i64 %batch)
  %attempts = shl i64 %first.batch, 6
  %floor.bytes = mul i64 %compare.bytes, 2
  %work.limit = call i64 @llvm.umax.i64(i64 %attempts, i64 %floor.bytes)
  %multiple.chunks = icmp ugt i64 %compare.bytes, %batch
  %learn.in.block = and i1 %multiple.chunks, %same.encoding
  %failures.max = select i1 %same.encoding, i64 %work.limit, i64 64
  %pair.only = icmp eq i32 %tgtCount, 2
  %last.offset = sub i32 %tgtCount, 1
  %candidate.count = sub i32 %limit, %from
  %small.source = icmp ult i32 %candidate.count, 15
  br i1 %small.source, label %unprepared, label %pair
unprepared:
  br label %scan.header
pair:
  %last = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %last.offset, i1 %tu)
  ; Equal endpoints use the adjacent character as the vector filter.
  %same.ends = icmp eq i32 %first, %last
  br i1 %same.ends, label %second, label %filter
second:
  %second.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 1, i1 %tu)
  br label %filter
filter:
  %prepared.filter.offset = phi i32 [ %last.offset, %pair ], [ 1, %second ]
  %prepared.filter.char = phi i32 [ %last, %pair ], [ %second.char, %second ]
  br label %scan.header
; The scan filters candidate positions in vector windows, then confirms each
; surviving lane with a full needle comparison. Adaptive filtering handles
; selective interior characters. The work budget bounds confirmations by
; O(target) before switching to the linear Two-Way search.
; All search polls replay the read-only invocation with its original arrays.
scan.header:
  %pos = phi i32 [ %from, %unprepared ], [ %from, %filter ], [ %next, %vector.next ], [ %l64.next.pos, %latin64.exit ], [ %empty32.pos, %vector.empty32.next ], [ %empty16.pos, %vector.empty16.next ], [ %empty4.pos, %vector.empty4.next ], [ %restart.index, %learning.found ]
  %refinement.state = phi i32 [ -4, %unprepared ], [ -4, %filter ], [ %refinement.exit, %vector.next ], [ %refinement.state, %latin64.exit ], [ %refinement.state, %vector.empty32.next ], [ %refinement.state, %vector.empty16.next ], [ %refinement.state, %vector.empty4.next ], [ %learning.mismatch, %learning.found ]
  %failures.state = phi i64 [ 0, %unprepared ], [ 0, %filter ], [ %failures.exit, %vector.next ], [ %failures.state, %latin64.exit ], [ %failures.state, %vector.empty32.next ], [ %failures.state, %vector.empty16.next ], [ %failures.state, %vector.empty4.next ], [ %failures.next, %learning.found ]
  %filter.offset = phi i32 [ 0, %unprepared ], [ %prepared.filter.offset, %filter ], [ %filter.offset, %vector.next ], [ %filter.offset, %latin64.exit ], [ %filter.offset, %vector.empty32.next ], [ %filter.offset, %vector.empty16.next ], [ %filter.offset, %vector.empty4.next ], [ %filter.offset, %learning.found ]
  %filter.char = phi i32 [ %first, %unprepared ], [ %prepared.filter.char, %filter ], [ %filter.char, %vector.next ], [ %filter.char, %latin64.exit ], [ %filter.char, %vector.empty32.next ], [ %filter.char, %vector.empty16.next ], [ %filter.char, %vector.empty4.next ], [ %filter.char, %learning.found ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %remaining = sub i32 %limit, %pos
  %more.candidates = icmp sge i32 %remaining, 0
  br i1 %more.candidates, label %scan.width, label %miss
scan.width:
  %wide16 = icmp sge i32 %remaining, 15
  br i1 %wide16, label %vector.prepare, label %short.width
short.width:
  %wide4 = icmp sge i32 %remaining, 3
  br i1 %wide4, label %short.window.check, label %scalar.load
; 4..15 complete candidates: a single 16-lane window pair replaces the
; multi-round 4-lane scan when both window loads end inside the source array
; (pos+filter.offset+16 <= srcCount). Lanes past the last complete candidate
; are masked off; every surviving lane is a complete, in-bounds candidate.
; A prepared filter checks a distinct needle position. Its positive offset
; also ensures that an adjacent-character refinement window stays in bounds.
short.window.check:
  %window.span = add i32 %filter.offset, 16
  %window.last = sub i32 %srcCount, %window.span
  %window.safe = icmp sle i32 %pos, %window.last
  %filter.prepared = icmp ne i32 %filter.offset, 0
  %window.usable = and i1 %window.safe, %filter.prepared
  br i1 %window.usable, label %short.window.dispatch, label %short.prepare
short.window.dispatch:
  br i1 %su, label %short.window.words, label %short.window.bytes
short.window.bytes:
  %swb.pos = zext i32 %pos to i64
  %swb.filter.pos = add i32 %pos, %filter.offset
  %swb.filter64 = zext i32 %swb.filter.pos to i64
  %swb.p0 = getelementptr i8, ptr addrspace(1) %sp, i64 %swb.pos
  %swb.p1 = getelementptr i8, ptr addrspace(1) %sp, i64 %swb.filter64
  %swb.v0 = load <16 x i8>, ptr addrspace(1) %swb.p0, align 1
  %swb.v1 = load <16 x i8>, ptr addrspace(1) %swb.p1, align 1
  %swb.first8 = trunc i32 %first to i8
  %swb.filter8 = trunc i32 %filter.char to i8
  %swb.f.ins = insertelement <16 x i8> poison, i8 %swb.first8, i32 0
  %swb.f.vec = shufflevector <16 x i8> %swb.f.ins, <16 x i8> poison, <16 x i32> zeroinitializer
  %swb.l.ins = insertelement <16 x i8> poison, i8 %swb.filter8, i32 0
  %swb.l.vec = shufflevector <16 x i8> %swb.l.ins, <16 x i8> poison, <16 x i32> zeroinitializer
  %swb.eq0 = icmp eq <16 x i8> %swb.v0, %swb.f.vec
  %swb.eq1 = icmp eq <16 x i8> %swb.v1, %swb.l.vec
  %swb.matches = and <16 x i1> %swb.eq0, %swb.eq1
  %swb.bits = bitcast <16 x i1> %swb.matches to i16
  %swb.first.fits = icmp ule i32 %first, 255
  %swb.filter.fits = icmp ule i32 %filter.char, 255
  %swb.chars.fit = and i1 %swb.first.fits, %swb.filter.fits
  %swb.masked.bits = select i1 %swb.chars.fit, i16 %swb.bits, i16 0
  br label %short.window.done
short.window.words:
  %sww.filter.pos = add i32 %pos, %filter.offset
  %sww.v0 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %pos, i1 true)
  %sww.v1 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %sww.filter.pos, i1 true)
  %sww.first16 = trunc i32 %first to i16
  %sww.filter16 = trunc i32 %filter.char to i16
  %sww.f.ins = insertelement <16 x i16> poison, i16 %sww.first16, i32 0
  %sww.f.vec = shufflevector <16 x i16> %sww.f.ins, <16 x i16> poison, <16 x i32> zeroinitializer
  %sww.l.ins = insertelement <16 x i16> poison, i16 %sww.filter16, i32 0
  %sww.l.vec = shufflevector <16 x i16> %sww.l.ins, <16 x i16> poison, <16 x i32> zeroinitializer
  %sww.eq0 = icmp eq <16 x i16> %sww.v0, %sww.f.vec
  %sww.eq1 = icmp eq <16 x i16> %sww.v1, %sww.l.vec
  %sww.matches = and <16 x i1> %sww.eq0, %sww.eq1
  %sww.bits = bitcast <16 x i1> %sww.matches to i16
  br label %short.window.done
short.window.done:
  %sw.bits = phi i16 [ %swb.masked.bits, %short.window.bytes ], [ %sww.bits, %short.window.words ]
  %sw.reverse = call i16 @llvm.bitreverse.i16(i16 %sw.bits)
  %sw.ordered = select i1 %little, i16 %sw.bits, i16 %sw.reverse
  %sw.mask32 = zext i16 %sw.ordered to i32
  %sw.valid.lanes = add i32 %remaining, 1
  %sw.valid.one = shl i32 1, %sw.valid.lanes
  %sw.valid.mask = sub i32 %sw.valid.one, 1
  %sw.masked = and i32 %sw.mask32, %sw.valid.mask
  %sw.any = icmp ne i32 %sw.masked, 0
  br i1 %sw.any, label %short.window.ready, label %vector.empty16.next
short.window.ready:
  br label %block.ready
short.prepare:
  ; Four complete candidates permit bounded first and endpoint vectors.
  ; Prepare the endpoint filter only when a first character matches.
  %short.pos = zext i32 %pos to i64
  br i1 %su, label %short.first.words, label %short.first.bytes
short.first.words:
  %short.word.ptr = getelementptr i16, ptr addrspace(1) %sp, i64 %short.pos
  %short.word.load = load <4 x i16>, ptr addrspace(1) %short.word.ptr, align 1
  %short.first16 = trunc i32 %first to i16
  %short.first.word.ins = insertelement <4 x i16> poison, i16 %short.first16, i32 0
  %short.first.word.vec = shufflevector <4 x i16> %short.first.word.ins, <4 x i16> poison, <4 x i32> zeroinitializer
  %short.first.word.eq = icmp eq <4 x i16> %short.word.load, %short.first.word.vec
  %short.first.word.bits = bitcast <4 x i1> %short.first.word.eq to i4
  br label %short.first.mask
short.first.bytes:
  %short.byte.ptr = getelementptr i8, ptr addrspace(1) %sp, i64 %short.pos
  %short.byte.load = load <4 x i8>, ptr addrspace(1) %short.byte.ptr, align 1
  %short.first8 = trunc i32 %first to i8
  %short.first.byte.ins = insertelement <4 x i8> poison, i8 %short.first8, i32 0
  %short.first.byte.vec = shufflevector <4 x i8> %short.first.byte.ins, <4 x i8> poison, <4 x i32> zeroinitializer
  %short.first.byte.eq = icmp eq <4 x i8> %short.byte.load, %short.first.byte.vec
  %short.first.byte.bits = bitcast <4 x i1> %short.first.byte.eq to i4
  %short.first.fits = icmp ule i32 %first, 255
  %short.first.byte.mask = select i1 %short.first.fits, i4 %short.first.byte.bits, i4 0
  br label %short.first.mask
short.first.mask:
  %short.first.bits = phi i4 [ %short.first.word.bits, %short.first.words ], [ %short.first.byte.mask, %short.first.bytes ]
  %short.any.first = icmp ne i4 %short.first.bits, 0
  br i1 %short.any.first, label %short.filter.prepare, label %vector.empty4.next
vector.empty4.next:
  ; Empty four-lane scans carry the filter state directly to the next window.
  %empty4.pos = add i32 %pos, 4
  br label %scan.header, !llvm.loop !1
short.filter.prepare:
  %short.last = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %last.offset, i1 %tu)
  %short.last.index = add i32 %pos, %last.offset
  %short.last.pos = zext i32 %short.last.index to i64
  br i1 %su, label %short.filter.words, label %short.filter.bytes
short.filter.words:
  %short.last.word.ptr = getelementptr i16, ptr addrspace(1) %sp, i64 %short.last.pos
  %short.last.word.load = load <4 x i16>, ptr addrspace(1) %short.last.word.ptr, align 1
  %short.last16 = trunc i32 %short.last to i16
  %short.last.word.ins = insertelement <4 x i16> poison, i16 %short.last16, i32 0
  %short.last.word.vec = shufflevector <4 x i16> %short.last.word.ins, <4 x i16> poison, <4 x i32> zeroinitializer
  %short.last.word.eq = icmp eq <4 x i16> %short.last.word.load, %short.last.word.vec
  %short.last.word.bits = bitcast <4 x i1> %short.last.word.eq to i4
  %short.word.matches = and i4 %short.first.bits, %short.last.word.bits
  br label %short.done
short.filter.bytes:
  %short.last.byte.ptr = getelementptr i8, ptr addrspace(1) %sp, i64 %short.last.pos
  %short.last.byte.load = load <4 x i8>, ptr addrspace(1) %short.last.byte.ptr, align 1
  %short.last8 = trunc i32 %short.last to i8
  %short.last.byte.ins = insertelement <4 x i8> poison, i8 %short.last8, i32 0
  %short.last.byte.vec = shufflevector <4 x i8> %short.last.byte.ins, <4 x i8> poison, <4 x i32> zeroinitializer
  %short.last.byte.eq = icmp eq <4 x i8> %short.last.byte.load, %short.last.byte.vec
  %short.last.byte.bits = bitcast <4 x i1> %short.last.byte.eq to i4
  %short.byte.matches = and i4 %short.first.bits, %short.last.byte.bits
  %short.last.fits = icmp ule i32 %short.last, 255
  %short.byte.mask = select i1 %short.last.fits, i4 %short.byte.matches, i4 0
  br label %short.done
short.done:
  %short.matches = phi i4 [ %short.word.matches, %short.filter.words ], [ %short.byte.mask, %short.filter.bytes ]
  %short.bits32 = zext i4 %short.matches to i32
  %short.reverse = call i32 @llvm.bitreverse.i32(i32 %short.bits32)
  %short.reverse4 = lshr i32 %short.reverse, 28
  %short.mask = select i1 %little, i32 %short.bits32, i32 %short.reverse4
  br label %block.ready
vector.prepare:
  %first16 = trunc i32 %first to i16
  %filter16 = trunc i32 %filter.char to i16
  %first.ins = insertelement <16 x i16> poison, i16 %first16, i32 0
  %first.vec = shufflevector <16 x i16> %first.ins, <16 x i16> poison, <16 x i32> zeroinitializer
  %filter.ins = insertelement <16 x i16> poison, i16 %filter16, i32 0
  %filter.vec = shufflevector <16 x i16> %filter.ins, <16 x i16> poison, <16 x i32> zeroinitializer
  %first8 = trunc i32 %first to i8
  %filter8 = trunc i32 %filter.char to i8
  %first.byte.ins = insertelement <32 x i8> poison, i8 %first8, i32 0
  %first.bytes = shufflevector <32 x i8> %first.byte.ins, <32 x i8> poison, <32 x i32> zeroinitializer
  %filter.byte.ins = insertelement <32 x i8> poison, i8 %filter8, i32 0
  %filter.bytes = shufflevector <32 x i8> %filter.byte.ins, <32 x i8> poison, <32 x i32> zeroinitializer
  %first.byte16.ins = insertelement <16 x i8> poison, i8 %first8, i32 0
  %first.bytes16 = shufflevector <16 x i8> %first.byte16.ins, <16 x i8> poison, <16 x i32> zeroinitializer
  %filter.byte16.ins = insertelement <16 x i8> poison, i8 %filter8, i32 0
  %filter.bytes16 = shufflevector <16 x i8> %filter.byte16.ins, <16 x i8> poison, <16 x i32> zeroinitializer
  br label %latin.check
latin.check:
  %wide32 = icmp sge i32 %remaining, 31
  %latin.wide = and i1 %wide32, %latin
  %latin.avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %wide64 = icmp sge i32 %remaining, 63
  %latin.use64 = and i1 %latin.avx512, %wide64
  %latin.scan64 = and i1 %latin.use64, %latin
  br i1 %latin.scan64, label %latin64.batch, label %latin.check32
latin.check32:
  br i1 %latin.wide, label %latin.load, label %vector.load
; One 64-byte window pair covers two 32-lane blocks. Both windows stay inside
; the source: lane 63 is a complete candidate, so pos+63+tgtCount <= srcCount.
; The two halves feed the existing 32-lane block machinery unchanged; an empty
; low half falls straight to the high half, and both empty advances 64 lanes
; with a single pair of loads. Only empty windows may stay in this leaf
; loop. Bound it by both the complete windows and the comparison batch,
; then return to the poll in scan.header before examining more candidates.
latin64.batch:
  ; The first full window was proved by the dispatch. Count only extra
  ; windows here so the post-tested loop has a visibly nonzero limit.
  %l64.available = sub nuw i32 %remaining, 63
  %l64.extra = lshr i32 %l64.available, 6
  %l64.bytes = trunc i64 %batch to i32
  %l64.blocks = lshr i32 %l64.bytes, 6
  %l64.bound = call i32 @llvm.umax.i32(i32 %l64.blocks, i32 1)
  %l64.cap = sub nuw i32 %l64.bound, 1
  %l64.last = call i32 @llvm.umin.i32(i32 %l64.extra, i32 %l64.cap)
  %l64.count = add nuw i32 %l64.last, 1
  br label %latin64.load
latin64.load:
  %l64.start = phi i32 [ %pos, %latin64.batch ], [ %l64.next.pos, %latin64.next ]
  %l64.index = phi i32 [ 0, %latin64.batch ], [ %l64.next.index, %latin64.next ]
  %l64.pos = zext i32 %l64.start to i64
  %l64.offset = zext i32 %filter.offset to i64
  %l64.filter64 = add nuw i64 %l64.pos, %l64.offset
  %l64.p0 = getelementptr i8, ptr addrspace(1) %sp, i64 %l64.pos
  %l64.p1 = getelementptr i8, ptr addrspace(1) %sp, i64 %l64.filter64
  %l64.v0 = load <64 x i8>, ptr addrspace(1) %l64.p0, align 1
  %l64.v1 = load <64 x i8>, ptr addrspace(1) %l64.p1, align 1
  %l64.first.ins = insertelement <64 x i8> poison, i8 %first8, i32 0
  %l64.first.splat = shufflevector <64 x i8> %l64.first.ins, <64 x i8> poison, <64 x i32> zeroinitializer
  %l64.filter.ins = insertelement <64 x i8> poison, i8 %filter8, i32 0
  %l64.filter.splat = shufflevector <64 x i8> %l64.filter.ins, <64 x i8> poison, <64 x i32> zeroinitializer
  %l64.eq0 = icmp eq <64 x i8> %l64.v0, %l64.first.splat
  %l64.eq1 = icmp eq <64 x i8> %l64.v1, %l64.filter.splat
  %l64.matches = and <64 x i1> %l64.eq0, %l64.eq1
  %l64.bits = bitcast <64 x i1> %l64.matches to i64
  %l64.reverse = call i64 @llvm.bitreverse.i64(i64 %l64.bits)
  %l64.ordered = select i1 %little, i64 %l64.bits, i64 %l64.reverse
  ; Empty windows need neither half-mask extraction nor candidate state.
  %l64.any = icmp ne i64 %l64.ordered, 0
  br i1 %l64.any, label %latin64.nonempty, label %latin64.next
latin64.nonempty:
  ; Prefer low-half candidates before preparing a high-half mask.
  %l64.lo = trunc i64 %l64.ordered to i32
  %l64.lo.any = icmp ne i32 %l64.lo, 0
  br i1 %l64.lo.any, label %latin64.lo.ready, label %latin64.hi.check
latin64.hi.check:
  %l64.shifted = lshr i64 %l64.ordered, 32
  %l64.hi = trunc i64 %l64.shifted to i32
  %l64.hi.any = icmp ne i32 %l64.hi, 0
  br i1 %l64.hi.any, label %latin64.hi.ready, label %latin64.next
latin64.next:
  %l64.next.pos = add nuw i32 %l64.start, 64
  %l64.next.index = add nuw i32 %l64.index, 1
  %l64.more = icmp ult i32 %l64.next.index, %l64.count
  br i1 %l64.more, label %latin64.load, label %latin64.exit, !llvm.loop !5
latin64.exit:
  br label %scan.header, !llvm.loop !1
latin64.lo.ready:
  br label %block.ready
latin64.hi.ready:
  %l64.hi.pos = add i32 %l64.start, 32
  br label %block.ready
latin.load:
  ; Both filter vectors end within the validated source range.
  %latin.pos = zext i32 %pos to i64
  %latin.filter = add i32 %pos, %filter.offset
  %latin.filter64 = zext i32 %latin.filter to i64
  %latin.p0 = getelementptr i8, ptr addrspace(1) %sp, i64 %latin.pos
  %latin.p1 = getelementptr i8, ptr addrspace(1) %sp, i64 %latin.filter64
  %latin.v0 = load <32 x i8>, ptr addrspace(1) %latin.p0, align 1
  %latin.v1 = load <32 x i8>, ptr addrspace(1) %latin.p1, align 1
  %latin.eq0 = icmp eq <32 x i8> %latin.v0, %first.bytes
  %latin.eq1 = icmp eq <32 x i8> %latin.v1, %filter.bytes
  %latin.matches = and <32 x i1> %latin.eq0, %latin.eq1
  %latin.bits = bitcast <32 x i1> %latin.matches to i32
  %latin.reverse = call i32 @llvm.bitreverse.i32(i32 %latin.bits)
  %latin.mask = select i1 %little, i32 %latin.bits, i32 %latin.reverse
  %latin.any = icmp ne i32 %latin.mask, 0
  br i1 %latin.any, label %latin.ready, label %vector.empty32.next
latin.ready:
  br label %block.ready
vector.load:
  %filter.pos = add i32 %pos, %filter.offset
  br i1 %latin, label %latin16.load, label %word.width.check
word.width.check:
  %w32.avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %w32.fits = icmp sge i32 %remaining, 31
  %w32.source = and i1 %w32.avx512, %su
  %w32.use = and i1 %w32.source, %w32.fits
  br i1 %w32.use, label %word32.load, label %word16.load
; A 32-character window pair halves the UTF16 scan iterations. Lane 31 is a
; complete candidate, so both 64-byte loads stay inside the source.
word32.load:
  %w32.pos64 = zext i32 %pos to i64
  %w32.fpos64 = zext i32 %filter.pos to i64
  %w32.p0 = getelementptr i16, ptr addrspace(1) %sp, i64 %w32.pos64
  %w32.p1 = getelementptr i16, ptr addrspace(1) %sp, i64 %w32.fpos64
  %w32.v0 = load <32 x i16>, ptr addrspace(1) %w32.p0, align 1
  %w32.v1 = load <32 x i16>, ptr addrspace(1) %w32.p1, align 1
  %w32.first.ins = insertelement <32 x i16> poison, i16 %first16, i32 0
  %w32.first.splat = shufflevector <32 x i16> %w32.first.ins, <32 x i16> poison, <32 x i32> zeroinitializer
  %w32.filter.ins = insertelement <32 x i16> poison, i16 %filter16, i32 0
  %w32.filter.splat = shufflevector <32 x i16> %w32.filter.ins, <32 x i16> poison, <32 x i32> zeroinitializer
  %w32.eq0 = icmp eq <32 x i16> %w32.v0, %w32.first.splat
  %w32.eq1 = icmp eq <32 x i16> %w32.v1, %w32.filter.splat
  %w32.matches = and <32 x i1> %w32.eq0, %w32.eq1
  %w32.bits = bitcast <32 x i1> %w32.matches to i32
  %w32.reverse = call i32 @llvm.bitreverse.i32(i32 %w32.bits)
  %w32.mask = select i1 %little, i32 %w32.bits, i32 %w32.reverse
  %w32.any = icmp ne i32 %w32.mask, 0
  br i1 %w32.any, label %word32.ready, label %vector.empty32.next
word32.ready:
  br label %block.ready
latin16.load:
  %latin16.pos = zext i32 %pos to i64
  %latin16.filter = zext i32 %filter.pos to i64
  %latin16.p0 = getelementptr i8, ptr addrspace(1) %sp, i64 %latin16.pos
  %latin16.p1 = getelementptr i8, ptr addrspace(1) %sp, i64 %latin16.filter
  %latin16.v0 = load <16 x i8>, ptr addrspace(1) %latin16.p0, align 1
  %latin16.v1 = load <16 x i8>, ptr addrspace(1) %latin16.p1, align 1
  %latin16.eq0 = icmp eq <16 x i8> %latin16.v0, %first.bytes16
  %latin16.eq1 = icmp eq <16 x i8> %latin16.v1, %filter.bytes16
  %latin16.matches = and <16 x i1> %latin16.eq0, %latin16.eq1
  br label %mask16
word16.load:
  %v0 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %pos, i1 %su)
  %v1 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %filter.pos, i1 %su)
  %eq0 = icmp eq <16 x i16> %v0, %first.vec
  %eq1 = icmp eq <16 x i16> %v1, %filter.vec
  %candidates = and <16 x i1> %eq0, %eq1
  br label %mask16
mask16:
  %matches16 = phi <16 x i1> [ %latin16.matches, %latin16.load ], [ %candidates, %word16.load ]
  %bits16 = bitcast <16 x i1> %matches16 to i16
  %reverse16 = call i16 @llvm.bitreverse.i16(i16 %bits16)
  %ordered16 = select i1 %little, i16 %bits16, i16 %reverse16
  %mask32 = zext i16 %ordered16 to i32
  %mask16.any = icmp ne i32 %mask32, 0
  br i1 %mask16.any, label %mask16.ready, label %vector.empty16.next
mask16.ready:
  br label %block.ready
; Empty windows need no candidate bookkeeping or failure-budget update.
vector.empty32.next:
  %empty32.pos = add i32 %pos, 32
  br label %scan.header, !llvm.loop !1
vector.empty16.next:
  %empty16.pos = add i32 %pos, 16
  br label %scan.header, !llvm.loop !1
scalar.load:
  %scalar.index = phi i32 [ %pos, %short.width ], [ %scalar.next.index, %scalar.next ]
  %scalar.first = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %sp, i32 %scalar.index, i1 %su)
  %scalar.first.same = icmp eq i32 %scalar.first, %first
  br i1 %scalar.first.same, label %scalar.filter, label %scalar.next
scalar.next:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %scalar.next.index = add i32 %scalar.index, 1
  %scalar.more = icmp sle i32 %scalar.next.index, %limit
  br i1 %scalar.more, label %scalar.load, label %miss
scalar.filter:
  %scalar.last = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %last.offset, i1 %tu)
  %scalar.last.index = add i32 %scalar.index, %last.offset
  %scalar.source.last = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %sp, i32 %scalar.last.index, i1 %su)
  %scalar.last.same = icmp eq i32 %scalar.source.last, %scalar.last
  br i1 %scalar.last.same, label %block.ready, label %scalar.next
block.ready:
  %block.pos = phi i32 [ %pos, %latin.ready ], [ %pos, %mask16.ready ], [ %pos, %short.done ], [ %scalar.index, %scalar.filter ], [ %pos, %short.window.ready ], [ %l64.start, %latin64.lo.ready ], [ %l64.hi.pos, %latin64.hi.ready ], [ %pos, %word32.ready ]
  %mask = phi i32 [ %latin.mask, %latin.ready ], [ %mask32, %mask16.ready ], [ %short.mask, %short.done ], [ 1, %scalar.filter ], [ %sw.masked, %short.window.ready ], [ %l64.lo, %latin64.lo.ready ], [ %l64.hi, %latin64.hi.ready ], [ %w32.mask, %word32.ready ]
  %block.size = phi i32 [ 32, %latin.ready ], [ 16, %mask16.ready ], [ 4, %short.done ], [ 1, %scalar.filter ], [ 16, %short.window.ready ], [ 32, %latin64.lo.ready ], [ 32, %latin64.hi.ready ], [ 32, %word32.ready ]
  ; Word-lane blocks (UTF16 sources) must refine with a word window; byte
  ; windows compare zext lanes and would mis-filter 16-bit candidates.
  %block.words = phi i1 [ false, %latin.ready ], [ false, %mask16.ready ], [ false, %short.done ], [ false, %scalar.filter ], [ false, %short.window.ready ], [ false, %latin64.lo.ready ], [ false, %latin64.hi.ready ], [ true, %word32.ready ]
  ; Every lane is a complete, in-bounds candidate. Refine dense endpoint
  ; matches with a distinct needle position; empty masks keep the two-load path.
  %block.has.candidates = icmp ne i32 %mask, 0
  br i1 %block.has.candidates, label %refine.check, label %vector.next
refine.check:
  %mask.minus.one = sub i32 %mask, 1
  %other.candidates = and i32 %mask, %mask.minus.one
  %dense = icmp ne i32 %other.candidates, 0
  %full.vector = icmp uge i32 %block.size, 16
  %refine = and i1 %dense, %full.vector
  br i1 %refine, label %refine.adjacent.check, label %block.filtered
refine.adjacent.check:
  %not.adjacent = icmp ne i32 %filter.offset, 1
  br i1 %not.adjacent, label %adjacent.prepare, label %refine.fixed.done
refine.fixed.done:
  ; Keep the fixed adjacent check on both learned and unlearned paths.
  %fixed.mask = phi i32 [ %mask, %refine.adjacent.check ], [ %adjacent.refined.mask, %adjacent.done ]
  %fixed.empty = icmp eq i32 %fixed.mask, 0
  br i1 %fixed.empty, label %vector.next, label %refine.fixed.nonempty
refine.fixed.nonempty:
  %fixed.mask.minus.one = sub i32 %fixed.mask, 1
  %fixed.other.candidates = and i32 %fixed.mask, %fixed.mask.minus.one
  %fixed.dense = icmp ne i32 %fixed.other.candidates, 0
  %learned.filter = icmp sgt i32 %refinement.state, 0
  %learned.use = and i1 %learned.filter, %fixed.dense
  br i1 %learned.use, label %refine.learned.check, label %block.filtered
refine.learned.check:
  %distinct.filter = icmp ne i32 %filter.offset, %refinement.state
  br i1 %distinct.filter, label %refine.learned.bounds, label %block.filtered
refine.learned.bounds:
  ; Partial final windows require an independent learned-offset load bound.
  %third.block64 = zext i32 %block.pos to i64
  %third.offset64 = zext i32 %refinement.state to i64
  %third.width64 = zext i32 %block.size to i64
  %third.start64 = add i64 %third.block64, %third.offset64
  %third.end64 = add i64 %third.start64, %third.width64
  %third.source64 = zext i32 %srcCount to i64
  %third.safe = icmp ule i64 %third.end64, %third.source64
  br i1 %third.safe, label %third.prepare, label %block.filtered
adjacent.prepare:
  %adjacent.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 1, i1 %tu)
  %adjacent.pos = add i32 %block.pos, 1
  br i1 %block.words, label %adjacent.words32, label %adjacent.size.dispatch
adjacent.size.dispatch:
  %adjacent.block32 = icmp eq i32 %block.size, 32
  br i1 %adjacent.block32, label %adjacent.bytes, label %adjacent.words
adjacent.words32:
  %adjacent.word32 = trunc i32 %adjacent.char to i16
  %adjacent.w32.ins = insertelement <32 x i16> poison, i16 %adjacent.word32, i32 0
  %adjacent.w32.splat = shufflevector <32 x i16> %adjacent.w32.ins, <32 x i16> poison, <32 x i32> zeroinitializer
  %adjacent.w32.off = zext i32 %adjacent.pos to i64
  %adjacent.w32.ptr = getelementptr i16, ptr addrspace(1) %sp, i64 %adjacent.w32.off
  %adjacent.w32.load = load <32 x i16>, ptr addrspace(1) %adjacent.w32.ptr, align 1
  %adjacent.w32.eq = icmp eq <32 x i16> %adjacent.w32.load, %adjacent.w32.splat
  %adjacent.w32.bits = bitcast <32 x i1> %adjacent.w32.eq to i32
  %adjacent.w32.reverse = call i32 @llvm.bitreverse.i32(i32 %adjacent.w32.bits)
  %adjacent.mask32w = select i1 %little, i32 %adjacent.w32.bits, i32 %adjacent.w32.reverse
  br label %adjacent.done
adjacent.bytes:
  %adjacent.byte = trunc i32 %adjacent.char to i8
  %adjacent.ins32 = insertelement <32 x i8> poison, i8 %adjacent.byte, i32 0
  %adjacent.vec32 = shufflevector <32 x i8> %adjacent.ins32, <32 x i8> poison, <32 x i32> zeroinitializer
  %adjacent.byte.offset64 = zext i32 %adjacent.pos to i64
  %adjacent.ptr = getelementptr i8, ptr addrspace(1) %sp, i64 %adjacent.byte.offset64
  %adjacent.load32 = load <32 x i8>, ptr addrspace(1) %adjacent.ptr, align 1
  %adjacent.eq32 = icmp eq <32 x i8> %adjacent.load32, %adjacent.vec32
  %adjacent.bits32 = bitcast <32 x i1> %adjacent.eq32 to i32
  %adjacent.reverse32 = call i32 @llvm.bitreverse.i32(i32 %adjacent.bits32)
  %adjacent.mask32 = select i1 %little, i32 %adjacent.bits32, i32 %adjacent.reverse32
  br label %adjacent.done
adjacent.words:
  %adjacent.word = trunc i32 %adjacent.char to i16
  %adjacent.ins16 = insertelement <16 x i16> poison, i16 %adjacent.word, i32 0
  %adjacent.vec16 = shufflevector <16 x i16> %adjacent.ins16, <16 x i16> poison, <16 x i32> zeroinitializer
  %adjacent.load16 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %adjacent.pos, i1 %su)
  %adjacent.eq16 = icmp eq <16 x i16> %adjacent.load16, %adjacent.vec16
  %adjacent.bits16 = bitcast <16 x i1> %adjacent.eq16 to i16
  %adjacent.reverse16 = call i16 @llvm.bitreverse.i16(i16 %adjacent.bits16)
  %adjacent.ordered16 = select i1 %little, i16 %adjacent.bits16, i16 %adjacent.reverse16
  %adjacent.mask16 = zext i16 %adjacent.ordered16 to i32
  br label %adjacent.done
adjacent.done:
  %adjacent.mask = phi i32 [ %adjacent.mask32, %adjacent.bytes ], [ %adjacent.mask16, %adjacent.words ], [ %adjacent.mask32w, %adjacent.words32 ]
  %adjacent.refined.mask = and i32 %mask, %adjacent.mask
  br label %refine.fixed.done
third.prepare:
  %third.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %refinement.state, i1 %tu)
  %third.pos = add i32 %block.pos, %refinement.state
  br i1 %block.words, label %third.words32, label %third.size.dispatch
third.size.dispatch:
  %block32 = icmp eq i32 %block.size, 32
  br i1 %block32, label %third.bytes, label %third.words
third.words32:
  %third.word32 = trunc i32 %third.char to i16
  %third.w32.ins = insertelement <32 x i16> poison, i16 %third.word32, i32 0
  %third.w32.splat = shufflevector <32 x i16> %third.w32.ins, <32 x i16> poison, <32 x i32> zeroinitializer
  %third.w32.off = zext i32 %third.pos to i64
  %third.w32.ptr = getelementptr i16, ptr addrspace(1) %sp, i64 %third.w32.off
  %third.w32.load = load <32 x i16>, ptr addrspace(1) %third.w32.ptr, align 1
  %third.w32.eq = icmp eq <32 x i16> %third.w32.load, %third.w32.splat
  %third.w32.bits = bitcast <32 x i1> %third.w32.eq to i32
  %third.w32.reverse = call i32 @llvm.bitreverse.i32(i32 %third.w32.bits)
  %third.mask32w = select i1 %little, i32 %third.w32.bits, i32 %third.w32.reverse
  br label %third.done
third.bytes:
  %third.byte = trunc i32 %third.char to i8
  %third.ins32 = insertelement <32 x i8> poison, i8 %third.byte, i32 0
  %third.vec32 = shufflevector <32 x i8> %third.ins32, <32 x i8> poison, <32 x i32> zeroinitializer
  %third.byte.offset64 = zext i32 %third.pos to i64
  %third.ptr = getelementptr i8, ptr addrspace(1) %sp, i64 %third.byte.offset64
  %third.load32 = load <32 x i8>, ptr addrspace(1) %third.ptr, align 1
  %third.eq32 = icmp eq <32 x i8> %third.load32, %third.vec32
  %third.bits32 = bitcast <32 x i1> %third.eq32 to i32
  %third.reverse32 = call i32 @llvm.bitreverse.i32(i32 %third.bits32)
  %third.mask32 = select i1 %little, i32 %third.bits32, i32 %third.reverse32
  br label %third.done
third.words:
  %third.word = trunc i32 %third.char to i16
  %third.ins16 = insertelement <16 x i16> poison, i16 %third.word, i32 0
  %third.vec16 = shufflevector <16 x i16> %third.ins16, <16 x i16> poison, <16 x i32> zeroinitializer
  %third.load16 = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %sp, i32 %third.pos, i1 %su)
  %third.eq16 = icmp eq <16 x i16> %third.load16, %third.vec16
  %third.bits16 = bitcast <16 x i1> %third.eq16 to i16
  %third.reverse16 = call i16 @llvm.bitreverse.i16(i16 %third.bits16)
  %third.ordered16 = select i1 %little, i16 %third.bits16, i16 %third.reverse16
  %third.mask16 = zext i16 %third.ordered16 to i32
  br label %third.done
third.done:
  %third.mask = phi i32 [ %third.mask32, %third.bytes ], [ %third.mask16, %third.words ], [ %third.mask32w, %third.words32 ]
  %refined.mask = and i32 %fixed.mask, %third.mask
  ; Empty learned masks preserve the current filter without resetting it.
  %third.empty = icmp eq i32 %refined.mask, 0
  br i1 %third.empty, label %vector.next, label %block.filtered
block.filtered:
  %candidate.mask = phi i32 [ %mask, %refine.check ], [ %fixed.mask, %refine.fixed.nonempty ], [ %fixed.mask, %refine.learned.check ], [ %fixed.mask, %refine.learned.bounds ], [ %refined.mask, %third.done ]
  ; A surviving learned mask resets only the filter-learning delay. The
  ; cumulative confirmation cost still bounds work across all windows.
  %refinement.initial = phi i32 [ %refinement.state, %refine.check ], [ %refinement.state, %refine.fixed.nonempty ], [ %refinement.state, %refine.learned.check ], [ %refinement.state, %refine.learned.bounds ], [ -4, %third.done ]
  br label %candidate.check
candidate.check:
  %pending = phi i32 [ %candidate.mask, %block.filtered ], [ %cleared, %candidate.next ]
  %refinement.candidate = phi i32 [ %refinement.initial, %block.filtered ], [ %refinement.after.failure, %candidate.next ]
  %failures.candidate = phi i64 [ %failures.state, %block.filtered ], [ %failures.next, %candidate.next ]
  %any = icmp ne i32 %pending, 0
  br i1 %any, label %candidate, label %vector.next
candidate:
  %lane = call i32 @llvm.cttz.i32(i32 %pending, i1 true)
  %index = add i32 %block.pos, %lane
  br i1 %pair.only, label %hit, label %candidate.validate
candidate.validate:
  %index64 = zext i32 %index to i64
  %shift = zext i1 %su to i64
  %offset = shl i64 %index64, %shift
  %candidate.ptr = getelementptr i8, ptr addrspace(1) %sp, i64 %offset
  br i1 %same.encoding, label %candidate.equals, label %candidate.compare
candidate.equals:
  ; Bound every comparison, including a long needle at a single candidate.
  br label %candidate.chunk
candidate.chunk:
  %start = phi i64 [ 0, %candidate.equals ], [ %end, %candidate.poll ]
  %left = sub nuw i64 %compare.bytes, %start
  %size = call i64 @llvm.umin.i64(i64 %left, i64 %batch)
  %source.chunk = getelementptr i8, ptr addrspace(1) %candidate.ptr, i64 %start
  %target.chunk = getelementptr i8, ptr addrspace(1) %tp, i64 %start
  %comparison = call hotspotcc i32 @jeandle.memcmp(ptr addrspace(1) %source.chunk, ptr addrspace(1) %target.chunk, i64 %size)
  %candidate.equal = icmp eq i32 %comparison, 0
  %end = add nuw i64 %start, %size
  %more = icmp ult i64 %end, %compare.bytes
  %continue = and i1 %candidate.equal, %more
  br i1 %continue, label %candidate.poll, label %candidate.result
candidate.poll:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  br label %candidate.chunk
candidate.compare:
  %wide = select i1 %su, ptr addrspace(1) %candidate.ptr, ptr addrspace(1) %tp
  %narrow = select i1 %su, ptr addrspace(1) %tp, ptr addrspace(1) %candidate.ptr
  %region.equal = call hotspotcc i1 @jeandle.string_region_equals_ul(ptr addrspace(1) %wide, ptr addrspace(1) %narrow, i32 %tgtCount) [ "deopt"() ]
  br label %candidate.result
candidate.result:
  %mismatch.start = phi i64 [ %start, %candidate.chunk ], [ 0, %candidate.compare ]
  %work = phi i64 [ %end, %candidate.chunk ], [ 1, %candidate.compare ]
  %matched = phi i1 [ %candidate.equal, %candidate.chunk ], [ %region.equal, %candidate.compare ]
  br i1 %matched, label %hit, label %candidate.failed
candidate.failed:
  %failures.next = add nuw i64 %failures.candidate, %work
  %failures.limit = icmp uge i64 %failures.next, %failures.max
  ; Compare the cost of confirming every remaining start with two scalar
  ; suffix passes. Budget 32 bytes of chunked memcmp per scalar character
  ; per pass, hence at most 64 Latin1 or 32 UTF16 confirmations. Keep the
  ; smaller allowance for mixed-width comparisons. All paths still poll.
  %memcmp.starts = select i1 %su, i32 32, i32 64
  %tail.limit = select i1 %same.encoding, i32 %memcmp.starts, i32 4
  %tail.starts = sub i32 %limit, %index
  %long.tail = icmp ugt i32 %tail.starts, %tail.limit
  %use.linear = and i1 %failures.limit, %long.tail
  br i1 %use.linear, label %candidate.linear, label %candidate.learning
candidate.linear:
  ; Allow a learned filter to reach the next vector window, but cap total
  ; full confirmations independently of the refreshable learning budget.
  ; Candidates through index have failed; resume at its successor.
  %linear.from = add i32 %index, 1
  %callee_addr = load i64, ptr @JeandleRuntimeRoutine.string_indexof_linear
  %callee = inttoptr i64 %callee_addr to ptr
  ; Each leaf bounds both preprocessing and search. A nonnegative start
  ; initializes the state, then -1 resumes with the relocated array data.
  %linear.batch = trunc i64 %batch to i32
  br label %linear.chunk
linear.chunk:
  %linear.start = phi i32 [ %linear.from, %candidate.linear ], [ -1, %linear.chunk ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %linear.result = call i32 %callee(ptr addrspace(1) %sp, i32 %srcCount, ptr addrspace(1) %tp, i32 %tgtCount, i32 %linear.start, i32 %encoding, ptr captures(none) %linear.state, i32 %linear.batch) #0
  %linear.continue = icmp eq i32 %linear.result, -2
  br i1 %linear.continue, label %linear.chunk, label %linear.done
linear.done:
  ret i32 %linear.result
candidate.learning:
  %learning.open = icmp slt i32 %refinement.candidate, 0
  br i1 %learning.open, label %candidate.budget, label %candidate.next
candidate.budget:
  %learning.budget.next = add i32 %refinement.candidate, 1
  %learning.fourth = icmp eq i32 %refinement.candidate, -1
  ; A failure past the first batch is already expensive enough to learn
  ; from. Keep the four-failure delay for cheap or mixed-width candidates.
  %learning.expensive = icmp ne i64 %mismatch.start, 0
  %learning.ready = or i1 %learning.fourth, %learning.expensive
  br i1 %learning.ready, label %learning.check, label %candidate.next
learning.check:
  ; Earlier complete batches compared equal. Start the mismatch probe
  ; at the first code unit overlapping the failed batch.
  %mismatch.units = lshr i64 %mismatch.start, %shift
  %mismatch.begin = trunc i64 %mismatch.units to i32
  ; Amortize a new mismatch probe over repeated full failures. Sparse blocks
  ; defer learning until a later dense window can benefit from the filter.
  %learning.mask.minus.one = sub i32 %candidate.mask, 1
  %learning.other = and i32 %candidate.mask, %learning.mask.minus.one
  %learning.dense = icmp ne i32 %learning.other, 0
  %learning.wide = icmp uge i32 %block.size, 16
  %learning.block64 = zext i32 %block.pos to i64
  %learning.width64 = zext i32 %block.size to i64
  %learning.next64 = add i64 %learning.block64, %learning.width64
  %learning.limit64 = zext i32 %limit to i64
  %learning.future = sub i64 %learning.limit64, %learning.next64
  %learning.has.window = icmp sge i64 %learning.future, 15
  %learning.vector = and i1 %learning.dense, %learning.wide
  ; A long confirmation can cost many batches. While there is still work
  ; budget, use the new filter on the untested part of this window too.
  %learning.budget.left = xor i1 %failures.limit, true
  %learning.restart = and i1 %learn.in.block, %learning.budget.left
  %learning.remaining = icmp uge i32 %tail.starts, 16
  %learning.room = select i1 %learning.restart, i1 %learning.remaining, i1 %learning.has.window
  %learning.use = and i1 %learning.vector, %learning.room
  br i1 %learning.use, label %learning.vector.header, label %learning.done
learning.vector.header:
  %learning.vector.i = phi i32 [ %mismatch.begin, %learning.check ], [ %learning.vector.next, %learning.vector.equal ]
  %learning.vector.left = sub i32 %tgtCount, %learning.vector.i
  %learning.vector.wide = icmp uge i32 %learning.vector.left, 16
  br i1 %learning.vector.wide, label %learning.vector.load, label %learning.header
learning.vector.load:
  %learning.vector.source = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %candidate.ptr, i32 %learning.vector.i, i1 %su)
  %learning.vector.target = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %tp, i32 %learning.vector.i, i1 %tu)
  %learning.vector.ne = icmp ne <16 x i16> %learning.vector.source, %learning.vector.target
  %learning.vector.bits = bitcast <16 x i1> %learning.vector.ne to i16
  %learning.vector.any = icmp ne i16 %learning.vector.bits, 0
  br i1 %learning.vector.any, label %learning.vector.found, label %learning.vector.equal
learning.vector.equal:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %learning.vector.next = add i32 %learning.vector.i, 16
  br label %learning.vector.header
learning.vector.found:
  %learning.vector.lane = call hotspotcc i32 @jeandle.string_first_lane(<16 x i1> %learning.vector.ne)
  %learning.vector.index = add i32 %learning.vector.i, %learning.vector.lane
  br label %learning.found
learning.header:
  %learning.i = phi i32 [ %learning.vector.i, %learning.vector.header ], [ %learning.next, %learning.same ]
  %learning.more = icmp ult i32 %learning.i, %tgtCount
  br i1 %learning.more, label %learning.load, label %learning.done
learning.load:
  %learning.source = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %candidate.ptr, i32 %learning.i, i1 %su)
  %learning.target = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tp, i32 %learning.i, i1 %tu)
  %learning.equal = icmp eq i32 %learning.source, %learning.target
  br i1 %learning.equal, label %learning.same, label %learning.scalar.found
learning.same:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %learning.next = add i32 %learning.i, 1
  br label %learning.header
learning.scalar.found:
  br label %learning.found
learning.found:
  %learning.mismatch = phi i32 [ %learning.vector.index, %learning.vector.found ], [ %learning.i, %learning.scalar.found ]
  %learning.interior = icmp ugt i32 %learning.mismatch, 1
  %learning.distinct = icmp ne i32 %learning.mismatch, %filter.offset
  %learning.keep = and i1 %learning.interior, %learning.distinct
  %learning.offset = select i1 %learning.keep, i32 %learning.mismatch, i32 0
  ; All earlier candidates have failed. Resume at the successor with the
  ; accumulated failure cost, polling at scan.header before reloading.
  %restart = and i1 %learning.keep, %learning.restart
  %restart.index = add i32 %index, 1
  br i1 %restart, label %scan.header, label %learning.done
learning.done:
  %learning.result = phi i32 [ -4, %learning.check ], [ 0, %learning.header ], [ %learning.offset, %learning.found ]
  br label %candidate.next
candidate.next:
  %refinement.after.failure = phi i32 [ %refinement.candidate, %candidate.learning ], [ %learning.budget.next, %candidate.budget ], [ %learning.result, %learning.done ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %without.lowest = sub i32 %pending, 1
  %cleared = and i32 %pending, %without.lowest
  br label %candidate.check
hit:
  ret i32 %index
vector.next:
  %refinement.exit = phi i32 [ %refinement.state, %block.ready ], [ %refinement.candidate, %candidate.check ], [ %refinement.state, %refine.fixed.done ], [ %refinement.state, %third.done ]
  %failures.exit = phi i64 [ %failures.state, %block.ready ], [ %failures.candidate, %candidate.check ], [ %failures.state, %refine.fixed.done ], [ %failures.state, %third.done ]
  %next = add i32 %block.pos, %block.size
  ; Keep vector preparation behind the width dispatch for scalar searches.
  br label %scan.header, !llvm.loop !1
miss:
  ret i32 -1
}

define private hotspotcc i32 @jeandle.string_indexof_char(ptr addrspace(1) noundef nonnull %src, i32 %ch, i32 %from, i32 %max, i1 %utf16) noinline optnone "lower-phase"="1" nounwind "jeandle.not-guaranteed-safepoint" {
entry:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %data = getelementptr i8, ptr addrspace(1) %src, i32 %base
  %result = call hotspotcc i32 @jeandle.string_find_char(ptr addrspace(1) %data, i32 %ch, i32 %from, i32 %max, i1 %utf16) [ "deopt"() ]
  ret i32 %result
}

; Native leaf kernels preserve element atomicity without exposing shared
; array accesses to ordinary LLVM vector memory operations.
declare i32 @string_compress_stub(ptr addrspace(1) nocapture readonly align 2,
                                  ptr addrspace(1) nocapture writeonly,
                                  i32) #0 nofree willreturn memory(argmem: readwrite)
declare void @string_inflate_stub(ptr addrspace(1) nocapture readonly,
                                  ptr addrspace(1) nocapture writeonly align 2,
                                  i32) #0 nofree willreturn memory(argmem: readwrite)

; Byte and char arrays both store UTF16 code units in native byte order.
define private hotspotcc void @jeandle.string_copy_utf16(ptr addrspace(1) noundef nonnull nocapture readonly %src, i32 %srcOff, ptr addrspace(1) noundef nonnull nocapture writeonly %dst, i32 %dstOff, i32 %count, i1 %srcBytes) noinline optnone "lower-phase"="1" #0 memory(read, argmem: readwrite) {
entry:
  %byte.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %char.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.char
  %sb = select i1 %srcBytes, i32 %byte.base, i32 %char.base
  %db = select i1 %srcBytes, i32 %char.base, i32 %byte.base
  %sdata = getelementptr i8, ptr addrspace(1) %src, i32 %sb
  %ddata = getelementptr i8, ptr addrspace(1) %dst, i32 %db
  %so = zext i32 %srcOff to i64
  %do = zext i32 %dstOff to i64
  %sp = getelementptr i16, ptr addrspace(1) %sdata, i64 %so
  %dp = getelementptr i16, ptr addrspace(1) %ddata, i64 %do
  %n = zext i32 %count to i64
  call void @StubRoutines_jshort_disjoint_arraycopy(ptr addrspace(1) align 2 %sp, ptr addrspace(1) align 2 %dp, i64 %n) #0
  ret void
}

define private hotspotcc i32 @jeandle.string_compress(ptr addrspace(1) noundef nonnull nocapture readonly %src, i32 %srcOff, ptr addrspace(1) noundef nonnull nocapture writeonly %dst, i32 %dstOff, i32 %count, i1 %srcBytes) noinline optnone "lower-phase"="1" #0 memory(read, argmem: readwrite) {
entry:
  %byte.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %char.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.char
  %sb = select i1 %srcBytes, i32 %byte.base, i32 %char.base
  %sdata = getelementptr i8, ptr addrspace(1) %src, i32 %sb
  %ddata = getelementptr i8, ptr addrspace(1) %dst, i32 %byte.base
  %so = zext i32 %srcOff to i64
  %do = zext i32 %dstOff to i64
  %sp = getelementptr i16, ptr addrspace(1) %sdata, i64 %so
  %dp = getelementptr i8, ptr addrspace(1) %ddata, i64 %do
  %result = call i32 @string_compress_stub(ptr addrspace(1) %sp, ptr addrspace(1) %dp, i32 %count) #0
  ret i32 %result
}

define private hotspotcc void @jeandle.string_inflate(ptr addrspace(1) noundef nonnull nocapture readonly %src, i32 %srcOff, ptr addrspace(1) noundef nonnull nocapture writeonly %dst, i32 %dstOff, i32 %count, i1 %dstBytes) noinline optnone "lower-phase"="1" #0 memory(read, argmem: readwrite) {
entry:
  %byte.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %char.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.char
  %db = select i1 %dstBytes, i32 %byte.base, i32 %char.base
  %sdata = getelementptr i8, ptr addrspace(1) %src, i32 %byte.base
  %ddata = getelementptr i8, ptr addrspace(1) %dst, i32 %db
  %so = zext i32 %srcOff to i64
  %do = zext i32 %dstOff to i64
  %sp = getelementptr i8, ptr addrspace(1) %sdata, i64 %so
  %dp = getelementptr i16, ptr addrspace(1) %ddata, i64 %do
  call void @string_inflate_stub(ptr addrspace(1) %sp, ptr addrspace(1) %dp, i32 %count) #0
  ret void
}

declare i32 @encode_iso_array_stub(ptr addrspace(1) nocapture readonly align 2,
                                  ptr addrspace(1) nocapture writeonly, i32) #0 nofree willreturn memory(argmem: readwrite)
declare i32 @encode_ascii_array_stub(ptr addrspace(1) nocapture readonly align 2,
                                    ptr addrspace(1) nocapture writeonly, i32) #0 nofree willreturn memory(argmem: readwrite)
declare i32 @count_positives_stub(ptr addrspace(1) nocapture readonly, i32) #0 nofree willreturn memory(argmem: read)

define private hotspotcc i32 @jeandle.encode_array(ptr addrspace(1) nocapture readonly %src, i32 %srcOff, ptr addrspace(1) nocapture writeonly %dst, i32 %dstOff, i32 %count, i1 %srcBytes, i1 %ascii) noinline optnone "lower-phase"="1" #0 memory(read, argmem: readwrite) {
entry:
  %nonempty = icmp sgt i32 %count, 0
  br i1 %nonempty, label %prepare, label %no.prefix
prepare:
  %byte.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %char.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.char
  %sb = select i1 %srcBytes, i32 %byte.base, i32 %char.base
  %sdata = getelementptr i8, ptr addrspace(1) %src, i32 %sb
  %ddata = getelementptr i8, ptr addrspace(1) %dst, i32 %byte.base
  %so = zext i32 %srcOff to i64
  %do = zext i32 %dstOff to i64
  %sp = getelementptr i16, ptr addrspace(1) %sdata, i64 %so
  %dp = getelementptr i8, ptr addrspace(1) %ddata, i64 %do
  ; Repeated unmappable characters can fail without entering the native leaf.
  %first = load atomic i16, ptr addrspace(1) %sp unordered, align 2
  %limit = select i1 %ascii, i16 127, i16 255
  %invalid = icmp ugt i16 %first, %limit
  br i1 %invalid, label %no.prefix, label %encode
encode:
  br i1 %ascii, label %encode.ascii, label %encode.iso
encode.ascii:
  %ascii.result = call i32 @encode_ascii_array_stub(ptr addrspace(1) %sp, ptr addrspace(1) %dp, i32 %count) #0
  ret i32 %ascii.result
encode.iso:
  %iso.result = call i32 @encode_iso_array_stub(ptr addrspace(1) %sp, ptr addrspace(1) %dp, i32 %count) #0
  ret i32 %iso.result
no.prefix:
  ret i32 0
}

define private hotspotcc i32 @jeandle.count_positives(ptr addrspace(1) nocapture readonly %src, i32 %offset, i32 %count) noinline optnone "lower-phase"="1" #0 memory(read) {
entry:
  %base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %data = getelementptr i8, ptr addrspace(1) %src, i32 %base
  %off = zext i32 %offset to i64
  %sp = getelementptr i8, ptr addrspace(1) %data, i64 %off
  %result = call i32 @count_positives_stub(ptr addrspace(1) %sp, i32 %count) #0
  ret i32 %result
}

; jdk.internal.util.ArraysSupport.vectorizedHashCode as grouped block Horner
; updates (all arithmetic wraps mod 2^32 like Java int). The frontend emits
; only the five constant basic types below, so the switch folds after inline.
; Each grouped iteration covers 32 elements with AVX2 or 64 with AVX-512.
; Four independent raw vector accumulators and the scalar seed chain multiply
; by 31^group_size. The epilogue applies per-lane coefficients
; 31^(group_size-1-laneoffset). With the AVX-512 tier enabled, weighted vectors
; carry the input terms across tiers until one final wrapping reduction; the
; scalar chain contains only seed*31^prefix_length. Otherwise each tier reduces
; separately, keeping the narrower kernels' control flow independent.
; Remaining groups of eight precede a pairwise scalar tail,
; h = 961*h + 31*x + y, as in C2/Graal.
; Word inputs of 8..15 elements use two 4-lane reads, matching buffers
; initialized by separate 8-byte stores.
; Signed length comparisons make empty/negative counts return initialValue.
; T_BOOLEAN reads unsigned bytes and T_CHAR unsigned native-order shorts
; from a byte[] payload, matching StringLatin1/StringUTF16.
define private hotspotcc i32 @jeandle.vectorized_hashcode(ptr addrspace(1) nocapture readonly %array, i32 %fromIndex, i32 %length, i32 %initialValue, i32 %basicType) noinline optnone "lower-phase"="1" #0 memory(read) {
entry:
  %empty = icmp sle i32 %length, 0
  br i1 %empty, label %done, label %dispatch
dispatch:
  %delayed.reduction = load i1, ptr @VM_Version.hashcode_vector_512bit
  switch i32 %basicType, label %unsupported [
    i32 4, label %boolean.entry
    i32 5, label %char.entry
    i32 8, label %byte.entry
    i32 9, label %short.entry
    i32 10, label %int.entry
  ]
unsupported:
  unreachable
boolean.entry:
  %boolean.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %boolean.data = getelementptr i8, ptr addrspace(1) %array, i32 %boolean.base
  %boolean.start = zext i32 %fromIndex to i64
  %boolean.count = sext i32 %length to i64
  ; Four independent chains cover 64 elements on AVX-512 and 32 on AVX2.
  %boolean.avx512 = load i1, ptr @VM_Version.hashcode_vector_512bit
  %boolean.ge64 = icmp sge i64 %boolean.count, 64
  %boolean.use.w16 = and i1 %boolean.avx512, %boolean.ge64
  br i1 %boolean.use.w16, label %boolean.w16.entry, label %boolean.w8.select
boolean.w8.select:
  %boolean.k.begin = phi i64 [ 0, %boolean.entry ], [ %boolean.w16.k, %boolean.w16.reduce ]
  %boolean.h.begin = phi i32 [ %initialValue, %boolean.entry ], [ %boolean.w16.h.final, %boolean.w16.reduce ]
  %boolean.remaining = sub i64 %boolean.count, %boolean.k.begin
  %boolean.ge32 = icmp sge i64 %boolean.remaining, 32
  br i1 %boolean.ge32, label %boolean.w8.check, label %boolean.mid.select
boolean.mid.select:
  ; Short inputs and grouped-loop remainders use one 8-lane accumulator
  ; before the scalar tail.
  %boolean.ge8 = icmp sge i64 %boolean.remaining, 8
  br i1 %boolean.ge8, label %boolean.mid.arch, label %boolean.tail
boolean.mid.arch:
  br i1 %delayed.reduction, label %boolean.x86.mid.entry, label %boolean.mid.check

boolean.w16.entry:
  br i1 %delayed.reduction, label %boolean.w16.load, label %boolean.w16.check
boolean.w16.first:
  ; The guarded first group initializes raw chains directly from its loads.
  %boolean.w16.first.h = mul i32 %initialValue, 1304393729
  br label %boolean.w16.check
boolean.w16.check:
  %boolean.w16.k = phi i64 [ 0, %boolean.w16.entry ], [ 64, %boolean.w16.first ], [ %boolean.w16.k.next, %boolean.w16.accumulate ]
  %boolean.w16.h = phi i32 [ %initialValue, %boolean.w16.entry ], [ %boolean.w16.first.h, %boolean.w16.first ], [ %boolean.w16.h.next, %boolean.w16.accumulate ]
  %boolean.w16.a0 = phi <16 x i32> [ zeroinitializer, %boolean.w16.entry ], [ %boolean.w16.b0.wide, %boolean.w16.first ], [ %boolean.w16.a0.next, %boolean.w16.accumulate ]
  %boolean.w16.a1 = phi <16 x i32> [ zeroinitializer, %boolean.w16.entry ], [ %boolean.w16.b1.wide, %boolean.w16.first ], [ %boolean.w16.a1.next, %boolean.w16.accumulate ]
  %boolean.w16.a2 = phi <16 x i32> [ zeroinitializer, %boolean.w16.entry ], [ %boolean.w16.b2.wide, %boolean.w16.first ], [ %boolean.w16.a2.next, %boolean.w16.accumulate ]
  %boolean.w16.a3 = phi <16 x i32> [ zeroinitializer, %boolean.w16.entry ], [ %boolean.w16.b3.wide, %boolean.w16.first ], [ %boolean.w16.a3.next, %boolean.w16.accumulate ]
  %boolean.w16.end = add i64 %boolean.count, -63
  %boolean.w16.more = icmp slt i64 %boolean.w16.k, %boolean.w16.end
  br i1 %boolean.w16.more, label %boolean.w16.body, label %boolean.w16.done
boolean.w16.body:
  br label %boolean.w16.load
boolean.w16.load:
  %boolean.w16.load.k = phi i64 [ 0, %boolean.w16.entry ], [ %boolean.w16.k, %boolean.w16.body ]
  %boolean.w16.load.h = phi i32 [ poison, %boolean.w16.entry ], [ %boolean.w16.h, %boolean.w16.body ]
  %boolean.w16.load.first = phi i1 [ true, %boolean.w16.entry ], [ false, %boolean.w16.body ]
  %boolean.w16.load.a0 = phi <16 x i32> [ poison, %boolean.w16.entry ], [ %boolean.w16.a0, %boolean.w16.body ]
  %boolean.w16.load.a1 = phi <16 x i32> [ poison, %boolean.w16.entry ], [ %boolean.w16.a1, %boolean.w16.body ]
  %boolean.w16.load.a2 = phi <16 x i32> [ poison, %boolean.w16.entry ], [ %boolean.w16.a2, %boolean.w16.body ]
  %boolean.w16.load.a3 = phi <16 x i32> [ poison, %boolean.w16.entry ], [ %boolean.w16.a3, %boolean.w16.body ]
  %boolean.w16.b0.off = add i64 %boolean.start, %boolean.w16.load.k
  %boolean.w16.b0.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.w16.b0.off
  %boolean.w16.b0.raw = load <16 x i8>, ptr addrspace(1) %boolean.w16.b0.p, align 1
  %boolean.w16.b0.wide = zext <16 x i8> %boolean.w16.b0.raw to <16 x i32>
  %boolean.w16.b1.pre = add i64 %boolean.start, %boolean.w16.load.k
  %boolean.w16.b1.off = add i64 %boolean.w16.b1.pre, 16
  %boolean.w16.b1.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.w16.b1.off
  %boolean.w16.b1.raw = load <16 x i8>, ptr addrspace(1) %boolean.w16.b1.p, align 1
  %boolean.w16.b1.wide = zext <16 x i8> %boolean.w16.b1.raw to <16 x i32>
  %boolean.w16.b2.pre = add i64 %boolean.start, %boolean.w16.load.k
  %boolean.w16.b2.off = add i64 %boolean.w16.b2.pre, 32
  %boolean.w16.b2.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.w16.b2.off
  %boolean.w16.b2.raw = load <16 x i8>, ptr addrspace(1) %boolean.w16.b2.p, align 1
  %boolean.w16.b2.wide = zext <16 x i8> %boolean.w16.b2.raw to <16 x i32>
  %boolean.w16.b3.pre = add i64 %boolean.start, %boolean.w16.load.k
  %boolean.w16.b3.off = add i64 %boolean.w16.b3.pre, 48
  %boolean.w16.b3.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.w16.b3.off
  %boolean.w16.b3.raw = load <16 x i8>, ptr addrspace(1) %boolean.w16.b3.p, align 1
  %boolean.w16.b3.wide = zext <16 x i8> %boolean.w16.b3.raw to <16 x i32>
  br i1 %boolean.w16.load.first, label %boolean.w16.first, label %boolean.w16.accumulate
boolean.w16.accumulate:
  %boolean.w16.a0.mul = mul <16 x i32> %boolean.w16.load.a0, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %boolean.w16.a0.next = add <16 x i32> %boolean.w16.a0.mul, %boolean.w16.b0.wide
  %boolean.w16.a1.mul = mul <16 x i32> %boolean.w16.load.a1, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %boolean.w16.a1.next = add <16 x i32> %boolean.w16.a1.mul, %boolean.w16.b1.wide
  %boolean.w16.a2.mul = mul <16 x i32> %boolean.w16.load.a2, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %boolean.w16.a2.next = add <16 x i32> %boolean.w16.a2.mul, %boolean.w16.b2.wide
  %boolean.w16.a3.mul = mul <16 x i32> %boolean.w16.load.a3, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %boolean.w16.a3.next = add <16 x i32> %boolean.w16.a3.mul, %boolean.w16.b3.wide
  %boolean.w16.h.next = mul i32 %boolean.w16.load.h, 1304393729
  %boolean.w16.k.next = add i64 %boolean.w16.load.k, 64
  br label %boolean.w16.check
boolean.w16.done:
  %boolean.w16.a0.coef = mul <16 x i32> %boolean.w16.a0, <i32 2120287199, i32 4086268993, i32 2487119775, i32 3128270977, i32 100911967, i32 280349889, i32 2364348191, i32 630458625, i32 20337375, i32 693392705, i32 438009503, i32 2369433985, i32 769170015, i32 1133190593, i32 4054427167, i32 4287207937>
  %boolean.w16.a1.coef = mul <16 x i32> %boolean.w16.a1, <i32 969581023, i32 1970939457, i32 3111619999, i32 2594226817, i32 3270273375, i32 3846270657, i32 124073247, i32 2359307009, i32 1461579999, i32 3372283713, i32 1632803999, i32 329765761, i32 1950300255, i32 1725480897, i32 1025491999, i32 2111290369>
  %boolean.w16.a2.coef = mul <16 x i32> %boolean.w16.a2, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953, i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %boolean.w16.a3.coef = mul <16 x i32> %boolean.w16.a3, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833, i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %boolean.w16.sum01 = add <16 x i32> %boolean.w16.a0.coef, %boolean.w16.a1.coef
  %boolean.w16.sum23 = add <16 x i32> %boolean.w16.a2.coef, %boolean.w16.a3.coef
  %boolean.w16.sum = add <16 x i32> %boolean.w16.sum01, %boolean.w16.sum23
  br i1 %delayed.reduction, label %boolean.x86.w16.select, label %boolean.w16.reduce
boolean.w16.reduce:
  %boolean.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %boolean.w16.sum)
  %boolean.w16.h.final = add i32 %boolean.w16.h, %boolean.w16.reduced
  br label %boolean.w8.select
boolean.x86.w16.select:
  %boolean.x86.w16.remaining = sub i64 %boolean.count, %boolean.w16.k
  %boolean.x86.w16.ge8 = icmp sge i64 %boolean.x86.w16.remaining, 8
  br i1 %boolean.x86.w16.ge8, label %boolean.x86.w16.fold, label %boolean.x86.w16.reduce
boolean.x86.w16.reduce:
  %boolean.x86.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %boolean.w16.sum)
  %boolean.x86.w16.final = add i32 %boolean.w16.h, %boolean.x86.w16.reduced
  br label %boolean.tail
boolean.x86.w16.fold:
  ; These lanes already include their position weights. Folding preserves their sum.
  %boolean.x86.w16.lo = shufflevector <16 x i32> %boolean.w16.sum, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %boolean.x86.w16.hi = shufflevector <16 x i32> %boolean.w16.sum, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %boolean.x86.w16.u = add <8 x i32> %boolean.x86.w16.lo, %boolean.x86.w16.hi
  %boolean.x86.w16.ge32 = icmp sge i64 %boolean.x86.w16.remaining, 32
  br i1 %boolean.x86.w16.ge32, label %boolean.w8.load, label %boolean.x86.vector.select

boolean.w8.check:
  %boolean.k = phi i64 [ %boolean.k.begin, %boolean.w8.select ], [ %boolean.k.next, %boolean.w8.accumulate ]
  %boolean.h = phi i32 [ %boolean.h.begin, %boolean.w8.select ], [ %boolean.h.next, %boolean.w8.accumulate ]
  %boolean.a0 = phi <8 x i32> [ zeroinitializer, %boolean.w8.select ], [ %boolean.a0.next, %boolean.w8.accumulate ]
  %boolean.a1 = phi <8 x i32> [ zeroinitializer, %boolean.w8.select ], [ %boolean.a1.next, %boolean.w8.accumulate ]
  %boolean.a2 = phi <8 x i32> [ zeroinitializer, %boolean.w8.select ], [ %boolean.a2.next, %boolean.w8.accumulate ]
  %boolean.a3 = phi <8 x i32> [ zeroinitializer, %boolean.w8.select ], [ %boolean.a3.next, %boolean.w8.accumulate ]
  %boolean.end = add i64 %boolean.count, -31
  %boolean.more = icmp slt i64 %boolean.k, %boolean.end
  br i1 %boolean.more, label %boolean.w8.body, label %boolean.w8.done
boolean.w8.body:
  br label %boolean.w8.load
boolean.w8.load:
  %boolean.load.k = phi i64 [ %boolean.k, %boolean.w8.body ], [ %boolean.w16.k, %boolean.x86.w16.fold ]
  %boolean.load.h = phi i32 [ %boolean.h, %boolean.w8.body ], [ %boolean.w16.h, %boolean.x86.w16.fold ]
  %boolean.load.u = phi <8 x i32> [ zeroinitializer, %boolean.w8.body ], [ %boolean.x86.w16.u, %boolean.x86.w16.fold ]
  %boolean.load.r32 = phi i1 [ false, %boolean.w8.body ], [ true, %boolean.x86.w16.fold ]
  %boolean.load.a0 = phi <8 x i32> [ %boolean.a0, %boolean.w8.body ], [ poison, %boolean.x86.w16.fold ]
  %boolean.load.a1 = phi <8 x i32> [ %boolean.a1, %boolean.w8.body ], [ poison, %boolean.x86.w16.fold ]
  %boolean.load.a2 = phi <8 x i32> [ %boolean.a2, %boolean.w8.body ], [ poison, %boolean.x86.w16.fold ]
  %boolean.load.a3 = phi <8 x i32> [ %boolean.a3, %boolean.w8.body ], [ poison, %boolean.x86.w16.fold ]
  %boolean.kbase = add i64 %boolean.start, %boolean.load.k
  %boolean.b0.off = add i64 %boolean.kbase, 0
  %boolean.b0.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.b0.off
  %boolean.b0.raw = load <8 x i8>, ptr addrspace(1) %boolean.b0.p, align 1
  %boolean.b0.wide = zext <8 x i8> %boolean.b0.raw to <8 x i32>
  %boolean.b1.off = add i64 %boolean.kbase, 8
  %boolean.b1.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.b1.off
  %boolean.b1.raw = load <8 x i8>, ptr addrspace(1) %boolean.b1.p, align 1
  %boolean.b1.wide = zext <8 x i8> %boolean.b1.raw to <8 x i32>
  %boolean.b2.off = add i64 %boolean.kbase, 16
  %boolean.b2.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.b2.off
  %boolean.b2.raw = load <8 x i8>, ptr addrspace(1) %boolean.b2.p, align 1
  %boolean.b2.wide = zext <8 x i8> %boolean.b2.raw to <8 x i32>
  %boolean.b3.off = add i64 %boolean.kbase, 24
  %boolean.b3.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.b3.off
  %boolean.b3.raw = load <8 x i8>, ptr addrspace(1) %boolean.b3.p, align 1
  %boolean.b3.wide = zext <8 x i8> %boolean.b3.raw to <8 x i32>
  br i1 %boolean.load.r32, label %boolean.x86.r32.dot, label %boolean.w8.accumulate
boolean.w8.accumulate:
  %boolean.a0.mul = mul <8 x i32> %boolean.load.a0, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %boolean.a0.next = add <8 x i32> %boolean.a0.mul, %boolean.b0.wide
  %boolean.a1.mul = mul <8 x i32> %boolean.load.a1, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %boolean.a1.next = add <8 x i32> %boolean.a1.mul, %boolean.b1.wide
  %boolean.a2.mul = mul <8 x i32> %boolean.load.a2, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %boolean.a2.next = add <8 x i32> %boolean.a2.mul, %boolean.b2.wide
  %boolean.a3.mul = mul <8 x i32> %boolean.load.a3, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %boolean.a3.next = add <8 x i32> %boolean.a3.mul, %boolean.b3.wide
  %boolean.h.next = mul i32 %boolean.load.h, 2111290369
  %boolean.k.next = add i64 %boolean.load.k, 32
  br label %boolean.w8.check
boolean.w8.done:
  %boolean.a0.coef = mul <8 x i32> %boolean.a0, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %boolean.a1.coef = mul <8 x i32> %boolean.a1, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %boolean.a2.coef = mul <8 x i32> %boolean.a2, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %boolean.a3.coef = mul <8 x i32> %boolean.a3, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %boolean.sum01 = add <8 x i32> %boolean.a0.coef, %boolean.a1.coef
  %boolean.sum23 = add <8 x i32> %boolean.a2.coef, %boolean.a3.coef
  %boolean.sum = add <8 x i32> %boolean.sum01, %boolean.sum23
  br i1 %delayed.reduction, label %boolean.x86.vector.select, label %boolean.w8.reduce
boolean.w8.reduce:
  %boolean.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %boolean.sum)
  %boolean.h.final = add i32 %boolean.h, %boolean.reduced
  br label %boolean.mid.check
boolean.x86.r32.dot:
  ; At most one 32-element block remains after the wide main loop.
  %boolean.x86.r32.a0.coef = mul <8 x i32> %boolean.b0.wide, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %boolean.x86.r32.a1.coef = mul <8 x i32> %boolean.b1.wide, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %boolean.x86.r32.a2.coef = mul <8 x i32> %boolean.b2.wide, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %boolean.x86.r32.a3.coef = mul <8 x i32> %boolean.b3.wide, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %boolean.x86.r32.sum01 = add <8 x i32> %boolean.x86.r32.a0.coef, %boolean.x86.r32.a1.coef
  %boolean.x86.r32.sum23 = add <8 x i32> %boolean.x86.r32.a2.coef, %boolean.x86.r32.a3.coef
  %boolean.x86.r32.sum = add <8 x i32> %boolean.x86.r32.sum01, %boolean.x86.r32.sum23
  %boolean.x86.r32.scaled = mul <8 x i32> %boolean.load.u, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %boolean.x86.r32.u = add <8 x i32> %boolean.x86.r32.scaled, %boolean.x86.r32.sum
  %boolean.x86.r32.s = mul i32 %boolean.load.h, 2111290369
  %boolean.x86.r32.k = add i64 %boolean.load.k, 32
  br label %boolean.x86.vector.select
boolean.x86.vector.select:
  %boolean.x86.k = phi i64 [ %boolean.k, %boolean.w8.done ], [ %boolean.w16.k, %boolean.x86.w16.fold ], [ %boolean.x86.r32.k, %boolean.x86.r32.dot ]
  %boolean.x86.s = phi i32 [ %boolean.h, %boolean.w8.done ], [ %boolean.w16.h, %boolean.x86.w16.fold ], [ %boolean.x86.r32.s, %boolean.x86.r32.dot ]
  %boolean.x86.u = phi <8 x i32> [ %boolean.sum, %boolean.w8.done ], [ %boolean.x86.w16.u, %boolean.x86.w16.fold ], [ %boolean.x86.r32.u, %boolean.x86.r32.dot ]
  %boolean.x86.remaining = sub i64 %boolean.count, %boolean.x86.k
  %boolean.x86.ge8 = icmp sge i64 %boolean.x86.remaining, 8
  br i1 %boolean.x86.ge8, label %boolean.x86.mid.scale, label %boolean.x86.reduce
boolean.x86.mid.scale:
  ; Scale the weighted prefix independently of the raw suffix recurrence.
  %boolean.x86.mid.items = and i64 %boolean.x86.remaining, -8
  %boolean.x86.mid.is8 = icmp eq i64 %boolean.x86.mid.items, 8
  %boolean.x86.mid.is16 = icmp eq i64 %boolean.x86.mid.items, 16
  %boolean.x86.mid.p16or24 = select i1 %boolean.x86.mid.is16, i32 1353309697, i32 2217757953
  %boolean.x86.mid.power = select i1 %boolean.x86.mid.is8, i32 2487512833, i32 %boolean.x86.mid.p16or24
  %boolean.x86.mid.power.lane = insertelement <8 x i32> poison, i32 %boolean.x86.mid.power, i32 0
  %boolean.x86.mid.power.vector = shufflevector <8 x i32> %boolean.x86.mid.power.lane, <8 x i32> poison, <8 x i32> zeroinitializer
  %boolean.x86.mid.scaled.u = mul <8 x i32> %boolean.x86.u, %boolean.x86.mid.power.vector
  br label %boolean.x86.mid.entry
boolean.x86.mid.entry:
  %boolean.x86.mid.begin = phi i64 [ %boolean.k.begin, %boolean.mid.arch ], [ %boolean.x86.k, %boolean.x86.mid.scale ]
  %boolean.x86.mid.s = phi i32 [ %boolean.h.begin, %boolean.mid.arch ], [ %boolean.x86.s, %boolean.x86.mid.scale ]
  %boolean.x86.mid.u = phi <8 x i32> [ zeroinitializer, %boolean.mid.arch ], [ %boolean.x86.mid.scaled.u, %boolean.x86.mid.scale ]
  %boolean.x86.mid.prefix = phi i1 [ false, %boolean.mid.arch ], [ true, %boolean.x86.mid.scale ]
  ; The first guarded load initializes the raw suffix without a zero multiply.
  br label %boolean.mid.load
boolean.x86.mid.peeled:
  %boolean.x86.mid.first.next = add i64 %boolean.mid.load.k, 8
  %boolean.x86.mid.first.s = mul i32 %boolean.mid.load.s, 2487512833
  br label %boolean.x86.mid.check
boolean.x86.mid.check:
  %boolean.x86.mid.k = phi i64 [ %boolean.x86.mid.first.next, %boolean.x86.mid.peeled ], [ %boolean.mid.k.next, %boolean.x86.mid.next ]
  %boolean.x86.mid.acc = phi <8 x i32> [ %boolean.mid.wide, %boolean.x86.mid.peeled ], [ %boolean.mid.acc.next, %boolean.x86.mid.next ]
  %boolean.x86.mid.saved.s = phi i32 [ %boolean.x86.mid.first.s, %boolean.x86.mid.peeled ], [ %boolean.x86.mid.next.s, %boolean.x86.mid.next ]
  %boolean.x86.mid.saved.u = phi <8 x i32> [ %boolean.mid.load.u, %boolean.x86.mid.peeled ], [ %boolean.mid.load.u, %boolean.x86.mid.next ]
  %boolean.x86.mid.saved.prefix = phi i1 [ %boolean.mid.load.prefix, %boolean.x86.mid.peeled ], [ %boolean.mid.load.prefix, %boolean.x86.mid.next ]
  %boolean.x86.mid.end = add i64 %boolean.count, -7
  %boolean.x86.mid.more = icmp slt i64 %boolean.x86.mid.k, %boolean.x86.mid.end
  br i1 %boolean.x86.mid.more, label %boolean.mid.load, label %boolean.x86.mid.done
boolean.x86.mid.next:
  %boolean.x86.mid.next.s = mul i32 %boolean.mid.load.s, 2487512833
  br label %boolean.x86.mid.check
boolean.x86.mid.done:
  %boolean.x86.mid.acc.coef = mul <8 x i32> %boolean.x86.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  br i1 %boolean.x86.mid.saved.prefix, label %boolean.x86.mid.merge, label %boolean.x86.reduce
boolean.x86.mid.merge:
  %boolean.x86.mid.merged.u = add <8 x i32> %boolean.x86.mid.saved.u, %boolean.x86.mid.acc.coef
  br label %boolean.x86.reduce
boolean.x86.reduce:
  ; H = S + sum(U): only S contains the seed, and U is already weighted.
  %boolean.x86.final.k = phi i64 [ %boolean.x86.k, %boolean.x86.vector.select ], [ %boolean.x86.mid.k, %boolean.x86.mid.done ], [ %boolean.x86.mid.k, %boolean.x86.mid.merge ]
  %boolean.x86.final.s = phi i32 [ %boolean.x86.s, %boolean.x86.vector.select ], [ %boolean.x86.mid.saved.s, %boolean.x86.mid.done ], [ %boolean.x86.mid.saved.s, %boolean.x86.mid.merge ]
  %boolean.x86.final.u = phi <8 x i32> [ %boolean.x86.u, %boolean.x86.vector.select ], [ %boolean.x86.mid.acc.coef, %boolean.x86.mid.done ], [ %boolean.x86.mid.merged.u, %boolean.x86.mid.merge ]
  %boolean.x86.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %boolean.x86.final.u)
  %boolean.x86.final.h = add i32 %boolean.x86.final.s, %boolean.x86.reduced
  br label %boolean.tail

boolean.mid.check:
  %boolean.mid.k = phi i64 [ %boolean.k.begin, %boolean.mid.arch ], [ %boolean.k, %boolean.w8.reduce ], [ %boolean.mid.k.next, %boolean.mid.legacy.next ]
  %boolean.mid.h = phi i32 [ %boolean.h.begin, %boolean.mid.arch ], [ %boolean.h.final, %boolean.w8.reduce ], [ %boolean.mid.h.next, %boolean.mid.legacy.next ]
  %boolean.mid.acc = phi <8 x i32> [ zeroinitializer, %boolean.mid.arch ], [ zeroinitializer, %boolean.w8.reduce ], [ %boolean.mid.acc.next, %boolean.mid.legacy.next ]
  %boolean.mid.end = add i64 %boolean.count, -7
  %boolean.mid.more = icmp slt i64 %boolean.mid.k, %boolean.mid.end
  br i1 %boolean.mid.more, label %boolean.mid.body, label %boolean.mid.done
boolean.mid.body:
  br label %boolean.mid.load
boolean.mid.load:
  %boolean.mid.load.k = phi i64 [ %boolean.mid.k, %boolean.mid.body ], [ %boolean.x86.mid.begin, %boolean.x86.mid.entry ], [ %boolean.x86.mid.k, %boolean.x86.mid.check ]
  %boolean.mid.load.h = phi i32 [ %boolean.mid.h, %boolean.mid.body ], [ poison, %boolean.x86.mid.entry ], [ poison, %boolean.x86.mid.check ]
  %boolean.mid.load.acc = phi <8 x i32> [ %boolean.mid.acc, %boolean.mid.body ], [ poison, %boolean.x86.mid.entry ], [ %boolean.x86.mid.acc, %boolean.x86.mid.check ]
  %boolean.mid.load.first = phi i1 [ false, %boolean.mid.body ], [ true, %boolean.x86.mid.entry ], [ false, %boolean.x86.mid.check ]
  %boolean.mid.load.s = phi i32 [ poison, %boolean.mid.body ], [ %boolean.x86.mid.s, %boolean.x86.mid.entry ], [ %boolean.x86.mid.saved.s, %boolean.x86.mid.check ]
  %boolean.mid.load.u = phi <8 x i32> [ poison, %boolean.mid.body ], [ %boolean.x86.mid.u, %boolean.x86.mid.entry ], [ %boolean.x86.mid.saved.u, %boolean.x86.mid.check ]
  %boolean.mid.load.prefix = phi i1 [ poison, %boolean.mid.body ], [ %boolean.x86.mid.prefix, %boolean.x86.mid.entry ], [ %boolean.x86.mid.saved.prefix, %boolean.x86.mid.check ]
  %boolean.mid.off = add i64 %boolean.start, %boolean.mid.load.k
  %boolean.mid.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.mid.off
  %boolean.mid.raw = load <8 x i8>, ptr addrspace(1) %boolean.mid.p, align 1
  %boolean.mid.wide = zext <8 x i8> %boolean.mid.raw to <8 x i32>
  br i1 %boolean.mid.load.first, label %boolean.x86.mid.peeled, label %boolean.mid.recur
boolean.mid.recur:
  %boolean.mid.acc.mul = mul <8 x i32> %boolean.mid.load.acc, <i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833>
  %boolean.mid.acc.next = add <8 x i32> %boolean.mid.acc.mul, %boolean.mid.wide
  %boolean.mid.k.next = add i64 %boolean.mid.load.k, 8
  br i1 %delayed.reduction, label %boolean.x86.mid.next, label %boolean.mid.legacy.next
boolean.mid.legacy.next:
  %boolean.mid.h.next = mul i32 %boolean.mid.load.h, 2487512833
  br label %boolean.mid.check

boolean.mid.done:
  %boolean.mid.acc.coef = mul <8 x i32> %boolean.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %boolean.mid.sum = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %boolean.mid.acc.coef)
  %boolean.mid.h.final = add i32 %boolean.mid.h, %boolean.mid.sum
  br label %boolean.tail
boolean.tail:
  %boolean.t = phi i64 [ %boolean.k.begin, %boolean.mid.select ], [ %boolean.mid.k, %boolean.mid.done ], [ %boolean.x86.final.k, %boolean.x86.reduce ], [ %boolean.w16.k, %boolean.x86.w16.reduce ], [ %boolean.t.next, %boolean.tail.body ]
  %boolean.t.h = phi i32 [ %boolean.h.begin, %boolean.mid.select ], [ %boolean.mid.h.final, %boolean.mid.done ], [ %boolean.x86.final.h, %boolean.x86.reduce ], [ %boolean.x86.w16.final, %boolean.x86.w16.reduce ], [ %boolean.t.h.next, %boolean.tail.body ]
  %boolean.pair.end = add i64 %boolean.count, -1
  %boolean.pair.more = icmp slt i64 %boolean.t, %boolean.pair.end
  br i1 %boolean.pair.more, label %boolean.tail.body, label %boolean.tail.last
boolean.tail.body:
  %boolean.pair0.off = add i64 %boolean.start, %boolean.t
  %boolean.pair0.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.pair0.off
  %boolean.pair0.e = load i8, ptr addrspace(1) %boolean.pair0.p, align 1
  %boolean.pair0.w = zext i8 %boolean.pair0.e to i32
  %boolean.pair1.index = add i64 %boolean.t, 1
  %boolean.pair1.off = add i64 %boolean.start, %boolean.pair1.index
  %boolean.pair1.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.pair1.off
  %boolean.pair1.e = load i8, ptr addrspace(1) %boolean.pair1.p, align 1
  %boolean.pair1.w = zext i8 %boolean.pair1.e to i32
  %boolean.pair.h = mul i32 %boolean.t.h, 961
  %boolean.pair.x = mul i32 %boolean.pair0.w, 31
  %boolean.pair.sum = add i32 %boolean.pair.h, %boolean.pair.x
  %boolean.t.h.next = add i32 %boolean.pair.sum, %boolean.pair1.w
  %boolean.t.next = add i64 %boolean.t, 2
  br label %boolean.tail
boolean.tail.last:
  %boolean.tail.more = icmp slt i64 %boolean.t, %boolean.count
  br i1 %boolean.tail.more, label %boolean.last.body, label %done
boolean.last.body:
  %boolean.last.off = add i64 %boolean.start, %boolean.t
  %boolean.last.p = getelementptr i8, ptr addrspace(1) %boolean.data, i64 %boolean.last.off
  %boolean.last.e = load i8, ptr addrspace(1) %boolean.last.p, align 1
  %boolean.last.w = zext i8 %boolean.last.e to i32
  %boolean.last.mul = mul i32 %boolean.t.h, 31
  %boolean.last.h = add i32 %boolean.last.mul, %boolean.last.w
  br label %done
char.entry:
  %char.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.char
  %char.data = getelementptr i8, ptr addrspace(1) %array, i32 %char.base
  %char.start = zext i32 %fromIndex to i64
  %char.count = sext i32 %length to i64
  ; Four independent chains cover 64 elements on AVX-512 and 32 on AVX2.
  %char.avx512 = load i1, ptr @VM_Version.hashcode_vector_512bit
  %char.ge64 = icmp sge i64 %char.count, 64
  %char.use.w16 = and i1 %char.avx512, %char.ge64
  br i1 %char.use.w16, label %char.w16.entry, label %char.w8.select
char.w8.select:
  %char.k.begin = phi i64 [ 0, %char.entry ], [ %char.w16.k, %char.w16.reduce ]
  %char.h.begin = phi i32 [ %initialValue, %char.entry ], [ %char.w16.h.final, %char.w16.reduce ]
  %char.remaining = sub i64 %char.count, %char.k.begin
  %char.ge32 = icmp sge i64 %char.remaining, 32
  br i1 %char.ge32, label %char.w8.check, label %char.mid.select
char.mid.select:
  ; Short inputs and grouped-loop remainders use one 8-lane accumulator
  ; before the scalar tail.
  %char.ge8 = icmp sge i64 %char.remaining, 8
  br i1 %char.ge8, label %char.mid.dispatch, label %char.tail
char.mid.dispatch:
  %char.is.short = icmp ult i64 %char.count, 16
  br i1 %char.is.short, label %char.short, label %char.mid.arch
char.short:
  ; Two narrow reads also cover buffers initialized by separate word stores.
  %char.short.p0 = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.start
  %char.short.i1 = add i64 %char.start, 4
  %char.short.p1 = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.short.i1
  %char.short.raw0 = load <4 x i16>, ptr addrspace(1) %char.short.p0, align 2
  %char.short.raw1 = load <4 x i16>, ptr addrspace(1) %char.short.p1, align 2
  %char.short.v0 = zext <4 x i16> %char.short.raw0 to <4 x i32>
  %char.short.v1 = zext <4 x i16> %char.short.raw1 to <4 x i32>
  %char.short.w0 = mul <4 x i32> %char.short.v0, <i32 1742810335, i32 887503681, i32 28629151, i32 923521>
  %char.short.w1 = mul <4 x i32> %char.short.v1, <i32 29791, i32 961, i32 31, i32 1>
  %char.short.sum = add <4 x i32> %char.short.w0, %char.short.w1
  %char.short.reduced = call i32 @llvm.vector.reduce.add.v4i32(<4 x i32> %char.short.sum)
  %char.short.seed = mul i32 %initialValue, 2487512833
  %char.short.hash = add i32 %char.short.seed, %char.short.reduced
  br label %char.tail
char.mid.arch:
  br i1 %delayed.reduction, label %char.x86.mid.entry, label %char.mid.check

char.w16.entry:
  br i1 %delayed.reduction, label %char.w16.load, label %char.w16.check
char.w16.first:
  ; The guarded first group initializes raw chains directly from its loads.
  %char.w16.first.h = mul i32 %initialValue, 1304393729
  br label %char.w16.check
char.w16.check:
  %char.w16.k = phi i64 [ 0, %char.w16.entry ], [ 64, %char.w16.first ], [ %char.w16.k.next, %char.w16.accumulate ]
  %char.w16.h = phi i32 [ %initialValue, %char.w16.entry ], [ %char.w16.first.h, %char.w16.first ], [ %char.w16.h.next, %char.w16.accumulate ]
  %char.w16.a0 = phi <16 x i32> [ zeroinitializer, %char.w16.entry ], [ %char.w16.b0.wide, %char.w16.first ], [ %char.w16.a0.next, %char.w16.accumulate ]
  %char.w16.a1 = phi <16 x i32> [ zeroinitializer, %char.w16.entry ], [ %char.w16.b1.wide, %char.w16.first ], [ %char.w16.a1.next, %char.w16.accumulate ]
  %char.w16.a2 = phi <16 x i32> [ zeroinitializer, %char.w16.entry ], [ %char.w16.b2.wide, %char.w16.first ], [ %char.w16.a2.next, %char.w16.accumulate ]
  %char.w16.a3 = phi <16 x i32> [ zeroinitializer, %char.w16.entry ], [ %char.w16.b3.wide, %char.w16.first ], [ %char.w16.a3.next, %char.w16.accumulate ]
  %char.w16.end = add i64 %char.count, -63
  %char.w16.more = icmp slt i64 %char.w16.k, %char.w16.end
  br i1 %char.w16.more, label %char.w16.body, label %char.w16.done
char.w16.body:
  br label %char.w16.load
char.w16.load:
  %char.w16.load.k = phi i64 [ 0, %char.w16.entry ], [ %char.w16.k, %char.w16.body ]
  %char.w16.load.h = phi i32 [ poison, %char.w16.entry ], [ %char.w16.h, %char.w16.body ]
  %char.w16.load.first = phi i1 [ true, %char.w16.entry ], [ false, %char.w16.body ]
  %char.w16.load.a0 = phi <16 x i32> [ poison, %char.w16.entry ], [ %char.w16.a0, %char.w16.body ]
  %char.w16.load.a1 = phi <16 x i32> [ poison, %char.w16.entry ], [ %char.w16.a1, %char.w16.body ]
  %char.w16.load.a2 = phi <16 x i32> [ poison, %char.w16.entry ], [ %char.w16.a2, %char.w16.body ]
  %char.w16.load.a3 = phi <16 x i32> [ poison, %char.w16.entry ], [ %char.w16.a3, %char.w16.body ]
  %char.w16.b0.off = add i64 %char.start, %char.w16.load.k
  %char.w16.b0.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.w16.b0.off
  %char.w16.b0.raw = load <16 x i16>, ptr addrspace(1) %char.w16.b0.p, align 2
  %char.w16.b0.wide = zext <16 x i16> %char.w16.b0.raw to <16 x i32>
  %char.w16.b1.pre = add i64 %char.start, %char.w16.load.k
  %char.w16.b1.off = add i64 %char.w16.b1.pre, 16
  %char.w16.b1.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.w16.b1.off
  %char.w16.b1.raw = load <16 x i16>, ptr addrspace(1) %char.w16.b1.p, align 2
  %char.w16.b1.wide = zext <16 x i16> %char.w16.b1.raw to <16 x i32>
  %char.w16.b2.pre = add i64 %char.start, %char.w16.load.k
  %char.w16.b2.off = add i64 %char.w16.b2.pre, 32
  %char.w16.b2.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.w16.b2.off
  %char.w16.b2.raw = load <16 x i16>, ptr addrspace(1) %char.w16.b2.p, align 2
  %char.w16.b2.wide = zext <16 x i16> %char.w16.b2.raw to <16 x i32>
  %char.w16.b3.pre = add i64 %char.start, %char.w16.load.k
  %char.w16.b3.off = add i64 %char.w16.b3.pre, 48
  %char.w16.b3.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.w16.b3.off
  %char.w16.b3.raw = load <16 x i16>, ptr addrspace(1) %char.w16.b3.p, align 2
  %char.w16.b3.wide = zext <16 x i16> %char.w16.b3.raw to <16 x i32>
  br i1 %char.w16.load.first, label %char.w16.first, label %char.w16.accumulate
char.w16.accumulate:
  %char.w16.a0.mul = mul <16 x i32> %char.w16.load.a0, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %char.w16.a0.next = add <16 x i32> %char.w16.a0.mul, %char.w16.b0.wide
  %char.w16.a1.mul = mul <16 x i32> %char.w16.load.a1, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %char.w16.a1.next = add <16 x i32> %char.w16.a1.mul, %char.w16.b1.wide
  %char.w16.a2.mul = mul <16 x i32> %char.w16.load.a2, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %char.w16.a2.next = add <16 x i32> %char.w16.a2.mul, %char.w16.b2.wide
  %char.w16.a3.mul = mul <16 x i32> %char.w16.load.a3, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %char.w16.a3.next = add <16 x i32> %char.w16.a3.mul, %char.w16.b3.wide
  %char.w16.h.next = mul i32 %char.w16.load.h, 1304393729
  %char.w16.k.next = add i64 %char.w16.load.k, 64
  br label %char.w16.check
char.w16.done:
  %char.w16.a0.coef = mul <16 x i32> %char.w16.a0, <i32 2120287199, i32 4086268993, i32 2487119775, i32 3128270977, i32 100911967, i32 280349889, i32 2364348191, i32 630458625, i32 20337375, i32 693392705, i32 438009503, i32 2369433985, i32 769170015, i32 1133190593, i32 4054427167, i32 4287207937>
  %char.w16.a1.coef = mul <16 x i32> %char.w16.a1, <i32 969581023, i32 1970939457, i32 3111619999, i32 2594226817, i32 3270273375, i32 3846270657, i32 124073247, i32 2359307009, i32 1461579999, i32 3372283713, i32 1632803999, i32 329765761, i32 1950300255, i32 1725480897, i32 1025491999, i32 2111290369>
  %char.w16.a2.coef = mul <16 x i32> %char.w16.a2, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953, i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %char.w16.a3.coef = mul <16 x i32> %char.w16.a3, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833, i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %char.w16.sum01 = add <16 x i32> %char.w16.a0.coef, %char.w16.a1.coef
  %char.w16.sum23 = add <16 x i32> %char.w16.a2.coef, %char.w16.a3.coef
  %char.w16.sum = add <16 x i32> %char.w16.sum01, %char.w16.sum23
  br i1 %delayed.reduction, label %char.x86.w16.select, label %char.w16.reduce
char.w16.reduce:
  %char.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %char.w16.sum)
  %char.w16.h.final = add i32 %char.w16.h, %char.w16.reduced
  br label %char.w8.select
char.x86.w16.select:
  %char.x86.w16.remaining = sub i64 %char.count, %char.w16.k
  %char.x86.w16.ge8 = icmp sge i64 %char.x86.w16.remaining, 8
  br i1 %char.x86.w16.ge8, label %char.x86.w16.fold, label %char.x86.w16.reduce
char.x86.w16.reduce:
  %char.x86.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %char.w16.sum)
  %char.x86.w16.final = add i32 %char.w16.h, %char.x86.w16.reduced
  br label %char.tail
char.x86.w16.fold:
  ; These lanes already include their position weights. Folding preserves their sum.
  %char.x86.w16.lo = shufflevector <16 x i32> %char.w16.sum, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %char.x86.w16.hi = shufflevector <16 x i32> %char.w16.sum, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %char.x86.w16.u = add <8 x i32> %char.x86.w16.lo, %char.x86.w16.hi
  %char.x86.w16.ge32 = icmp sge i64 %char.x86.w16.remaining, 32
  br i1 %char.x86.w16.ge32, label %char.w8.load, label %char.x86.vector.select

char.w8.check:
  %char.k = phi i64 [ %char.k.begin, %char.w8.select ], [ %char.k.next, %char.w8.accumulate ]
  %char.h = phi i32 [ %char.h.begin, %char.w8.select ], [ %char.h.next, %char.w8.accumulate ]
  %char.a0 = phi <8 x i32> [ zeroinitializer, %char.w8.select ], [ %char.a0.next, %char.w8.accumulate ]
  %char.a1 = phi <8 x i32> [ zeroinitializer, %char.w8.select ], [ %char.a1.next, %char.w8.accumulate ]
  %char.a2 = phi <8 x i32> [ zeroinitializer, %char.w8.select ], [ %char.a2.next, %char.w8.accumulate ]
  %char.a3 = phi <8 x i32> [ zeroinitializer, %char.w8.select ], [ %char.a3.next, %char.w8.accumulate ]
  %char.end = add i64 %char.count, -31
  %char.more = icmp slt i64 %char.k, %char.end
  br i1 %char.more, label %char.w8.body, label %char.w8.done
char.w8.body:
  br label %char.w8.load
char.w8.load:
  %char.load.k = phi i64 [ %char.k, %char.w8.body ], [ %char.w16.k, %char.x86.w16.fold ]
  %char.load.h = phi i32 [ %char.h, %char.w8.body ], [ %char.w16.h, %char.x86.w16.fold ]
  %char.load.u = phi <8 x i32> [ zeroinitializer, %char.w8.body ], [ %char.x86.w16.u, %char.x86.w16.fold ]
  %char.load.r32 = phi i1 [ false, %char.w8.body ], [ true, %char.x86.w16.fold ]
  %char.load.a0 = phi <8 x i32> [ %char.a0, %char.w8.body ], [ poison, %char.x86.w16.fold ]
  %char.load.a1 = phi <8 x i32> [ %char.a1, %char.w8.body ], [ poison, %char.x86.w16.fold ]
  %char.load.a2 = phi <8 x i32> [ %char.a2, %char.w8.body ], [ poison, %char.x86.w16.fold ]
  %char.load.a3 = phi <8 x i32> [ %char.a3, %char.w8.body ], [ poison, %char.x86.w16.fold ]
  %char.kbase = add i64 %char.start, %char.load.k
  %char.b0.off = add i64 %char.kbase, 0
  %char.b0.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.b0.off
  %char.b0.raw = load <8 x i16>, ptr addrspace(1) %char.b0.p, align 2
  %char.b0.wide = zext <8 x i16> %char.b0.raw to <8 x i32>
  %char.b1.off = add i64 %char.kbase, 8
  %char.b1.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.b1.off
  %char.b1.raw = load <8 x i16>, ptr addrspace(1) %char.b1.p, align 2
  %char.b1.wide = zext <8 x i16> %char.b1.raw to <8 x i32>
  %char.b2.off = add i64 %char.kbase, 16
  %char.b2.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.b2.off
  %char.b2.raw = load <8 x i16>, ptr addrspace(1) %char.b2.p, align 2
  %char.b2.wide = zext <8 x i16> %char.b2.raw to <8 x i32>
  %char.b3.off = add i64 %char.kbase, 24
  %char.b3.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.b3.off
  %char.b3.raw = load <8 x i16>, ptr addrspace(1) %char.b3.p, align 2
  %char.b3.wide = zext <8 x i16> %char.b3.raw to <8 x i32>
  br i1 %char.load.r32, label %char.x86.r32.dot, label %char.w8.accumulate
char.w8.accumulate:
  %char.a0.mul = mul <8 x i32> %char.load.a0, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %char.a0.next = add <8 x i32> %char.a0.mul, %char.b0.wide
  %char.a1.mul = mul <8 x i32> %char.load.a1, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %char.a1.next = add <8 x i32> %char.a1.mul, %char.b1.wide
  %char.a2.mul = mul <8 x i32> %char.load.a2, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %char.a2.next = add <8 x i32> %char.a2.mul, %char.b2.wide
  %char.a3.mul = mul <8 x i32> %char.load.a3, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %char.a3.next = add <8 x i32> %char.a3.mul, %char.b3.wide
  %char.h.next = mul i32 %char.load.h, 2111290369
  %char.k.next = add i64 %char.load.k, 32
  br label %char.w8.check
char.w8.done:
  %char.a0.coef = mul <8 x i32> %char.a0, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %char.a1.coef = mul <8 x i32> %char.a1, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %char.a2.coef = mul <8 x i32> %char.a2, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %char.a3.coef = mul <8 x i32> %char.a3, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %char.sum01 = add <8 x i32> %char.a0.coef, %char.a1.coef
  %char.sum23 = add <8 x i32> %char.a2.coef, %char.a3.coef
  %char.sum = add <8 x i32> %char.sum01, %char.sum23
  br i1 %delayed.reduction, label %char.x86.vector.select, label %char.w8.reduce
char.w8.reduce:
  %char.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %char.sum)
  %char.h.final = add i32 %char.h, %char.reduced
  br label %char.mid.check
char.x86.r32.dot:
  ; At most one 32-element block remains after the wide main loop.
  %char.x86.r32.a0.coef = mul <8 x i32> %char.b0.wide, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %char.x86.r32.a1.coef = mul <8 x i32> %char.b1.wide, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %char.x86.r32.a2.coef = mul <8 x i32> %char.b2.wide, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %char.x86.r32.a3.coef = mul <8 x i32> %char.b3.wide, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %char.x86.r32.sum01 = add <8 x i32> %char.x86.r32.a0.coef, %char.x86.r32.a1.coef
  %char.x86.r32.sum23 = add <8 x i32> %char.x86.r32.a2.coef, %char.x86.r32.a3.coef
  %char.x86.r32.sum = add <8 x i32> %char.x86.r32.sum01, %char.x86.r32.sum23
  %char.x86.r32.scaled = mul <8 x i32> %char.load.u, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %char.x86.r32.u = add <8 x i32> %char.x86.r32.scaled, %char.x86.r32.sum
  %char.x86.r32.s = mul i32 %char.load.h, 2111290369
  %char.x86.r32.k = add i64 %char.load.k, 32
  br label %char.x86.vector.select
char.x86.vector.select:
  %char.x86.k = phi i64 [ %char.k, %char.w8.done ], [ %char.w16.k, %char.x86.w16.fold ], [ %char.x86.r32.k, %char.x86.r32.dot ]
  %char.x86.s = phi i32 [ %char.h, %char.w8.done ], [ %char.w16.h, %char.x86.w16.fold ], [ %char.x86.r32.s, %char.x86.r32.dot ]
  %char.x86.u = phi <8 x i32> [ %char.sum, %char.w8.done ], [ %char.x86.w16.u, %char.x86.w16.fold ], [ %char.x86.r32.u, %char.x86.r32.dot ]
  %char.x86.remaining = sub i64 %char.count, %char.x86.k
  %char.x86.ge8 = icmp sge i64 %char.x86.remaining, 8
  br i1 %char.x86.ge8, label %char.x86.mid.scale, label %char.x86.reduce
char.x86.mid.scale:
  ; Scale the weighted prefix independently of the raw suffix recurrence.
  %char.x86.mid.items = and i64 %char.x86.remaining, -8
  %char.x86.mid.is8 = icmp eq i64 %char.x86.mid.items, 8
  %char.x86.mid.is16 = icmp eq i64 %char.x86.mid.items, 16
  %char.x86.mid.p16or24 = select i1 %char.x86.mid.is16, i32 1353309697, i32 2217757953
  %char.x86.mid.power = select i1 %char.x86.mid.is8, i32 2487512833, i32 %char.x86.mid.p16or24
  %char.x86.mid.power.lane = insertelement <8 x i32> poison, i32 %char.x86.mid.power, i32 0
  %char.x86.mid.power.vector = shufflevector <8 x i32> %char.x86.mid.power.lane, <8 x i32> poison, <8 x i32> zeroinitializer
  %char.x86.mid.scaled.u = mul <8 x i32> %char.x86.u, %char.x86.mid.power.vector
  br label %char.x86.mid.entry
char.x86.mid.entry:
  %char.x86.mid.begin = phi i64 [ %char.k.begin, %char.mid.arch ], [ %char.x86.k, %char.x86.mid.scale ]
  %char.x86.mid.s = phi i32 [ %char.h.begin, %char.mid.arch ], [ %char.x86.s, %char.x86.mid.scale ]
  %char.x86.mid.u = phi <8 x i32> [ zeroinitializer, %char.mid.arch ], [ %char.x86.mid.scaled.u, %char.x86.mid.scale ]
  %char.x86.mid.prefix = phi i1 [ false, %char.mid.arch ], [ true, %char.x86.mid.scale ]
  ; The first guarded load initializes the raw suffix without a zero multiply.
  br label %char.mid.load
char.x86.mid.peeled:
  %char.x86.mid.first.next = add i64 %char.mid.load.k, 8
  %char.x86.mid.first.s = mul i32 %char.mid.load.s, 2487512833
  br label %char.x86.mid.check
char.x86.mid.check:
  %char.x86.mid.k = phi i64 [ %char.x86.mid.first.next, %char.x86.mid.peeled ], [ %char.mid.k.next, %char.x86.mid.next ]
  %char.x86.mid.acc = phi <8 x i32> [ %char.mid.wide, %char.x86.mid.peeled ], [ %char.mid.acc.next, %char.x86.mid.next ]
  %char.x86.mid.saved.s = phi i32 [ %char.x86.mid.first.s, %char.x86.mid.peeled ], [ %char.x86.mid.next.s, %char.x86.mid.next ]
  %char.x86.mid.saved.u = phi <8 x i32> [ %char.mid.load.u, %char.x86.mid.peeled ], [ %char.mid.load.u, %char.x86.mid.next ]
  %char.x86.mid.saved.prefix = phi i1 [ %char.mid.load.prefix, %char.x86.mid.peeled ], [ %char.mid.load.prefix, %char.x86.mid.next ]
  %char.x86.mid.end = add i64 %char.count, -7
  %char.x86.mid.more = icmp slt i64 %char.x86.mid.k, %char.x86.mid.end
  br i1 %char.x86.mid.more, label %char.mid.load, label %char.x86.mid.done
char.x86.mid.next:
  %char.x86.mid.next.s = mul i32 %char.mid.load.s, 2487512833
  br label %char.x86.mid.check
char.x86.mid.done:
  %char.x86.mid.acc.coef = mul <8 x i32> %char.x86.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  br i1 %char.x86.mid.saved.prefix, label %char.x86.mid.merge, label %char.x86.reduce
char.x86.mid.merge:
  %char.x86.mid.merged.u = add <8 x i32> %char.x86.mid.saved.u, %char.x86.mid.acc.coef
  br label %char.x86.reduce
char.x86.reduce:
  ; H = S + sum(U): only S contains the seed, and U is already weighted.
  %char.x86.final.k = phi i64 [ %char.x86.k, %char.x86.vector.select ], [ %char.x86.mid.k, %char.x86.mid.done ], [ %char.x86.mid.k, %char.x86.mid.merge ]
  %char.x86.final.s = phi i32 [ %char.x86.s, %char.x86.vector.select ], [ %char.x86.mid.saved.s, %char.x86.mid.done ], [ %char.x86.mid.saved.s, %char.x86.mid.merge ]
  %char.x86.final.u = phi <8 x i32> [ %char.x86.u, %char.x86.vector.select ], [ %char.x86.mid.acc.coef, %char.x86.mid.done ], [ %char.x86.mid.merged.u, %char.x86.mid.merge ]
  %char.x86.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %char.x86.final.u)
  %char.x86.final.h = add i32 %char.x86.final.s, %char.x86.reduced
  br label %char.tail

char.mid.check:
  %char.mid.k = phi i64 [ %char.k.begin, %char.mid.arch ], [ %char.k, %char.w8.reduce ], [ %char.mid.k.next, %char.mid.legacy.next ]
  %char.mid.h = phi i32 [ %char.h.begin, %char.mid.arch ], [ %char.h.final, %char.w8.reduce ], [ %char.mid.h.next, %char.mid.legacy.next ]
  %char.mid.acc = phi <8 x i32> [ zeroinitializer, %char.mid.arch ], [ zeroinitializer, %char.w8.reduce ], [ %char.mid.acc.next, %char.mid.legacy.next ]
  %char.mid.end = add i64 %char.count, -7
  %char.mid.more = icmp slt i64 %char.mid.k, %char.mid.end
  br i1 %char.mid.more, label %char.mid.body, label %char.mid.done
char.mid.body:
  br label %char.mid.load
char.mid.load:
  %char.mid.load.k = phi i64 [ %char.mid.k, %char.mid.body ], [ %char.x86.mid.begin, %char.x86.mid.entry ], [ %char.x86.mid.k, %char.x86.mid.check ]
  %char.mid.load.h = phi i32 [ %char.mid.h, %char.mid.body ], [ poison, %char.x86.mid.entry ], [ poison, %char.x86.mid.check ]
  %char.mid.load.acc = phi <8 x i32> [ %char.mid.acc, %char.mid.body ], [ poison, %char.x86.mid.entry ], [ %char.x86.mid.acc, %char.x86.mid.check ]
  %char.mid.load.first = phi i1 [ false, %char.mid.body ], [ true, %char.x86.mid.entry ], [ false, %char.x86.mid.check ]
  %char.mid.load.s = phi i32 [ poison, %char.mid.body ], [ %char.x86.mid.s, %char.x86.mid.entry ], [ %char.x86.mid.saved.s, %char.x86.mid.check ]
  %char.mid.load.u = phi <8 x i32> [ poison, %char.mid.body ], [ %char.x86.mid.u, %char.x86.mid.entry ], [ %char.x86.mid.saved.u, %char.x86.mid.check ]
  %char.mid.load.prefix = phi i1 [ poison, %char.mid.body ], [ %char.x86.mid.prefix, %char.x86.mid.entry ], [ %char.x86.mid.saved.prefix, %char.x86.mid.check ]
  %char.mid.off = add i64 %char.start, %char.mid.load.k
  %char.mid.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.mid.off
  %char.mid.raw = load <8 x i16>, ptr addrspace(1) %char.mid.p, align 2
  %char.mid.wide = zext <8 x i16> %char.mid.raw to <8 x i32>
  br i1 %char.mid.load.first, label %char.x86.mid.peeled, label %char.mid.recur
char.mid.recur:
  %char.mid.acc.mul = mul <8 x i32> %char.mid.load.acc, <i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833>
  %char.mid.acc.next = add <8 x i32> %char.mid.acc.mul, %char.mid.wide
  %char.mid.k.next = add i64 %char.mid.load.k, 8
  br i1 %delayed.reduction, label %char.x86.mid.next, label %char.mid.legacy.next
char.mid.legacy.next:
  %char.mid.h.next = mul i32 %char.mid.load.h, 2487512833
  br label %char.mid.check

char.mid.done:
  %char.mid.acc.coef = mul <8 x i32> %char.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %char.mid.sum = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %char.mid.acc.coef)
  %char.mid.h.final = add i32 %char.mid.h, %char.mid.sum
  br label %char.tail
char.tail:
  %char.t = phi i64 [ 8, %char.short ], [ %char.k.begin, %char.mid.select ], [ %char.mid.k, %char.mid.done ], [ %char.x86.final.k, %char.x86.reduce ], [ %char.w16.k, %char.x86.w16.reduce ], [ %char.t.next, %char.tail.body ]
  %char.t.h = phi i32 [ %char.short.hash, %char.short ], [ %char.h.begin, %char.mid.select ], [ %char.mid.h.final, %char.mid.done ], [ %char.x86.final.h, %char.x86.reduce ], [ %char.x86.w16.final, %char.x86.w16.reduce ], [ %char.t.h.next, %char.tail.body ]
  %char.pair.end = add i64 %char.count, -1
  %char.pair.more = icmp slt i64 %char.t, %char.pair.end
  br i1 %char.pair.more, label %char.tail.body, label %char.tail.last
char.tail.body:
  %char.pair0.off = add i64 %char.start, %char.t
  %char.pair0.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.pair0.off
  %char.pair0.e = load i16, ptr addrspace(1) %char.pair0.p, align 2
  %char.pair0.w = zext i16 %char.pair0.e to i32
  %char.pair1.index = add i64 %char.t, 1
  %char.pair1.off = add i64 %char.start, %char.pair1.index
  %char.pair1.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.pair1.off
  %char.pair1.e = load i16, ptr addrspace(1) %char.pair1.p, align 2
  %char.pair1.w = zext i16 %char.pair1.e to i32
  %char.pair.h = mul i32 %char.t.h, 961
  %char.pair.x = mul i32 %char.pair0.w, 31
  %char.pair.sum = add i32 %char.pair.h, %char.pair.x
  %char.t.h.next = add i32 %char.pair.sum, %char.pair1.w
  %char.t.next = add i64 %char.t, 2
  br label %char.tail
char.tail.last:
  %char.tail.more = icmp slt i64 %char.t, %char.count
  br i1 %char.tail.more, label %char.last.body, label %done
char.last.body:
  %char.last.off = add i64 %char.start, %char.t
  %char.last.p = getelementptr i16, ptr addrspace(1) %char.data, i64 %char.last.off
  %char.last.e = load i16, ptr addrspace(1) %char.last.p, align 2
  %char.last.w = zext i16 %char.last.e to i32
  %char.last.mul = mul i32 %char.t.h, 31
  %char.last.h = add i32 %char.last.mul, %char.last.w
  br label %done
byte.entry:
  %byte.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.byte
  %byte.data = getelementptr i8, ptr addrspace(1) %array, i32 %byte.base
  %byte.start = zext i32 %fromIndex to i64
  %byte.count = sext i32 %length to i64
  ; Four independent chains cover 64 elements on AVX-512 and 32 on AVX2.
  %byte.avx512 = load i1, ptr @VM_Version.hashcode_vector_512bit
  %byte.ge64 = icmp sge i64 %byte.count, 64
  %byte.use.w16 = and i1 %byte.avx512, %byte.ge64
  br i1 %byte.use.w16, label %byte.w16.entry, label %byte.w8.select
byte.w8.select:
  %byte.k.begin = phi i64 [ 0, %byte.entry ], [ %byte.w16.k, %byte.w16.reduce ]
  %byte.h.begin = phi i32 [ %initialValue, %byte.entry ], [ %byte.w16.h.final, %byte.w16.reduce ]
  %byte.remaining = sub i64 %byte.count, %byte.k.begin
  %byte.ge32 = icmp sge i64 %byte.remaining, 32
  br i1 %byte.ge32, label %byte.w8.check, label %byte.mid.select
byte.mid.select:
  ; Short inputs and grouped-loop remainders use one 8-lane accumulator
  ; before the scalar tail.
  %byte.ge8 = icmp sge i64 %byte.remaining, 8
  br i1 %byte.ge8, label %byte.mid.arch, label %byte.tail
byte.mid.arch:
  br i1 %delayed.reduction, label %byte.x86.mid.entry, label %byte.mid.check

byte.w16.entry:
  br i1 %delayed.reduction, label %byte.w16.load, label %byte.w16.check
byte.w16.first:
  ; The guarded first group initializes raw chains directly from its loads.
  %byte.w16.first.h = mul i32 %initialValue, 1304393729
  br label %byte.w16.check
byte.w16.check:
  %byte.w16.k = phi i64 [ 0, %byte.w16.entry ], [ 64, %byte.w16.first ], [ %byte.w16.k.next, %byte.w16.accumulate ]
  %byte.w16.h = phi i32 [ %initialValue, %byte.w16.entry ], [ %byte.w16.first.h, %byte.w16.first ], [ %byte.w16.h.next, %byte.w16.accumulate ]
  %byte.w16.a0 = phi <16 x i32> [ zeroinitializer, %byte.w16.entry ], [ %byte.w16.b0.wide, %byte.w16.first ], [ %byte.w16.a0.next, %byte.w16.accumulate ]
  %byte.w16.a1 = phi <16 x i32> [ zeroinitializer, %byte.w16.entry ], [ %byte.w16.b1.wide, %byte.w16.first ], [ %byte.w16.a1.next, %byte.w16.accumulate ]
  %byte.w16.a2 = phi <16 x i32> [ zeroinitializer, %byte.w16.entry ], [ %byte.w16.b2.wide, %byte.w16.first ], [ %byte.w16.a2.next, %byte.w16.accumulate ]
  %byte.w16.a3 = phi <16 x i32> [ zeroinitializer, %byte.w16.entry ], [ %byte.w16.b3.wide, %byte.w16.first ], [ %byte.w16.a3.next, %byte.w16.accumulate ]
  %byte.w16.end = add i64 %byte.count, -63
  %byte.w16.more = icmp slt i64 %byte.w16.k, %byte.w16.end
  br i1 %byte.w16.more, label %byte.w16.body, label %byte.w16.done
byte.w16.body:
  br label %byte.w16.load
byte.w16.load:
  %byte.w16.load.k = phi i64 [ 0, %byte.w16.entry ], [ %byte.w16.k, %byte.w16.body ]
  %byte.w16.load.h = phi i32 [ poison, %byte.w16.entry ], [ %byte.w16.h, %byte.w16.body ]
  %byte.w16.load.first = phi i1 [ true, %byte.w16.entry ], [ false, %byte.w16.body ]
  %byte.w16.load.a0 = phi <16 x i32> [ poison, %byte.w16.entry ], [ %byte.w16.a0, %byte.w16.body ]
  %byte.w16.load.a1 = phi <16 x i32> [ poison, %byte.w16.entry ], [ %byte.w16.a1, %byte.w16.body ]
  %byte.w16.load.a2 = phi <16 x i32> [ poison, %byte.w16.entry ], [ %byte.w16.a2, %byte.w16.body ]
  %byte.w16.load.a3 = phi <16 x i32> [ poison, %byte.w16.entry ], [ %byte.w16.a3, %byte.w16.body ]
  %byte.w16.b0.off = add i64 %byte.start, %byte.w16.load.k
  %byte.w16.b0.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.w16.b0.off
  %byte.w16.b0.raw = load <16 x i8>, ptr addrspace(1) %byte.w16.b0.p, align 1
  %byte.w16.b0.wide = sext <16 x i8> %byte.w16.b0.raw to <16 x i32>
  %byte.w16.b1.pre = add i64 %byte.start, %byte.w16.load.k
  %byte.w16.b1.off = add i64 %byte.w16.b1.pre, 16
  %byte.w16.b1.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.w16.b1.off
  %byte.w16.b1.raw = load <16 x i8>, ptr addrspace(1) %byte.w16.b1.p, align 1
  %byte.w16.b1.wide = sext <16 x i8> %byte.w16.b1.raw to <16 x i32>
  %byte.w16.b2.pre = add i64 %byte.start, %byte.w16.load.k
  %byte.w16.b2.off = add i64 %byte.w16.b2.pre, 32
  %byte.w16.b2.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.w16.b2.off
  %byte.w16.b2.raw = load <16 x i8>, ptr addrspace(1) %byte.w16.b2.p, align 1
  %byte.w16.b2.wide = sext <16 x i8> %byte.w16.b2.raw to <16 x i32>
  %byte.w16.b3.pre = add i64 %byte.start, %byte.w16.load.k
  %byte.w16.b3.off = add i64 %byte.w16.b3.pre, 48
  %byte.w16.b3.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.w16.b3.off
  %byte.w16.b3.raw = load <16 x i8>, ptr addrspace(1) %byte.w16.b3.p, align 1
  %byte.w16.b3.wide = sext <16 x i8> %byte.w16.b3.raw to <16 x i32>
  br i1 %byte.w16.load.first, label %byte.w16.first, label %byte.w16.accumulate
byte.w16.accumulate:
  %byte.w16.a0.mul = mul <16 x i32> %byte.w16.load.a0, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %byte.w16.a0.next = add <16 x i32> %byte.w16.a0.mul, %byte.w16.b0.wide
  %byte.w16.a1.mul = mul <16 x i32> %byte.w16.load.a1, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %byte.w16.a1.next = add <16 x i32> %byte.w16.a1.mul, %byte.w16.b1.wide
  %byte.w16.a2.mul = mul <16 x i32> %byte.w16.load.a2, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %byte.w16.a2.next = add <16 x i32> %byte.w16.a2.mul, %byte.w16.b2.wide
  %byte.w16.a3.mul = mul <16 x i32> %byte.w16.load.a3, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %byte.w16.a3.next = add <16 x i32> %byte.w16.a3.mul, %byte.w16.b3.wide
  %byte.w16.h.next = mul i32 %byte.w16.load.h, 1304393729
  %byte.w16.k.next = add i64 %byte.w16.load.k, 64
  br label %byte.w16.check
byte.w16.done:
  %byte.w16.a0.coef = mul <16 x i32> %byte.w16.a0, <i32 2120287199, i32 4086268993, i32 2487119775, i32 3128270977, i32 100911967, i32 280349889, i32 2364348191, i32 630458625, i32 20337375, i32 693392705, i32 438009503, i32 2369433985, i32 769170015, i32 1133190593, i32 4054427167, i32 4287207937>
  %byte.w16.a1.coef = mul <16 x i32> %byte.w16.a1, <i32 969581023, i32 1970939457, i32 3111619999, i32 2594226817, i32 3270273375, i32 3846270657, i32 124073247, i32 2359307009, i32 1461579999, i32 3372283713, i32 1632803999, i32 329765761, i32 1950300255, i32 1725480897, i32 1025491999, i32 2111290369>
  %byte.w16.a2.coef = mul <16 x i32> %byte.w16.a2, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953, i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %byte.w16.a3.coef = mul <16 x i32> %byte.w16.a3, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833, i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %byte.w16.sum01 = add <16 x i32> %byte.w16.a0.coef, %byte.w16.a1.coef
  %byte.w16.sum23 = add <16 x i32> %byte.w16.a2.coef, %byte.w16.a3.coef
  %byte.w16.sum = add <16 x i32> %byte.w16.sum01, %byte.w16.sum23
  br i1 %delayed.reduction, label %byte.x86.w16.select, label %byte.w16.reduce
byte.w16.reduce:
  %byte.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %byte.w16.sum)
  %byte.w16.h.final = add i32 %byte.w16.h, %byte.w16.reduced
  br label %byte.w8.select
byte.x86.w16.select:
  %byte.x86.w16.remaining = sub i64 %byte.count, %byte.w16.k
  %byte.x86.w16.ge8 = icmp sge i64 %byte.x86.w16.remaining, 8
  br i1 %byte.x86.w16.ge8, label %byte.x86.w16.fold, label %byte.x86.w16.reduce
byte.x86.w16.reduce:
  %byte.x86.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %byte.w16.sum)
  %byte.x86.w16.final = add i32 %byte.w16.h, %byte.x86.w16.reduced
  br label %byte.tail
byte.x86.w16.fold:
  ; These lanes already include their position weights. Folding preserves their sum.
  %byte.x86.w16.lo = shufflevector <16 x i32> %byte.w16.sum, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %byte.x86.w16.hi = shufflevector <16 x i32> %byte.w16.sum, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %byte.x86.w16.u = add <8 x i32> %byte.x86.w16.lo, %byte.x86.w16.hi
  %byte.x86.w16.ge32 = icmp sge i64 %byte.x86.w16.remaining, 32
  br i1 %byte.x86.w16.ge32, label %byte.w8.load, label %byte.x86.vector.select

byte.w8.check:
  %byte.k = phi i64 [ %byte.k.begin, %byte.w8.select ], [ %byte.k.next, %byte.w8.accumulate ]
  %byte.h = phi i32 [ %byte.h.begin, %byte.w8.select ], [ %byte.h.next, %byte.w8.accumulate ]
  %byte.a0 = phi <8 x i32> [ zeroinitializer, %byte.w8.select ], [ %byte.a0.next, %byte.w8.accumulate ]
  %byte.a1 = phi <8 x i32> [ zeroinitializer, %byte.w8.select ], [ %byte.a1.next, %byte.w8.accumulate ]
  %byte.a2 = phi <8 x i32> [ zeroinitializer, %byte.w8.select ], [ %byte.a2.next, %byte.w8.accumulate ]
  %byte.a3 = phi <8 x i32> [ zeroinitializer, %byte.w8.select ], [ %byte.a3.next, %byte.w8.accumulate ]
  %byte.end = add i64 %byte.count, -31
  %byte.more = icmp slt i64 %byte.k, %byte.end
  br i1 %byte.more, label %byte.w8.body, label %byte.w8.done
byte.w8.body:
  br label %byte.w8.load
byte.w8.load:
  %byte.load.k = phi i64 [ %byte.k, %byte.w8.body ], [ %byte.w16.k, %byte.x86.w16.fold ]
  %byte.load.h = phi i32 [ %byte.h, %byte.w8.body ], [ %byte.w16.h, %byte.x86.w16.fold ]
  %byte.load.u = phi <8 x i32> [ zeroinitializer, %byte.w8.body ], [ %byte.x86.w16.u, %byte.x86.w16.fold ]
  %byte.load.r32 = phi i1 [ false, %byte.w8.body ], [ true, %byte.x86.w16.fold ]
  %byte.load.a0 = phi <8 x i32> [ %byte.a0, %byte.w8.body ], [ poison, %byte.x86.w16.fold ]
  %byte.load.a1 = phi <8 x i32> [ %byte.a1, %byte.w8.body ], [ poison, %byte.x86.w16.fold ]
  %byte.load.a2 = phi <8 x i32> [ %byte.a2, %byte.w8.body ], [ poison, %byte.x86.w16.fold ]
  %byte.load.a3 = phi <8 x i32> [ %byte.a3, %byte.w8.body ], [ poison, %byte.x86.w16.fold ]
  %byte.kbase = add i64 %byte.start, %byte.load.k
  %byte.b0.off = add i64 %byte.kbase, 0
  %byte.b0.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.b0.off
  %byte.b0.raw = load <8 x i8>, ptr addrspace(1) %byte.b0.p, align 1
  %byte.b0.wide = sext <8 x i8> %byte.b0.raw to <8 x i32>
  %byte.b1.off = add i64 %byte.kbase, 8
  %byte.b1.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.b1.off
  %byte.b1.raw = load <8 x i8>, ptr addrspace(1) %byte.b1.p, align 1
  %byte.b1.wide = sext <8 x i8> %byte.b1.raw to <8 x i32>
  %byte.b2.off = add i64 %byte.kbase, 16
  %byte.b2.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.b2.off
  %byte.b2.raw = load <8 x i8>, ptr addrspace(1) %byte.b2.p, align 1
  %byte.b2.wide = sext <8 x i8> %byte.b2.raw to <8 x i32>
  %byte.b3.off = add i64 %byte.kbase, 24
  %byte.b3.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.b3.off
  %byte.b3.raw = load <8 x i8>, ptr addrspace(1) %byte.b3.p, align 1
  %byte.b3.wide = sext <8 x i8> %byte.b3.raw to <8 x i32>
  br i1 %byte.load.r32, label %byte.x86.r32.dot, label %byte.w8.accumulate
byte.w8.accumulate:
  %byte.a0.mul = mul <8 x i32> %byte.load.a0, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %byte.a0.next = add <8 x i32> %byte.a0.mul, %byte.b0.wide
  %byte.a1.mul = mul <8 x i32> %byte.load.a1, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %byte.a1.next = add <8 x i32> %byte.a1.mul, %byte.b1.wide
  %byte.a2.mul = mul <8 x i32> %byte.load.a2, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %byte.a2.next = add <8 x i32> %byte.a2.mul, %byte.b2.wide
  %byte.a3.mul = mul <8 x i32> %byte.load.a3, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %byte.a3.next = add <8 x i32> %byte.a3.mul, %byte.b3.wide
  %byte.h.next = mul i32 %byte.load.h, 2111290369
  %byte.k.next = add i64 %byte.load.k, 32
  br label %byte.w8.check
byte.w8.done:
  %byte.a0.coef = mul <8 x i32> %byte.a0, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %byte.a1.coef = mul <8 x i32> %byte.a1, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %byte.a2.coef = mul <8 x i32> %byte.a2, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %byte.a3.coef = mul <8 x i32> %byte.a3, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %byte.sum01 = add <8 x i32> %byte.a0.coef, %byte.a1.coef
  %byte.sum23 = add <8 x i32> %byte.a2.coef, %byte.a3.coef
  %byte.sum = add <8 x i32> %byte.sum01, %byte.sum23
  br i1 %delayed.reduction, label %byte.x86.vector.select, label %byte.w8.reduce
byte.w8.reduce:
  %byte.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %byte.sum)
  %byte.h.final = add i32 %byte.h, %byte.reduced
  br label %byte.mid.check
byte.x86.r32.dot:
  ; At most one 32-element block remains after the wide main loop.
  %byte.x86.r32.a0.coef = mul <8 x i32> %byte.b0.wide, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %byte.x86.r32.a1.coef = mul <8 x i32> %byte.b1.wide, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %byte.x86.r32.a2.coef = mul <8 x i32> %byte.b2.wide, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %byte.x86.r32.a3.coef = mul <8 x i32> %byte.b3.wide, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %byte.x86.r32.sum01 = add <8 x i32> %byte.x86.r32.a0.coef, %byte.x86.r32.a1.coef
  %byte.x86.r32.sum23 = add <8 x i32> %byte.x86.r32.a2.coef, %byte.x86.r32.a3.coef
  %byte.x86.r32.sum = add <8 x i32> %byte.x86.r32.sum01, %byte.x86.r32.sum23
  %byte.x86.r32.scaled = mul <8 x i32> %byte.load.u, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %byte.x86.r32.u = add <8 x i32> %byte.x86.r32.scaled, %byte.x86.r32.sum
  %byte.x86.r32.s = mul i32 %byte.load.h, 2111290369
  %byte.x86.r32.k = add i64 %byte.load.k, 32
  br label %byte.x86.vector.select
byte.x86.vector.select:
  %byte.x86.k = phi i64 [ %byte.k, %byte.w8.done ], [ %byte.w16.k, %byte.x86.w16.fold ], [ %byte.x86.r32.k, %byte.x86.r32.dot ]
  %byte.x86.s = phi i32 [ %byte.h, %byte.w8.done ], [ %byte.w16.h, %byte.x86.w16.fold ], [ %byte.x86.r32.s, %byte.x86.r32.dot ]
  %byte.x86.u = phi <8 x i32> [ %byte.sum, %byte.w8.done ], [ %byte.x86.w16.u, %byte.x86.w16.fold ], [ %byte.x86.r32.u, %byte.x86.r32.dot ]
  %byte.x86.remaining = sub i64 %byte.count, %byte.x86.k
  %byte.x86.ge8 = icmp sge i64 %byte.x86.remaining, 8
  br i1 %byte.x86.ge8, label %byte.x86.mid.scale, label %byte.x86.reduce
byte.x86.mid.scale:
  ; Scale the weighted prefix independently of the raw suffix recurrence.
  %byte.x86.mid.items = and i64 %byte.x86.remaining, -8
  %byte.x86.mid.is8 = icmp eq i64 %byte.x86.mid.items, 8
  %byte.x86.mid.is16 = icmp eq i64 %byte.x86.mid.items, 16
  %byte.x86.mid.p16or24 = select i1 %byte.x86.mid.is16, i32 1353309697, i32 2217757953
  %byte.x86.mid.power = select i1 %byte.x86.mid.is8, i32 2487512833, i32 %byte.x86.mid.p16or24
  %byte.x86.mid.power.lane = insertelement <8 x i32> poison, i32 %byte.x86.mid.power, i32 0
  %byte.x86.mid.power.vector = shufflevector <8 x i32> %byte.x86.mid.power.lane, <8 x i32> poison, <8 x i32> zeroinitializer
  %byte.x86.mid.scaled.u = mul <8 x i32> %byte.x86.u, %byte.x86.mid.power.vector
  br label %byte.x86.mid.entry
byte.x86.mid.entry:
  %byte.x86.mid.begin = phi i64 [ %byte.k.begin, %byte.mid.arch ], [ %byte.x86.k, %byte.x86.mid.scale ]
  %byte.x86.mid.s = phi i32 [ %byte.h.begin, %byte.mid.arch ], [ %byte.x86.s, %byte.x86.mid.scale ]
  %byte.x86.mid.u = phi <8 x i32> [ zeroinitializer, %byte.mid.arch ], [ %byte.x86.mid.scaled.u, %byte.x86.mid.scale ]
  %byte.x86.mid.prefix = phi i1 [ false, %byte.mid.arch ], [ true, %byte.x86.mid.scale ]
  ; The first guarded load initializes the raw suffix without a zero multiply.
  br label %byte.mid.load
byte.x86.mid.peeled:
  %byte.x86.mid.first.next = add i64 %byte.mid.load.k, 8
  %byte.x86.mid.first.s = mul i32 %byte.mid.load.s, 2487512833
  br label %byte.x86.mid.check
byte.x86.mid.check:
  %byte.x86.mid.k = phi i64 [ %byte.x86.mid.first.next, %byte.x86.mid.peeled ], [ %byte.mid.k.next, %byte.x86.mid.next ]
  %byte.x86.mid.acc = phi <8 x i32> [ %byte.mid.wide, %byte.x86.mid.peeled ], [ %byte.mid.acc.next, %byte.x86.mid.next ]
  %byte.x86.mid.saved.s = phi i32 [ %byte.x86.mid.first.s, %byte.x86.mid.peeled ], [ %byte.x86.mid.next.s, %byte.x86.mid.next ]
  %byte.x86.mid.saved.u = phi <8 x i32> [ %byte.mid.load.u, %byte.x86.mid.peeled ], [ %byte.mid.load.u, %byte.x86.mid.next ]
  %byte.x86.mid.saved.prefix = phi i1 [ %byte.mid.load.prefix, %byte.x86.mid.peeled ], [ %byte.mid.load.prefix, %byte.x86.mid.next ]
  %byte.x86.mid.end = add i64 %byte.count, -7
  %byte.x86.mid.more = icmp slt i64 %byte.x86.mid.k, %byte.x86.mid.end
  br i1 %byte.x86.mid.more, label %byte.mid.load, label %byte.x86.mid.done
byte.x86.mid.next:
  %byte.x86.mid.next.s = mul i32 %byte.mid.load.s, 2487512833
  br label %byte.x86.mid.check
byte.x86.mid.done:
  %byte.x86.mid.acc.coef = mul <8 x i32> %byte.x86.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  br i1 %byte.x86.mid.saved.prefix, label %byte.x86.mid.merge, label %byte.x86.reduce
byte.x86.mid.merge:
  %byte.x86.mid.merged.u = add <8 x i32> %byte.x86.mid.saved.u, %byte.x86.mid.acc.coef
  br label %byte.x86.reduce
byte.x86.reduce:
  ; H = S + sum(U): only S contains the seed, and U is already weighted.
  %byte.x86.final.k = phi i64 [ %byte.x86.k, %byte.x86.vector.select ], [ %byte.x86.mid.k, %byte.x86.mid.done ], [ %byte.x86.mid.k, %byte.x86.mid.merge ]
  %byte.x86.final.s = phi i32 [ %byte.x86.s, %byte.x86.vector.select ], [ %byte.x86.mid.saved.s, %byte.x86.mid.done ], [ %byte.x86.mid.saved.s, %byte.x86.mid.merge ]
  %byte.x86.final.u = phi <8 x i32> [ %byte.x86.u, %byte.x86.vector.select ], [ %byte.x86.mid.acc.coef, %byte.x86.mid.done ], [ %byte.x86.mid.merged.u, %byte.x86.mid.merge ]
  %byte.x86.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %byte.x86.final.u)
  %byte.x86.final.h = add i32 %byte.x86.final.s, %byte.x86.reduced
  br label %byte.tail

byte.mid.check:
  %byte.mid.k = phi i64 [ %byte.k.begin, %byte.mid.arch ], [ %byte.k, %byte.w8.reduce ], [ %byte.mid.k.next, %byte.mid.legacy.next ]
  %byte.mid.h = phi i32 [ %byte.h.begin, %byte.mid.arch ], [ %byte.h.final, %byte.w8.reduce ], [ %byte.mid.h.next, %byte.mid.legacy.next ]
  %byte.mid.acc = phi <8 x i32> [ zeroinitializer, %byte.mid.arch ], [ zeroinitializer, %byte.w8.reduce ], [ %byte.mid.acc.next, %byte.mid.legacy.next ]
  %byte.mid.end = add i64 %byte.count, -7
  %byte.mid.more = icmp slt i64 %byte.mid.k, %byte.mid.end
  br i1 %byte.mid.more, label %byte.mid.body, label %byte.mid.done
byte.mid.body:
  br label %byte.mid.load
byte.mid.load:
  %byte.mid.load.k = phi i64 [ %byte.mid.k, %byte.mid.body ], [ %byte.x86.mid.begin, %byte.x86.mid.entry ], [ %byte.x86.mid.k, %byte.x86.mid.check ]
  %byte.mid.load.h = phi i32 [ %byte.mid.h, %byte.mid.body ], [ poison, %byte.x86.mid.entry ], [ poison, %byte.x86.mid.check ]
  %byte.mid.load.acc = phi <8 x i32> [ %byte.mid.acc, %byte.mid.body ], [ poison, %byte.x86.mid.entry ], [ %byte.x86.mid.acc, %byte.x86.mid.check ]
  %byte.mid.load.first = phi i1 [ false, %byte.mid.body ], [ true, %byte.x86.mid.entry ], [ false, %byte.x86.mid.check ]
  %byte.mid.load.s = phi i32 [ poison, %byte.mid.body ], [ %byte.x86.mid.s, %byte.x86.mid.entry ], [ %byte.x86.mid.saved.s, %byte.x86.mid.check ]
  %byte.mid.load.u = phi <8 x i32> [ poison, %byte.mid.body ], [ %byte.x86.mid.u, %byte.x86.mid.entry ], [ %byte.x86.mid.saved.u, %byte.x86.mid.check ]
  %byte.mid.load.prefix = phi i1 [ poison, %byte.mid.body ], [ %byte.x86.mid.prefix, %byte.x86.mid.entry ], [ %byte.x86.mid.saved.prefix, %byte.x86.mid.check ]
  %byte.mid.off = add i64 %byte.start, %byte.mid.load.k
  %byte.mid.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.mid.off
  %byte.mid.raw = load <8 x i8>, ptr addrspace(1) %byte.mid.p, align 1
  %byte.mid.wide = sext <8 x i8> %byte.mid.raw to <8 x i32>
  br i1 %byte.mid.load.first, label %byte.x86.mid.peeled, label %byte.mid.recur
byte.mid.recur:
  %byte.mid.acc.mul = mul <8 x i32> %byte.mid.load.acc, <i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833>
  %byte.mid.acc.next = add <8 x i32> %byte.mid.acc.mul, %byte.mid.wide
  %byte.mid.k.next = add i64 %byte.mid.load.k, 8
  br i1 %delayed.reduction, label %byte.x86.mid.next, label %byte.mid.legacy.next
byte.mid.legacy.next:
  %byte.mid.h.next = mul i32 %byte.mid.load.h, 2487512833
  br label %byte.mid.check

byte.mid.done:
  %byte.mid.acc.coef = mul <8 x i32> %byte.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %byte.mid.sum = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %byte.mid.acc.coef)
  %byte.mid.h.final = add i32 %byte.mid.h, %byte.mid.sum
  br label %byte.tail
byte.tail:
  %byte.t = phi i64 [ %byte.k.begin, %byte.mid.select ], [ %byte.mid.k, %byte.mid.done ], [ %byte.x86.final.k, %byte.x86.reduce ], [ %byte.w16.k, %byte.x86.w16.reduce ], [ %byte.t.next, %byte.tail.body ]
  %byte.t.h = phi i32 [ %byte.h.begin, %byte.mid.select ], [ %byte.mid.h.final, %byte.mid.done ], [ %byte.x86.final.h, %byte.x86.reduce ], [ %byte.x86.w16.final, %byte.x86.w16.reduce ], [ %byte.t.h.next, %byte.tail.body ]
  %byte.pair.end = add i64 %byte.count, -1
  %byte.pair.more = icmp slt i64 %byte.t, %byte.pair.end
  br i1 %byte.pair.more, label %byte.tail.body, label %byte.tail.last
byte.tail.body:
  %byte.pair0.off = add i64 %byte.start, %byte.t
  %byte.pair0.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.pair0.off
  %byte.pair0.e = load i8, ptr addrspace(1) %byte.pair0.p, align 1
  %byte.pair0.w = sext i8 %byte.pair0.e to i32
  %byte.pair1.index = add i64 %byte.t, 1
  %byte.pair1.off = add i64 %byte.start, %byte.pair1.index
  %byte.pair1.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.pair1.off
  %byte.pair1.e = load i8, ptr addrspace(1) %byte.pair1.p, align 1
  %byte.pair1.w = sext i8 %byte.pair1.e to i32
  %byte.pair.h = mul i32 %byte.t.h, 961
  %byte.pair.x = mul i32 %byte.pair0.w, 31
  %byte.pair.sum = add i32 %byte.pair.h, %byte.pair.x
  %byte.t.h.next = add i32 %byte.pair.sum, %byte.pair1.w
  %byte.t.next = add i64 %byte.t, 2
  br label %byte.tail
byte.tail.last:
  %byte.tail.more = icmp slt i64 %byte.t, %byte.count
  br i1 %byte.tail.more, label %byte.last.body, label %done
byte.last.body:
  %byte.last.off = add i64 %byte.start, %byte.t
  %byte.last.p = getelementptr i8, ptr addrspace(1) %byte.data, i64 %byte.last.off
  %byte.last.e = load i8, ptr addrspace(1) %byte.last.p, align 1
  %byte.last.w = sext i8 %byte.last.e to i32
  %byte.last.mul = mul i32 %byte.t.h, 31
  %byte.last.h = add i32 %byte.last.mul, %byte.last.w
  br label %done
short.entry:
  %short.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.short
  %short.data = getelementptr i8, ptr addrspace(1) %array, i32 %short.base
  %short.start = zext i32 %fromIndex to i64
  %short.count = sext i32 %length to i64
  ; Four independent chains cover 64 elements on AVX-512 and 32 on AVX2.
  %short.avx512 = load i1, ptr @VM_Version.hashcode_vector_512bit
  %short.ge64 = icmp sge i64 %short.count, 64
  %short.use.w16 = and i1 %short.avx512, %short.ge64
  br i1 %short.use.w16, label %short.w16.entry, label %short.w8.select
short.w8.select:
  %short.k.begin = phi i64 [ 0, %short.entry ], [ %short.w16.k, %short.w16.reduce ]
  %short.h.begin = phi i32 [ %initialValue, %short.entry ], [ %short.w16.h.final, %short.w16.reduce ]
  %short.remaining = sub i64 %short.count, %short.k.begin
  %short.ge32 = icmp sge i64 %short.remaining, 32
  br i1 %short.ge32, label %short.w8.check, label %short.mid.select
short.mid.select:
  ; Short inputs and grouped-loop remainders use one 8-lane accumulator
  ; before the scalar tail.
  %short.ge8 = icmp sge i64 %short.remaining, 8
  br i1 %short.ge8, label %short.mid.dispatch, label %short.tail
short.mid.dispatch:
  %short.is.short = icmp ult i64 %short.count, 16
  br i1 %short.is.short, label %short.short, label %short.mid.arch
short.short:
  ; Two narrow reads also cover buffers initialized by separate word stores.
  %short.short.p0 = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.start
  %short.short.i1 = add i64 %short.start, 4
  %short.short.p1 = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.short.i1
  %short.short.raw0 = load <4 x i16>, ptr addrspace(1) %short.short.p0, align 2
  %short.short.raw1 = load <4 x i16>, ptr addrspace(1) %short.short.p1, align 2
  %short.short.v0 = sext <4 x i16> %short.short.raw0 to <4 x i32>
  %short.short.v1 = sext <4 x i16> %short.short.raw1 to <4 x i32>
  %short.short.w0 = mul <4 x i32> %short.short.v0, <i32 1742810335, i32 887503681, i32 28629151, i32 923521>
  %short.short.w1 = mul <4 x i32> %short.short.v1, <i32 29791, i32 961, i32 31, i32 1>
  %short.short.sum = add <4 x i32> %short.short.w0, %short.short.w1
  %short.short.reduced = call i32 @llvm.vector.reduce.add.v4i32(<4 x i32> %short.short.sum)
  %short.short.seed = mul i32 %initialValue, 2487512833
  %short.short.hash = add i32 %short.short.seed, %short.short.reduced
  br label %short.tail
short.mid.arch:
  br i1 %delayed.reduction, label %short.x86.mid.entry, label %short.mid.check

short.w16.entry:
  br i1 %delayed.reduction, label %short.w16.load, label %short.w16.check
short.w16.first:
  ; The guarded first group initializes raw chains directly from its loads.
  %short.w16.first.h = mul i32 %initialValue, 1304393729
  br label %short.w16.check
short.w16.check:
  %short.w16.k = phi i64 [ 0, %short.w16.entry ], [ 64, %short.w16.first ], [ %short.w16.k.next, %short.w16.accumulate ]
  %short.w16.h = phi i32 [ %initialValue, %short.w16.entry ], [ %short.w16.first.h, %short.w16.first ], [ %short.w16.h.next, %short.w16.accumulate ]
  %short.w16.a0 = phi <16 x i32> [ zeroinitializer, %short.w16.entry ], [ %short.w16.b0.wide, %short.w16.first ], [ %short.w16.a0.next, %short.w16.accumulate ]
  %short.w16.a1 = phi <16 x i32> [ zeroinitializer, %short.w16.entry ], [ %short.w16.b1.wide, %short.w16.first ], [ %short.w16.a1.next, %short.w16.accumulate ]
  %short.w16.a2 = phi <16 x i32> [ zeroinitializer, %short.w16.entry ], [ %short.w16.b2.wide, %short.w16.first ], [ %short.w16.a2.next, %short.w16.accumulate ]
  %short.w16.a3 = phi <16 x i32> [ zeroinitializer, %short.w16.entry ], [ %short.w16.b3.wide, %short.w16.first ], [ %short.w16.a3.next, %short.w16.accumulate ]
  %short.w16.end = add i64 %short.count, -63
  %short.w16.more = icmp slt i64 %short.w16.k, %short.w16.end
  br i1 %short.w16.more, label %short.w16.body, label %short.w16.done
short.w16.body:
  br label %short.w16.load
short.w16.load:
  %short.w16.load.k = phi i64 [ 0, %short.w16.entry ], [ %short.w16.k, %short.w16.body ]
  %short.w16.load.h = phi i32 [ poison, %short.w16.entry ], [ %short.w16.h, %short.w16.body ]
  %short.w16.load.first = phi i1 [ true, %short.w16.entry ], [ false, %short.w16.body ]
  %short.w16.load.a0 = phi <16 x i32> [ poison, %short.w16.entry ], [ %short.w16.a0, %short.w16.body ]
  %short.w16.load.a1 = phi <16 x i32> [ poison, %short.w16.entry ], [ %short.w16.a1, %short.w16.body ]
  %short.w16.load.a2 = phi <16 x i32> [ poison, %short.w16.entry ], [ %short.w16.a2, %short.w16.body ]
  %short.w16.load.a3 = phi <16 x i32> [ poison, %short.w16.entry ], [ %short.w16.a3, %short.w16.body ]
  %short.w16.b0.off = add i64 %short.start, %short.w16.load.k
  %short.w16.b0.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.w16.b0.off
  %short.w16.b0.raw = load <16 x i16>, ptr addrspace(1) %short.w16.b0.p, align 2
  %short.w16.b0.wide = sext <16 x i16> %short.w16.b0.raw to <16 x i32>
  %short.w16.b1.pre = add i64 %short.start, %short.w16.load.k
  %short.w16.b1.off = add i64 %short.w16.b1.pre, 16
  %short.w16.b1.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.w16.b1.off
  %short.w16.b1.raw = load <16 x i16>, ptr addrspace(1) %short.w16.b1.p, align 2
  %short.w16.b1.wide = sext <16 x i16> %short.w16.b1.raw to <16 x i32>
  %short.w16.b2.pre = add i64 %short.start, %short.w16.load.k
  %short.w16.b2.off = add i64 %short.w16.b2.pre, 32
  %short.w16.b2.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.w16.b2.off
  %short.w16.b2.raw = load <16 x i16>, ptr addrspace(1) %short.w16.b2.p, align 2
  %short.w16.b2.wide = sext <16 x i16> %short.w16.b2.raw to <16 x i32>
  %short.w16.b3.pre = add i64 %short.start, %short.w16.load.k
  %short.w16.b3.off = add i64 %short.w16.b3.pre, 48
  %short.w16.b3.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.w16.b3.off
  %short.w16.b3.raw = load <16 x i16>, ptr addrspace(1) %short.w16.b3.p, align 2
  %short.w16.b3.wide = sext <16 x i16> %short.w16.b3.raw to <16 x i32>
  br i1 %short.w16.load.first, label %short.w16.first, label %short.w16.accumulate
short.w16.accumulate:
  %short.w16.a0.mul = mul <16 x i32> %short.w16.load.a0, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %short.w16.a0.next = add <16 x i32> %short.w16.a0.mul, %short.w16.b0.wide
  %short.w16.a1.mul = mul <16 x i32> %short.w16.load.a1, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %short.w16.a1.next = add <16 x i32> %short.w16.a1.mul, %short.w16.b1.wide
  %short.w16.a2.mul = mul <16 x i32> %short.w16.load.a2, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %short.w16.a2.next = add <16 x i32> %short.w16.a2.mul, %short.w16.b2.wide
  %short.w16.a3.mul = mul <16 x i32> %short.w16.load.a3, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %short.w16.a3.next = add <16 x i32> %short.w16.a3.mul, %short.w16.b3.wide
  %short.w16.h.next = mul i32 %short.w16.load.h, 1304393729
  %short.w16.k.next = add i64 %short.w16.load.k, 64
  br label %short.w16.check
short.w16.done:
  %short.w16.a0.coef = mul <16 x i32> %short.w16.a0, <i32 2120287199, i32 4086268993, i32 2487119775, i32 3128270977, i32 100911967, i32 280349889, i32 2364348191, i32 630458625, i32 20337375, i32 693392705, i32 438009503, i32 2369433985, i32 769170015, i32 1133190593, i32 4054427167, i32 4287207937>
  %short.w16.a1.coef = mul <16 x i32> %short.w16.a1, <i32 969581023, i32 1970939457, i32 3111619999, i32 2594226817, i32 3270273375, i32 3846270657, i32 124073247, i32 2359307009, i32 1461579999, i32 3372283713, i32 1632803999, i32 329765761, i32 1950300255, i32 1725480897, i32 1025491999, i32 2111290369>
  %short.w16.a2.coef = mul <16 x i32> %short.w16.a2, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953, i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %short.w16.a3.coef = mul <16 x i32> %short.w16.a3, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833, i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %short.w16.sum01 = add <16 x i32> %short.w16.a0.coef, %short.w16.a1.coef
  %short.w16.sum23 = add <16 x i32> %short.w16.a2.coef, %short.w16.a3.coef
  %short.w16.sum = add <16 x i32> %short.w16.sum01, %short.w16.sum23
  br i1 %delayed.reduction, label %short.x86.w16.select, label %short.w16.reduce
short.w16.reduce:
  %short.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %short.w16.sum)
  %short.w16.h.final = add i32 %short.w16.h, %short.w16.reduced
  br label %short.w8.select
short.x86.w16.select:
  %short.x86.w16.remaining = sub i64 %short.count, %short.w16.k
  %short.x86.w16.ge8 = icmp sge i64 %short.x86.w16.remaining, 8
  br i1 %short.x86.w16.ge8, label %short.x86.w16.fold, label %short.x86.w16.reduce
short.x86.w16.reduce:
  %short.x86.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %short.w16.sum)
  %short.x86.w16.final = add i32 %short.w16.h, %short.x86.w16.reduced
  br label %short.tail
short.x86.w16.fold:
  ; These lanes already include their position weights. Folding preserves their sum.
  %short.x86.w16.lo = shufflevector <16 x i32> %short.w16.sum, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %short.x86.w16.hi = shufflevector <16 x i32> %short.w16.sum, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %short.x86.w16.u = add <8 x i32> %short.x86.w16.lo, %short.x86.w16.hi
  %short.x86.w16.ge32 = icmp sge i64 %short.x86.w16.remaining, 32
  br i1 %short.x86.w16.ge32, label %short.w8.load, label %short.x86.vector.select

short.w8.check:
  %short.k = phi i64 [ %short.k.begin, %short.w8.select ], [ %short.k.next, %short.w8.accumulate ]
  %short.h = phi i32 [ %short.h.begin, %short.w8.select ], [ %short.h.next, %short.w8.accumulate ]
  %short.a0 = phi <8 x i32> [ zeroinitializer, %short.w8.select ], [ %short.a0.next, %short.w8.accumulate ]
  %short.a1 = phi <8 x i32> [ zeroinitializer, %short.w8.select ], [ %short.a1.next, %short.w8.accumulate ]
  %short.a2 = phi <8 x i32> [ zeroinitializer, %short.w8.select ], [ %short.a2.next, %short.w8.accumulate ]
  %short.a3 = phi <8 x i32> [ zeroinitializer, %short.w8.select ], [ %short.a3.next, %short.w8.accumulate ]
  %short.end = add i64 %short.count, -31
  %short.more = icmp slt i64 %short.k, %short.end
  br i1 %short.more, label %short.w8.body, label %short.w8.done
short.w8.body:
  br label %short.w8.load
short.w8.load:
  %short.load.k = phi i64 [ %short.k, %short.w8.body ], [ %short.w16.k, %short.x86.w16.fold ]
  %short.load.h = phi i32 [ %short.h, %short.w8.body ], [ %short.w16.h, %short.x86.w16.fold ]
  %short.load.u = phi <8 x i32> [ zeroinitializer, %short.w8.body ], [ %short.x86.w16.u, %short.x86.w16.fold ]
  %short.load.r32 = phi i1 [ false, %short.w8.body ], [ true, %short.x86.w16.fold ]
  %short.load.a0 = phi <8 x i32> [ %short.a0, %short.w8.body ], [ poison, %short.x86.w16.fold ]
  %short.load.a1 = phi <8 x i32> [ %short.a1, %short.w8.body ], [ poison, %short.x86.w16.fold ]
  %short.load.a2 = phi <8 x i32> [ %short.a2, %short.w8.body ], [ poison, %short.x86.w16.fold ]
  %short.load.a3 = phi <8 x i32> [ %short.a3, %short.w8.body ], [ poison, %short.x86.w16.fold ]
  %short.kbase = add i64 %short.start, %short.load.k
  %short.b0.off = add i64 %short.kbase, 0
  %short.b0.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.b0.off
  %short.b0.raw = load <8 x i16>, ptr addrspace(1) %short.b0.p, align 2
  %short.b0.wide = sext <8 x i16> %short.b0.raw to <8 x i32>
  %short.b1.off = add i64 %short.kbase, 8
  %short.b1.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.b1.off
  %short.b1.raw = load <8 x i16>, ptr addrspace(1) %short.b1.p, align 2
  %short.b1.wide = sext <8 x i16> %short.b1.raw to <8 x i32>
  %short.b2.off = add i64 %short.kbase, 16
  %short.b2.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.b2.off
  %short.b2.raw = load <8 x i16>, ptr addrspace(1) %short.b2.p, align 2
  %short.b2.wide = sext <8 x i16> %short.b2.raw to <8 x i32>
  %short.b3.off = add i64 %short.kbase, 24
  %short.b3.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.b3.off
  %short.b3.raw = load <8 x i16>, ptr addrspace(1) %short.b3.p, align 2
  %short.b3.wide = sext <8 x i16> %short.b3.raw to <8 x i32>
  br i1 %short.load.r32, label %short.x86.r32.dot, label %short.w8.accumulate
short.w8.accumulate:
  %short.a0.mul = mul <8 x i32> %short.load.a0, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %short.a0.next = add <8 x i32> %short.a0.mul, %short.b0.wide
  %short.a1.mul = mul <8 x i32> %short.load.a1, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %short.a1.next = add <8 x i32> %short.a1.mul, %short.b1.wide
  %short.a2.mul = mul <8 x i32> %short.load.a2, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %short.a2.next = add <8 x i32> %short.a2.mul, %short.b2.wide
  %short.a3.mul = mul <8 x i32> %short.load.a3, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %short.a3.next = add <8 x i32> %short.a3.mul, %short.b3.wide
  %short.h.next = mul i32 %short.load.h, 2111290369
  %short.k.next = add i64 %short.load.k, 32
  br label %short.w8.check
short.w8.done:
  %short.a0.coef = mul <8 x i32> %short.a0, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %short.a1.coef = mul <8 x i32> %short.a1, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %short.a2.coef = mul <8 x i32> %short.a2, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %short.a3.coef = mul <8 x i32> %short.a3, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %short.sum01 = add <8 x i32> %short.a0.coef, %short.a1.coef
  %short.sum23 = add <8 x i32> %short.a2.coef, %short.a3.coef
  %short.sum = add <8 x i32> %short.sum01, %short.sum23
  br i1 %delayed.reduction, label %short.x86.vector.select, label %short.w8.reduce
short.w8.reduce:
  %short.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %short.sum)
  %short.h.final = add i32 %short.h, %short.reduced
  br label %short.mid.check
short.x86.r32.dot:
  ; At most one 32-element block remains after the wide main loop.
  %short.x86.r32.a0.coef = mul <8 x i32> %short.b0.wide, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %short.x86.r32.a1.coef = mul <8 x i32> %short.b1.wide, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %short.x86.r32.a2.coef = mul <8 x i32> %short.b2.wide, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %short.x86.r32.a3.coef = mul <8 x i32> %short.b3.wide, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %short.x86.r32.sum01 = add <8 x i32> %short.x86.r32.a0.coef, %short.x86.r32.a1.coef
  %short.x86.r32.sum23 = add <8 x i32> %short.x86.r32.a2.coef, %short.x86.r32.a3.coef
  %short.x86.r32.sum = add <8 x i32> %short.x86.r32.sum01, %short.x86.r32.sum23
  %short.x86.r32.scaled = mul <8 x i32> %short.load.u, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %short.x86.r32.u = add <8 x i32> %short.x86.r32.scaled, %short.x86.r32.sum
  %short.x86.r32.s = mul i32 %short.load.h, 2111290369
  %short.x86.r32.k = add i64 %short.load.k, 32
  br label %short.x86.vector.select
short.x86.vector.select:
  %short.x86.k = phi i64 [ %short.k, %short.w8.done ], [ %short.w16.k, %short.x86.w16.fold ], [ %short.x86.r32.k, %short.x86.r32.dot ]
  %short.x86.s = phi i32 [ %short.h, %short.w8.done ], [ %short.w16.h, %short.x86.w16.fold ], [ %short.x86.r32.s, %short.x86.r32.dot ]
  %short.x86.u = phi <8 x i32> [ %short.sum, %short.w8.done ], [ %short.x86.w16.u, %short.x86.w16.fold ], [ %short.x86.r32.u, %short.x86.r32.dot ]
  %short.x86.remaining = sub i64 %short.count, %short.x86.k
  %short.x86.ge8 = icmp sge i64 %short.x86.remaining, 8
  br i1 %short.x86.ge8, label %short.x86.mid.scale, label %short.x86.reduce
short.x86.mid.scale:
  ; Scale the weighted prefix independently of the raw suffix recurrence.
  %short.x86.mid.items = and i64 %short.x86.remaining, -8
  %short.x86.mid.is8 = icmp eq i64 %short.x86.mid.items, 8
  %short.x86.mid.is16 = icmp eq i64 %short.x86.mid.items, 16
  %short.x86.mid.p16or24 = select i1 %short.x86.mid.is16, i32 1353309697, i32 2217757953
  %short.x86.mid.power = select i1 %short.x86.mid.is8, i32 2487512833, i32 %short.x86.mid.p16or24
  %short.x86.mid.power.lane = insertelement <8 x i32> poison, i32 %short.x86.mid.power, i32 0
  %short.x86.mid.power.vector = shufflevector <8 x i32> %short.x86.mid.power.lane, <8 x i32> poison, <8 x i32> zeroinitializer
  %short.x86.mid.scaled.u = mul <8 x i32> %short.x86.u, %short.x86.mid.power.vector
  br label %short.x86.mid.entry
short.x86.mid.entry:
  %short.x86.mid.begin = phi i64 [ %short.k.begin, %short.mid.arch ], [ %short.x86.k, %short.x86.mid.scale ]
  %short.x86.mid.s = phi i32 [ %short.h.begin, %short.mid.arch ], [ %short.x86.s, %short.x86.mid.scale ]
  %short.x86.mid.u = phi <8 x i32> [ zeroinitializer, %short.mid.arch ], [ %short.x86.mid.scaled.u, %short.x86.mid.scale ]
  %short.x86.mid.prefix = phi i1 [ false, %short.mid.arch ], [ true, %short.x86.mid.scale ]
  ; The first guarded load initializes the raw suffix without a zero multiply.
  br label %short.mid.load
short.x86.mid.peeled:
  %short.x86.mid.first.next = add i64 %short.mid.load.k, 8
  %short.x86.mid.first.s = mul i32 %short.mid.load.s, 2487512833
  br label %short.x86.mid.check
short.x86.mid.check:
  %short.x86.mid.k = phi i64 [ %short.x86.mid.first.next, %short.x86.mid.peeled ], [ %short.mid.k.next, %short.x86.mid.next ]
  %short.x86.mid.acc = phi <8 x i32> [ %short.mid.wide, %short.x86.mid.peeled ], [ %short.mid.acc.next, %short.x86.mid.next ]
  %short.x86.mid.saved.s = phi i32 [ %short.x86.mid.first.s, %short.x86.mid.peeled ], [ %short.x86.mid.next.s, %short.x86.mid.next ]
  %short.x86.mid.saved.u = phi <8 x i32> [ %short.mid.load.u, %short.x86.mid.peeled ], [ %short.mid.load.u, %short.x86.mid.next ]
  %short.x86.mid.saved.prefix = phi i1 [ %short.mid.load.prefix, %short.x86.mid.peeled ], [ %short.mid.load.prefix, %short.x86.mid.next ]
  %short.x86.mid.end = add i64 %short.count, -7
  %short.x86.mid.more = icmp slt i64 %short.x86.mid.k, %short.x86.mid.end
  br i1 %short.x86.mid.more, label %short.mid.load, label %short.x86.mid.done
short.x86.mid.next:
  %short.x86.mid.next.s = mul i32 %short.mid.load.s, 2487512833
  br label %short.x86.mid.check
short.x86.mid.done:
  %short.x86.mid.acc.coef = mul <8 x i32> %short.x86.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  br i1 %short.x86.mid.saved.prefix, label %short.x86.mid.merge, label %short.x86.reduce
short.x86.mid.merge:
  %short.x86.mid.merged.u = add <8 x i32> %short.x86.mid.saved.u, %short.x86.mid.acc.coef
  br label %short.x86.reduce
short.x86.reduce:
  ; H = S + sum(U): only S contains the seed, and U is already weighted.
  %short.x86.final.k = phi i64 [ %short.x86.k, %short.x86.vector.select ], [ %short.x86.mid.k, %short.x86.mid.done ], [ %short.x86.mid.k, %short.x86.mid.merge ]
  %short.x86.final.s = phi i32 [ %short.x86.s, %short.x86.vector.select ], [ %short.x86.mid.saved.s, %short.x86.mid.done ], [ %short.x86.mid.saved.s, %short.x86.mid.merge ]
  %short.x86.final.u = phi <8 x i32> [ %short.x86.u, %short.x86.vector.select ], [ %short.x86.mid.acc.coef, %short.x86.mid.done ], [ %short.x86.mid.merged.u, %short.x86.mid.merge ]
  %short.x86.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %short.x86.final.u)
  %short.x86.final.h = add i32 %short.x86.final.s, %short.x86.reduced
  br label %short.tail

short.mid.check:
  %short.mid.k = phi i64 [ %short.k.begin, %short.mid.arch ], [ %short.k, %short.w8.reduce ], [ %short.mid.k.next, %short.mid.legacy.next ]
  %short.mid.h = phi i32 [ %short.h.begin, %short.mid.arch ], [ %short.h.final, %short.w8.reduce ], [ %short.mid.h.next, %short.mid.legacy.next ]
  %short.mid.acc = phi <8 x i32> [ zeroinitializer, %short.mid.arch ], [ zeroinitializer, %short.w8.reduce ], [ %short.mid.acc.next, %short.mid.legacy.next ]
  %short.mid.end = add i64 %short.count, -7
  %short.mid.more = icmp slt i64 %short.mid.k, %short.mid.end
  br i1 %short.mid.more, label %short.mid.body, label %short.mid.done
short.mid.body:
  br label %short.mid.load
short.mid.load:
  %short.mid.load.k = phi i64 [ %short.mid.k, %short.mid.body ], [ %short.x86.mid.begin, %short.x86.mid.entry ], [ %short.x86.mid.k, %short.x86.mid.check ]
  %short.mid.load.h = phi i32 [ %short.mid.h, %short.mid.body ], [ poison, %short.x86.mid.entry ], [ poison, %short.x86.mid.check ]
  %short.mid.load.acc = phi <8 x i32> [ %short.mid.acc, %short.mid.body ], [ poison, %short.x86.mid.entry ], [ %short.x86.mid.acc, %short.x86.mid.check ]
  %short.mid.load.first = phi i1 [ false, %short.mid.body ], [ true, %short.x86.mid.entry ], [ false, %short.x86.mid.check ]
  %short.mid.load.s = phi i32 [ poison, %short.mid.body ], [ %short.x86.mid.s, %short.x86.mid.entry ], [ %short.x86.mid.saved.s, %short.x86.mid.check ]
  %short.mid.load.u = phi <8 x i32> [ poison, %short.mid.body ], [ %short.x86.mid.u, %short.x86.mid.entry ], [ %short.x86.mid.saved.u, %short.x86.mid.check ]
  %short.mid.load.prefix = phi i1 [ poison, %short.mid.body ], [ %short.x86.mid.prefix, %short.x86.mid.entry ], [ %short.x86.mid.saved.prefix, %short.x86.mid.check ]
  %short.mid.off = add i64 %short.start, %short.mid.load.k
  %short.mid.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.mid.off
  %short.mid.raw = load <8 x i16>, ptr addrspace(1) %short.mid.p, align 2
  %short.mid.wide = sext <8 x i16> %short.mid.raw to <8 x i32>
  br i1 %short.mid.load.first, label %short.x86.mid.peeled, label %short.mid.recur
short.mid.recur:
  %short.mid.acc.mul = mul <8 x i32> %short.mid.load.acc, <i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833>
  %short.mid.acc.next = add <8 x i32> %short.mid.acc.mul, %short.mid.wide
  %short.mid.k.next = add i64 %short.mid.load.k, 8
  br i1 %delayed.reduction, label %short.x86.mid.next, label %short.mid.legacy.next
short.mid.legacy.next:
  %short.mid.h.next = mul i32 %short.mid.load.h, 2487512833
  br label %short.mid.check

short.mid.done:
  %short.mid.acc.coef = mul <8 x i32> %short.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %short.mid.sum = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %short.mid.acc.coef)
  %short.mid.h.final = add i32 %short.mid.h, %short.mid.sum
  br label %short.tail
short.tail:
  %short.t = phi i64 [ 8, %short.short ], [ %short.k.begin, %short.mid.select ], [ %short.mid.k, %short.mid.done ], [ %short.x86.final.k, %short.x86.reduce ], [ %short.w16.k, %short.x86.w16.reduce ], [ %short.t.next, %short.tail.body ]
  %short.t.h = phi i32 [ %short.short.hash, %short.short ], [ %short.h.begin, %short.mid.select ], [ %short.mid.h.final, %short.mid.done ], [ %short.x86.final.h, %short.x86.reduce ], [ %short.x86.w16.final, %short.x86.w16.reduce ], [ %short.t.h.next, %short.tail.body ]
  %short.pair.end = add i64 %short.count, -1
  %short.pair.more = icmp slt i64 %short.t, %short.pair.end
  br i1 %short.pair.more, label %short.tail.body, label %short.tail.last
short.tail.body:
  %short.pair0.off = add i64 %short.start, %short.t
  %short.pair0.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.pair0.off
  %short.pair0.e = load i16, ptr addrspace(1) %short.pair0.p, align 2
  %short.pair0.w = sext i16 %short.pair0.e to i32
  %short.pair1.index = add i64 %short.t, 1
  %short.pair1.off = add i64 %short.start, %short.pair1.index
  %short.pair1.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.pair1.off
  %short.pair1.e = load i16, ptr addrspace(1) %short.pair1.p, align 2
  %short.pair1.w = sext i16 %short.pair1.e to i32
  %short.pair.h = mul i32 %short.t.h, 961
  %short.pair.x = mul i32 %short.pair0.w, 31
  %short.pair.sum = add i32 %short.pair.h, %short.pair.x
  %short.t.h.next = add i32 %short.pair.sum, %short.pair1.w
  %short.t.next = add i64 %short.t, 2
  br label %short.tail
short.tail.last:
  %short.tail.more = icmp slt i64 %short.t, %short.count
  br i1 %short.tail.more, label %short.last.body, label %done
short.last.body:
  %short.last.off = add i64 %short.start, %short.t
  %short.last.p = getelementptr i16, ptr addrspace(1) %short.data, i64 %short.last.off
  %short.last.e = load i16, ptr addrspace(1) %short.last.p, align 2
  %short.last.w = sext i16 %short.last.e to i32
  %short.last.mul = mul i32 %short.t.h, 31
  %short.last.h = add i32 %short.last.mul, %short.last.w
  br label %done
int.entry:
  %int.base = load i32, ptr @arrayOopDesc.base_offset_in_bytes.int
  %int.data = getelementptr i8, ptr addrspace(1) %array, i32 %int.base
  %int.start = zext i32 %fromIndex to i64
  %int.count = sext i32 %length to i64
  ; Four independent chains cover 64 elements on AVX-512 and 32 on AVX2.
  %int.avx512 = load i1, ptr @VM_Version.hashcode_vector_512bit
  %int.ge64 = icmp sge i64 %int.count, 64
  %int.use.w16 = and i1 %int.avx512, %int.ge64
  br i1 %int.use.w16, label %int.w16.entry, label %int.w8.select
int.w8.select:
  %int.k.begin = phi i64 [ 0, %int.entry ], [ %int.w16.k, %int.w16.reduce ]
  %int.h.begin = phi i32 [ %initialValue, %int.entry ], [ %int.w16.h.final, %int.w16.reduce ]
  %int.remaining = sub i64 %int.count, %int.k.begin
  %int.ge32 = icmp sge i64 %int.remaining, 32
  br i1 %int.ge32, label %int.w8.check, label %int.mid.select
int.mid.select:
  ; Short inputs and grouped-loop remainders use one 8-lane accumulator
  ; before the scalar tail.
  %int.ge8 = icmp sge i64 %int.remaining, 8
  br i1 %int.ge8, label %int.mid.arch, label %int.tail
int.mid.arch:
  br i1 %delayed.reduction, label %int.x86.mid.entry, label %int.mid.check

int.w16.entry:
  br i1 %delayed.reduction, label %int.w16.load, label %int.w16.check
int.w16.first:
  ; The guarded first group initializes raw chains directly from its loads.
  %int.w16.first.h = mul i32 %initialValue, 1304393729
  br label %int.w16.check
int.w16.check:
  %int.w16.k = phi i64 [ 0, %int.w16.entry ], [ 64, %int.w16.first ], [ %int.w16.k.next, %int.w16.accumulate ]
  %int.w16.h = phi i32 [ %initialValue, %int.w16.entry ], [ %int.w16.first.h, %int.w16.first ], [ %int.w16.h.next, %int.w16.accumulate ]
  %int.w16.a0 = phi <16 x i32> [ zeroinitializer, %int.w16.entry ], [ %int.w16.b0.wide, %int.w16.first ], [ %int.w16.a0.next, %int.w16.accumulate ]
  %int.w16.a1 = phi <16 x i32> [ zeroinitializer, %int.w16.entry ], [ %int.w16.b1.wide, %int.w16.first ], [ %int.w16.a1.next, %int.w16.accumulate ]
  %int.w16.a2 = phi <16 x i32> [ zeroinitializer, %int.w16.entry ], [ %int.w16.b2.wide, %int.w16.first ], [ %int.w16.a2.next, %int.w16.accumulate ]
  %int.w16.a3 = phi <16 x i32> [ zeroinitializer, %int.w16.entry ], [ %int.w16.b3.wide, %int.w16.first ], [ %int.w16.a3.next, %int.w16.accumulate ]
  %int.w16.end = add i64 %int.count, -63
  %int.w16.more = icmp slt i64 %int.w16.k, %int.w16.end
  br i1 %int.w16.more, label %int.w16.body, label %int.w16.done
int.w16.body:
  br label %int.w16.load
int.w16.load:
  %int.w16.load.k = phi i64 [ 0, %int.w16.entry ], [ %int.w16.k, %int.w16.body ]
  %int.w16.load.h = phi i32 [ poison, %int.w16.entry ], [ %int.w16.h, %int.w16.body ]
  %int.w16.load.first = phi i1 [ true, %int.w16.entry ], [ false, %int.w16.body ]
  %int.w16.load.a0 = phi <16 x i32> [ poison, %int.w16.entry ], [ %int.w16.a0, %int.w16.body ]
  %int.w16.load.a1 = phi <16 x i32> [ poison, %int.w16.entry ], [ %int.w16.a1, %int.w16.body ]
  %int.w16.load.a2 = phi <16 x i32> [ poison, %int.w16.entry ], [ %int.w16.a2, %int.w16.body ]
  %int.w16.load.a3 = phi <16 x i32> [ poison, %int.w16.entry ], [ %int.w16.a3, %int.w16.body ]
  %int.w16.b0.off = add i64 %int.start, %int.w16.load.k
  %int.w16.b0.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.w16.b0.off
  %int.w16.b0.wide = load <16 x i32>, ptr addrspace(1) %int.w16.b0.p, align 4
  %int.w16.b1.pre = add i64 %int.start, %int.w16.load.k
  %int.w16.b1.off = add i64 %int.w16.b1.pre, 16
  %int.w16.b1.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.w16.b1.off
  %int.w16.b1.wide = load <16 x i32>, ptr addrspace(1) %int.w16.b1.p, align 4
  %int.w16.b2.pre = add i64 %int.start, %int.w16.load.k
  %int.w16.b2.off = add i64 %int.w16.b2.pre, 32
  %int.w16.b2.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.w16.b2.off
  %int.w16.b2.wide = load <16 x i32>, ptr addrspace(1) %int.w16.b2.p, align 4
  %int.w16.b3.pre = add i64 %int.start, %int.w16.load.k
  %int.w16.b3.off = add i64 %int.w16.b3.pre, 48
  %int.w16.b3.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.w16.b3.off
  %int.w16.b3.wide = load <16 x i32>, ptr addrspace(1) %int.w16.b3.p, align 4
  br i1 %int.w16.load.first, label %int.w16.first, label %int.w16.accumulate
int.w16.accumulate:
  %int.w16.a0.mul = mul <16 x i32> %int.w16.load.a0, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %int.w16.a0.next = add <16 x i32> %int.w16.a0.mul, %int.w16.b0.wide
  %int.w16.a1.mul = mul <16 x i32> %int.w16.load.a1, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %int.w16.a1.next = add <16 x i32> %int.w16.a1.mul, %int.w16.b1.wide
  %int.w16.a2.mul = mul <16 x i32> %int.w16.load.a2, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %int.w16.a2.next = add <16 x i32> %int.w16.a2.mul, %int.w16.b2.wide
  %int.w16.a3.mul = mul <16 x i32> %int.w16.load.a3, <i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729, i32 1304393729>
  %int.w16.a3.next = add <16 x i32> %int.w16.a3.mul, %int.w16.b3.wide
  %int.w16.h.next = mul i32 %int.w16.load.h, 1304393729
  %int.w16.k.next = add i64 %int.w16.load.k, 64
  br label %int.w16.check
int.w16.done:
  %int.w16.a0.coef = mul <16 x i32> %int.w16.a0, <i32 2120287199, i32 4086268993, i32 2487119775, i32 3128270977, i32 100911967, i32 280349889, i32 2364348191, i32 630458625, i32 20337375, i32 693392705, i32 438009503, i32 2369433985, i32 769170015, i32 1133190593, i32 4054427167, i32 4287207937>
  %int.w16.a1.coef = mul <16 x i32> %int.w16.a1, <i32 969581023, i32 1970939457, i32 3111619999, i32 2594226817, i32 3270273375, i32 3846270657, i32 124073247, i32 2359307009, i32 1461579999, i32 3372283713, i32 1632803999, i32 329765761, i32 1950300255, i32 1725480897, i32 1025491999, i32 2111290369>
  %int.w16.a2.coef = mul <16 x i32> %int.w16.a2, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953, i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %int.w16.a3.coef = mul <16 x i32> %int.w16.a3, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833, i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %int.w16.sum01 = add <16 x i32> %int.w16.a0.coef, %int.w16.a1.coef
  %int.w16.sum23 = add <16 x i32> %int.w16.a2.coef, %int.w16.a3.coef
  %int.w16.sum = add <16 x i32> %int.w16.sum01, %int.w16.sum23
  br i1 %delayed.reduction, label %int.x86.w16.select, label %int.w16.reduce
int.w16.reduce:
  %int.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %int.w16.sum)
  %int.w16.h.final = add i32 %int.w16.h, %int.w16.reduced
  br label %int.w8.select
int.x86.w16.select:
  %int.x86.w16.remaining = sub i64 %int.count, %int.w16.k
  %int.x86.w16.ge8 = icmp sge i64 %int.x86.w16.remaining, 8
  br i1 %int.x86.w16.ge8, label %int.x86.w16.fold, label %int.x86.w16.reduce
int.x86.w16.reduce:
  %int.x86.w16.reduced = call i32 @llvm.vector.reduce.add.v16i32(<16 x i32> %int.w16.sum)
  %int.x86.w16.final = add i32 %int.w16.h, %int.x86.w16.reduced
  br label %int.tail
int.x86.w16.fold:
  ; These lanes already include their position weights. Folding preserves their sum.
  %int.x86.w16.lo = shufflevector <16 x i32> %int.w16.sum, <16 x i32> poison, <8 x i32> <i32 0, i32 1, i32 2, i32 3, i32 4, i32 5, i32 6, i32 7>
  %int.x86.w16.hi = shufflevector <16 x i32> %int.w16.sum, <16 x i32> poison, <8 x i32> <i32 8, i32 9, i32 10, i32 11, i32 12, i32 13, i32 14, i32 15>
  %int.x86.w16.u = add <8 x i32> %int.x86.w16.lo, %int.x86.w16.hi
  %int.x86.w16.ge32 = icmp sge i64 %int.x86.w16.remaining, 32
  br i1 %int.x86.w16.ge32, label %int.w8.load, label %int.x86.vector.select

int.w8.check:
  %int.k = phi i64 [ %int.k.begin, %int.w8.select ], [ %int.k.next, %int.w8.accumulate ]
  %int.h = phi i32 [ %int.h.begin, %int.w8.select ], [ %int.h.next, %int.w8.accumulate ]
  %int.a0 = phi <8 x i32> [ zeroinitializer, %int.w8.select ], [ %int.a0.next, %int.w8.accumulate ]
  %int.a1 = phi <8 x i32> [ zeroinitializer, %int.w8.select ], [ %int.a1.next, %int.w8.accumulate ]
  %int.a2 = phi <8 x i32> [ zeroinitializer, %int.w8.select ], [ %int.a2.next, %int.w8.accumulate ]
  %int.a3 = phi <8 x i32> [ zeroinitializer, %int.w8.select ], [ %int.a3.next, %int.w8.accumulate ]
  %int.end = add i64 %int.count, -31
  %int.more = icmp slt i64 %int.k, %int.end
  br i1 %int.more, label %int.w8.body, label %int.w8.done
int.w8.body:
  br label %int.w8.load
int.w8.load:
  %int.load.k = phi i64 [ %int.k, %int.w8.body ], [ %int.w16.k, %int.x86.w16.fold ]
  %int.load.h = phi i32 [ %int.h, %int.w8.body ], [ %int.w16.h, %int.x86.w16.fold ]
  %int.load.u = phi <8 x i32> [ zeroinitializer, %int.w8.body ], [ %int.x86.w16.u, %int.x86.w16.fold ]
  %int.load.r32 = phi i1 [ false, %int.w8.body ], [ true, %int.x86.w16.fold ]
  %int.load.a0 = phi <8 x i32> [ %int.a0, %int.w8.body ], [ poison, %int.x86.w16.fold ]
  %int.load.a1 = phi <8 x i32> [ %int.a1, %int.w8.body ], [ poison, %int.x86.w16.fold ]
  %int.load.a2 = phi <8 x i32> [ %int.a2, %int.w8.body ], [ poison, %int.x86.w16.fold ]
  %int.load.a3 = phi <8 x i32> [ %int.a3, %int.w8.body ], [ poison, %int.x86.w16.fold ]
  %int.kbase = add i64 %int.start, %int.load.k
  %int.b0.off = add i64 %int.kbase, 0
  %int.b0.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.b0.off
  %int.b0.wide = load <8 x i32>, ptr addrspace(1) %int.b0.p, align 4
  %int.b1.off = add i64 %int.kbase, 8
  %int.b1.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.b1.off
  %int.b1.wide = load <8 x i32>, ptr addrspace(1) %int.b1.p, align 4
  %int.b2.off = add i64 %int.kbase, 16
  %int.b2.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.b2.off
  %int.b2.wide = load <8 x i32>, ptr addrspace(1) %int.b2.p, align 4
  %int.b3.off = add i64 %int.kbase, 24
  %int.b3.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.b3.off
  %int.b3.wide = load <8 x i32>, ptr addrspace(1) %int.b3.p, align 4
  br i1 %int.load.r32, label %int.x86.r32.dot, label %int.w8.accumulate
int.w8.accumulate:
  %int.a0.mul = mul <8 x i32> %int.load.a0, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %int.a0.next = add <8 x i32> %int.a0.mul, %int.b0.wide
  %int.a1.mul = mul <8 x i32> %int.load.a1, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %int.a1.next = add <8 x i32> %int.a1.mul, %int.b1.wide
  %int.a2.mul = mul <8 x i32> %int.load.a2, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %int.a2.next = add <8 x i32> %int.a2.mul, %int.b2.wide
  %int.a3.mul = mul <8 x i32> %int.load.a3, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %int.a3.next = add <8 x i32> %int.a3.mul, %int.b3.wide
  %int.h.next = mul i32 %int.load.h, 2111290369
  %int.k.next = add i64 %int.load.k, 32
  br label %int.w8.check
int.w8.done:
  %int.a0.coef = mul <8 x i32> %int.a0, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %int.a1.coef = mul <8 x i32> %int.a1, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %int.a2.coef = mul <8 x i32> %int.a2, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %int.a3.coef = mul <8 x i32> %int.a3, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %int.sum01 = add <8 x i32> %int.a0.coef, %int.a1.coef
  %int.sum23 = add <8 x i32> %int.a2.coef, %int.a3.coef
  %int.sum = add <8 x i32> %int.sum01, %int.sum23
  br i1 %delayed.reduction, label %int.x86.vector.select, label %int.w8.reduce
int.w8.reduce:
  %int.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %int.sum)
  %int.h.final = add i32 %int.h, %int.reduced
  br label %int.mid.check
int.x86.r32.dot:
  ; At most one 32-element block remains after the wide main loop.
  %int.x86.r32.a0.coef = mul <8 x i32> %int.b0.wide, <i32 2284863455, i32 350799937, i32 11316127, i32 693101697, i32 4040230751, i32 961614017, i32 31019807, i32 2217757953>
  %int.x86.r32.a1.coef = mul <8 x i32> %int.b1.wide, <i32 4227960543, i32 1244764481, i32 2256911007, i32 211350913, i32 3886143071, i32 3450495425, i32 3297894943, i32 1353309697>
  %int.x86.r32.a2.coef = mul <8 x i32> %int.b2.wide, <i32 3784433119, i32 1507551809, i32 3789408671, i32 4001564289, i32 129082719, i32 2498015937, i32 4098453791, i32 2487512833>
  %int.x86.r32.a3.coef = mul <8 x i32> %int.b3.wide, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %int.x86.r32.sum01 = add <8 x i32> %int.x86.r32.a0.coef, %int.x86.r32.a1.coef
  %int.x86.r32.sum23 = add <8 x i32> %int.x86.r32.a2.coef, %int.x86.r32.a3.coef
  %int.x86.r32.sum = add <8 x i32> %int.x86.r32.sum01, %int.x86.r32.sum23
  %int.x86.r32.scaled = mul <8 x i32> %int.load.u, <i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369, i32 2111290369>
  %int.x86.r32.u = add <8 x i32> %int.x86.r32.scaled, %int.x86.r32.sum
  %int.x86.r32.s = mul i32 %int.load.h, 2111290369
  %int.x86.r32.k = add i64 %int.load.k, 32
  br label %int.x86.vector.select
int.x86.vector.select:
  %int.x86.k = phi i64 [ %int.k, %int.w8.done ], [ %int.w16.k, %int.x86.w16.fold ], [ %int.x86.r32.k, %int.x86.r32.dot ]
  %int.x86.s = phi i32 [ %int.h, %int.w8.done ], [ %int.w16.h, %int.x86.w16.fold ], [ %int.x86.r32.s, %int.x86.r32.dot ]
  %int.x86.u = phi <8 x i32> [ %int.sum, %int.w8.done ], [ %int.x86.w16.u, %int.x86.w16.fold ], [ %int.x86.r32.u, %int.x86.r32.dot ]
  %int.x86.remaining = sub i64 %int.count, %int.x86.k
  %int.x86.ge8 = icmp sge i64 %int.x86.remaining, 8
  br i1 %int.x86.ge8, label %int.x86.mid.scale, label %int.x86.reduce
int.x86.mid.scale:
  ; Scale the weighted prefix independently of the raw suffix recurrence.
  %int.x86.mid.items = and i64 %int.x86.remaining, -8
  %int.x86.mid.is8 = icmp eq i64 %int.x86.mid.items, 8
  %int.x86.mid.is16 = icmp eq i64 %int.x86.mid.items, 16
  %int.x86.mid.p16or24 = select i1 %int.x86.mid.is16, i32 1353309697, i32 2217757953
  %int.x86.mid.power = select i1 %int.x86.mid.is8, i32 2487512833, i32 %int.x86.mid.p16or24
  %int.x86.mid.power.lane = insertelement <8 x i32> poison, i32 %int.x86.mid.power, i32 0
  %int.x86.mid.power.vector = shufflevector <8 x i32> %int.x86.mid.power.lane, <8 x i32> poison, <8 x i32> zeroinitializer
  %int.x86.mid.scaled.u = mul <8 x i32> %int.x86.u, %int.x86.mid.power.vector
  br label %int.x86.mid.entry
int.x86.mid.entry:
  %int.x86.mid.begin = phi i64 [ %int.k.begin, %int.mid.arch ], [ %int.x86.k, %int.x86.mid.scale ]
  %int.x86.mid.s = phi i32 [ %int.h.begin, %int.mid.arch ], [ %int.x86.s, %int.x86.mid.scale ]
  %int.x86.mid.u = phi <8 x i32> [ zeroinitializer, %int.mid.arch ], [ %int.x86.mid.scaled.u, %int.x86.mid.scale ]
  %int.x86.mid.prefix = phi i1 [ false, %int.mid.arch ], [ true, %int.x86.mid.scale ]
  ; The first guarded load initializes the raw suffix without a zero multiply.
  br label %int.mid.load
int.x86.mid.peeled:
  %int.x86.mid.first.next = add i64 %int.mid.load.k, 8
  %int.x86.mid.first.s = mul i32 %int.mid.load.s, 2487512833
  br label %int.x86.mid.check
int.x86.mid.check:
  %int.x86.mid.k = phi i64 [ %int.x86.mid.first.next, %int.x86.mid.peeled ], [ %int.mid.k.next, %int.x86.mid.next ]
  %int.x86.mid.acc = phi <8 x i32> [ %int.mid.wide, %int.x86.mid.peeled ], [ %int.mid.acc.next, %int.x86.mid.next ]
  %int.x86.mid.saved.s = phi i32 [ %int.x86.mid.first.s, %int.x86.mid.peeled ], [ %int.x86.mid.next.s, %int.x86.mid.next ]
  %int.x86.mid.saved.u = phi <8 x i32> [ %int.mid.load.u, %int.x86.mid.peeled ], [ %int.mid.load.u, %int.x86.mid.next ]
  %int.x86.mid.saved.prefix = phi i1 [ %int.mid.load.prefix, %int.x86.mid.peeled ], [ %int.mid.load.prefix, %int.x86.mid.next ]
  %int.x86.mid.end = add i64 %int.count, -7
  %int.x86.mid.more = icmp slt i64 %int.x86.mid.k, %int.x86.mid.end
  br i1 %int.x86.mid.more, label %int.mid.load, label %int.x86.mid.done
int.x86.mid.next:
  %int.x86.mid.next.s = mul i32 %int.mid.load.s, 2487512833
  br label %int.x86.mid.check
int.x86.mid.done:
  %int.x86.mid.acc.coef = mul <8 x i32> %int.x86.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  br i1 %int.x86.mid.saved.prefix, label %int.x86.mid.merge, label %int.x86.reduce
int.x86.mid.merge:
  %int.x86.mid.merged.u = add <8 x i32> %int.x86.mid.saved.u, %int.x86.mid.acc.coef
  br label %int.x86.reduce
int.x86.reduce:
  ; H = S + sum(U): only S contains the seed, and U is already weighted.
  %int.x86.final.k = phi i64 [ %int.x86.k, %int.x86.vector.select ], [ %int.x86.mid.k, %int.x86.mid.done ], [ %int.x86.mid.k, %int.x86.mid.merge ]
  %int.x86.final.s = phi i32 [ %int.x86.s, %int.x86.vector.select ], [ %int.x86.mid.saved.s, %int.x86.mid.done ], [ %int.x86.mid.saved.s, %int.x86.mid.merge ]
  %int.x86.final.u = phi <8 x i32> [ %int.x86.u, %int.x86.vector.select ], [ %int.x86.mid.acc.coef, %int.x86.mid.done ], [ %int.x86.mid.merged.u, %int.x86.mid.merge ]
  %int.x86.reduced = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %int.x86.final.u)
  %int.x86.final.h = add i32 %int.x86.final.s, %int.x86.reduced
  br label %int.tail

int.mid.check:
  %int.mid.k = phi i64 [ %int.k.begin, %int.mid.arch ], [ %int.k, %int.w8.reduce ], [ %int.mid.k.next, %int.mid.legacy.next ]
  %int.mid.h = phi i32 [ %int.h.begin, %int.mid.arch ], [ %int.h.final, %int.w8.reduce ], [ %int.mid.h.next, %int.mid.legacy.next ]
  %int.mid.acc = phi <8 x i32> [ zeroinitializer, %int.mid.arch ], [ zeroinitializer, %int.w8.reduce ], [ %int.mid.acc.next, %int.mid.legacy.next ]
  %int.mid.end = add i64 %int.count, -7
  %int.mid.more = icmp slt i64 %int.mid.k, %int.mid.end
  br i1 %int.mid.more, label %int.mid.body, label %int.mid.done
int.mid.body:
  br label %int.mid.load
int.mid.load:
  %int.mid.load.k = phi i64 [ %int.mid.k, %int.mid.body ], [ %int.x86.mid.begin, %int.x86.mid.entry ], [ %int.x86.mid.k, %int.x86.mid.check ]
  %int.mid.load.h = phi i32 [ %int.mid.h, %int.mid.body ], [ poison, %int.x86.mid.entry ], [ poison, %int.x86.mid.check ]
  %int.mid.load.acc = phi <8 x i32> [ %int.mid.acc, %int.mid.body ], [ poison, %int.x86.mid.entry ], [ %int.x86.mid.acc, %int.x86.mid.check ]
  %int.mid.load.first = phi i1 [ false, %int.mid.body ], [ true, %int.x86.mid.entry ], [ false, %int.x86.mid.check ]
  %int.mid.load.s = phi i32 [ poison, %int.mid.body ], [ %int.x86.mid.s, %int.x86.mid.entry ], [ %int.x86.mid.saved.s, %int.x86.mid.check ]
  %int.mid.load.u = phi <8 x i32> [ poison, %int.mid.body ], [ %int.x86.mid.u, %int.x86.mid.entry ], [ %int.x86.mid.saved.u, %int.x86.mid.check ]
  %int.mid.load.prefix = phi i1 [ poison, %int.mid.body ], [ %int.x86.mid.prefix, %int.x86.mid.entry ], [ %int.x86.mid.saved.prefix, %int.x86.mid.check ]
  %int.mid.off = add i64 %int.start, %int.mid.load.k
  %int.mid.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.mid.off
  %int.mid.wide = load <8 x i32>, ptr addrspace(1) %int.mid.p, align 4
  br i1 %int.mid.load.first, label %int.x86.mid.peeled, label %int.mid.recur
int.mid.recur:
  %int.mid.acc.mul = mul <8 x i32> %int.mid.load.acc, <i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833, i32 2487512833>
  %int.mid.acc.next = add <8 x i32> %int.mid.acc.mul, %int.mid.wide
  %int.mid.k.next = add i64 %int.mid.load.k, 8
  br i1 %delayed.reduction, label %int.x86.mid.next, label %int.mid.legacy.next
int.mid.legacy.next:
  %int.mid.h.next = mul i32 %int.mid.load.h, 2487512833
  br label %int.mid.check

int.mid.done:
  %int.mid.acc.coef = mul <8 x i32> %int.mid.acc, <i32 1742810335, i32 887503681, i32 28629151, i32 923521, i32 29791, i32 961, i32 31, i32 1>
  %int.mid.sum = call i32 @llvm.vector.reduce.add.v8i32(<8 x i32> %int.mid.acc.coef)
  %int.mid.h.final = add i32 %int.mid.h, %int.mid.sum
  br label %int.tail
int.tail:
  %int.t = phi i64 [ %int.k.begin, %int.mid.select ], [ %int.mid.k, %int.mid.done ], [ %int.x86.final.k, %int.x86.reduce ], [ %int.w16.k, %int.x86.w16.reduce ], [ %int.t.next, %int.tail.body ]
  %int.t.h = phi i32 [ %int.h.begin, %int.mid.select ], [ %int.mid.h.final, %int.mid.done ], [ %int.x86.final.h, %int.x86.reduce ], [ %int.x86.w16.final, %int.x86.w16.reduce ], [ %int.t.h.next, %int.tail.body ]
  %int.pair.end = add i64 %int.count, -1
  %int.pair.more = icmp slt i64 %int.t, %int.pair.end
  br i1 %int.pair.more, label %int.tail.body, label %int.tail.last
int.tail.body:
  %int.pair0.off = add i64 %int.start, %int.t
  %int.pair0.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.pair0.off
  %int.pair0.e = load i32, ptr addrspace(1) %int.pair0.p, align 4
  %int.pair0.w = add i32 0, %int.pair0.e
  %int.pair1.index = add i64 %int.t, 1
  %int.pair1.off = add i64 %int.start, %int.pair1.index
  %int.pair1.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.pair1.off
  %int.pair1.e = load i32, ptr addrspace(1) %int.pair1.p, align 4
  %int.pair1.w = add i32 0, %int.pair1.e
  %int.pair.h = mul i32 %int.t.h, 961
  %int.pair.x = mul i32 %int.pair0.w, 31
  %int.pair.sum = add i32 %int.pair.h, %int.pair.x
  %int.t.h.next = add i32 %int.pair.sum, %int.pair1.w
  %int.t.next = add i64 %int.t, 2
  br label %int.tail
int.tail.last:
  %int.tail.more = icmp slt i64 %int.t, %int.count
  br i1 %int.tail.more, label %int.last.body, label %done
int.last.body:
  %int.last.off = add i64 %int.start, %int.t
  %int.last.p = getelementptr i32, ptr addrspace(1) %int.data, i64 %int.last.off
  %int.last.e = load i32, ptr addrspace(1) %int.last.p, align 4
  %int.last.w = add i32 0, %int.last.e
  %int.last.mul = mul i32 %int.t.h, 31
  %int.last.h = add i32 %int.last.mul, %int.last.w
  br label %done
done:
  %result = phi i32 [ %initialValue, %entry ], [ %boolean.t.h, %boolean.tail.last ], [ %boolean.last.h, %boolean.last.body ], [ %char.t.h, %char.tail.last ], [ %char.last.h, %char.last.body ], [ %byte.t.h, %byte.tail.last ], [ %byte.last.h, %byte.last.body ], [ %short.t.h, %short.tail.last ], [ %short.last.h, %short.last.body ], [ %int.t.h, %int.tail.last ], [ %int.last.h, %int.last.body ]
  ret i32 %result
}

; Data pointers retain address space 1 and are lowered with their callers
; before GC statepoint rewriting.
define private hotspotcc i32 @jeandle.string_compare_data(ptr addrspace(1) nocapture readonly %a, i32 %ac, ptr addrspace(1) nocapture readonly %b, i32 %bc, i1 %au, i1 %bu) noinline optnone "lower-phase"="1" #0 memory(argmem: read) {
entry:
  %less = icmp ult i32 %ac, %bc
  %n = select i1 %less, i32 %ac, i32 %bc
  %mixed = xor i1 %au, %bu
  ; Pointer identity implies equal code units only for the same encoding.
  %same.data.raw = icmp eq ptr addrspace(1) %a, %b
  ; Empty ranges need not dereference either input. Keep the identity branch
  ; defined even when an unused input pointer carries poison.
  %same.data = freeze i1 %same.data.raw
  %same.encoding = xor i1 %mixed, true
  %identical = and i1 %same.data, %same.encoding
  br i1 %identical, label %equal, label %first.check
first.check:
  %nonempty = icmp ne i32 %n, 0
  ; Short same-encoding inputs reach a small vector without reloading its
  ; first lane. Mixed encodings keep the cheap scalar first-character test.
  %first.long = icmp uge i32 %n, 16
  %first.use = or i1 %mixed, %first.long
  %check.first = and i1 %nonempty, %first.use
  br i1 %check.first, label %first, label %encoding.dispatch
first:
  ; Preserve the exact unsigned character difference before vector setup.
  %first.a = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %a, i32 0, i1 %au)
  %first.b = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %b, i32 0, i1 %bu)
  %first.diff = sub i32 %first.a, %first.b
  %first.equal = icmp eq i32 %first.diff, 0
  br i1 %first.equal, label %encoding.dispatch, label %first.different
first.different:
  ret i32 %first.diff
encoding.dispatch:
  %utf16 = or i1 %au, %bu
  %avx512 = load i1, ptr @VM_Version.string_vector_512bit
  br i1 %utf16, label %wide.dispatch, label %latin.dispatch
latin.dispatch:
  %blocks64 = lshr i32 %n, 6
  %fits64 = icmp ne i32 %blocks64, 0
  %use64 = and i1 %avx512, %fits64
  br i1 %use64, label %latin64.load, label %latin32.check
latin64.load:
  %block64 = phi i32 [ 0, %latin.dispatch ], [ %next64, %latin64.advance ]
  %latin64.pos = shl i32 %block64, 6
  %latin64.off = zext i32 %latin64.pos to i64
  %latin64.ap = getelementptr i8, ptr addrspace(1) %a, i64 %latin64.off
  %latin64.bp = getelementptr i8, ptr addrspace(1) %b, i64 %latin64.off
  %latin64.va = load <64 x i8>, ptr addrspace(1) %latin64.ap, align 1
  %latin64.vb = load <64 x i8>, ptr addrspace(1) %latin64.bp, align 1
  %latin64.neq = icmp ne <64 x i8> %latin64.va, %latin64.vb
  %latin64.bits = bitcast <64 x i1> %latin64.neq to i64
  %latin64.any = icmp ne i64 %latin64.bits, 0
  br i1 %latin64.any, label %latin64.diff, label %latin64.advance
latin64.diff:
  ; Reload the mismatching bytes as scalars instead of extracting from the
  ; vector: a variable-lane extractelement forces the whole vector through
  ; the stack, whose store-to-load forwarding stalls on mid-block lanes. The
  ; bytes are in the same cache lines the window loads just touched.
  %latin64.lane = call hotspotcc i32 @jeandle.string_first_lane64(<64 x i1> %latin64.neq)
  %latin64.mismatch = add i32 %latin64.pos, %latin64.lane
  %latin64.mismatch64 = zext i32 %latin64.mismatch to i64
  %latin64.ca.ptr = getelementptr i8, ptr addrspace(1) %a, i64 %latin64.mismatch64
  %latin64.cb.ptr = getelementptr i8, ptr addrspace(1) %b, i64 %latin64.mismatch64
  %latin64.ca8 = load i8, ptr addrspace(1) %latin64.ca.ptr, align 1
  %latin64.cb8 = load i8, ptr addrspace(1) %latin64.cb.ptr, align 1
  %latin64.ca = zext i8 %latin64.ca8 to i32
  %latin64.cb = zext i8 %latin64.cb8 to i32
  %latin64.result = sub i32 %latin64.ca, %latin64.cb
  ret i32 %latin64.result
latin64.advance:
  %next64 = add nuw i32 %block64, 1
  %more64 = icmp ne i32 %next64, %blocks64
  br i1 %more64, label %latin64.load, label %latin32.check
latin32.check:
  %end64 = and i32 %n, -64
  %tail64 = and i32 %n, 63
  %base32 = select i1 %avx512, i32 %end64, i32 0
  %len32 = select i1 %avx512, i32 %tail64, i32 %n
  %blocks32 = lshr i32 %len32, 5
  %fits32 = icmp ne i32 %blocks32, 0
  br i1 %fits32, label %latin.load, label %after32
latin.load:
  %block32 = phi i32 [ 0, %latin32.check ], [ %next32, %latin.advance ]
  %off32 = shl i32 %block32, 5
  %latin.pos = add i32 %base32, %off32
  %latin.offset = zext i32 %latin.pos to i64
  %latin.ap = getelementptr i8, ptr addrspace(1) %a, i64 %latin.offset
  %latin.bp = getelementptr i8, ptr addrspace(1) %b, i64 %latin.offset
  %latin.a = load <32 x i8>, ptr addrspace(1) %latin.ap, align 1
  %latin.b = load <32 x i8>, ptr addrspace(1) %latin.bp, align 1
  %latin.neq = icmp ne <32 x i8> %latin.a, %latin.b
  %latin.bits = bitcast <32 x i1> %latin.neq to i32
  %latin.any = icmp ne i32 %latin.bits, 0
  br i1 %latin.any, label %latin.diff, label %latin.advance
latin.diff:
  ; Scalar reload at the mismatch index; see latin64.diff for the rationale.
  %latin.lane = call hotspotcc i32 @jeandle.string_first_lane32(<32 x i1> %latin.neq)
  %latin.mismatch = add i32 %latin.pos, %latin.lane
  %latin.mismatch64 = zext i32 %latin.mismatch to i64
  %latin.ca.ptr = getelementptr i8, ptr addrspace(1) %a, i64 %latin.mismatch64
  %latin.cb.ptr = getelementptr i8, ptr addrspace(1) %b, i64 %latin.mismatch64
  %latin.ca8 = load i8, ptr addrspace(1) %latin.ca.ptr, align 1
  %latin.cb8 = load i8, ptr addrspace(1) %latin.cb.ptr, align 1
  %latin.ca = zext i8 %latin.ca8 to i32
  %latin.cb = zext i8 %latin.cb8 to i32
  %latin.result = sub i32 %latin.ca, %latin.cb
  ret i32 %latin.result
latin.advance:
  %next32 = add nuw i32 %block32, 1
  %more32 = icmp ne i32 %next32, %blocks32
  br i1 %more32, label %latin.load, label %after32
wide.dispatch:
  %wide.blocks = lshr i32 %n, 5
  %wide.fits = icmp ne i32 %wide.blocks, 0
  %wide.use = and i1 %avx512, %wide.fits
  br i1 %wide.use, label %vw32.a.select, label %vector.check
vw32.a.select:
  %vw32.block = phi i32 [ 0, %wide.dispatch ], [ %vw32.next, %vw32.repeat ]
  %vw32.pos = shl i32 %vw32.block, 5
  br i1 %au, label %vw32.a.wide, label %vw32.a.narrow
vw32.a.wide:
  %vw32.ap = getelementptr i16, ptr addrspace(1) %a, i32 %vw32.pos
  %vw32.aw = load <32 x i16>, ptr addrspace(1) %vw32.ap, align 1
  br label %vw32.a.done
vw32.a.narrow:
  %vw32.aq = getelementptr i8, ptr addrspace(1) %a, i32 %vw32.pos
  %vw32.ab = load <32 x i8>, ptr addrspace(1) %vw32.aq, align 1
  %vw32.az = zext <32 x i8> %vw32.ab to <32 x i16>
  br label %vw32.a.done
vw32.a.done:
  %vw32.av = phi <32 x i16> [ %vw32.aw, %vw32.a.wide ], [ %vw32.az, %vw32.a.narrow ]
  br i1 %bu, label %vw32.b.wide, label %vw32.b.narrow
vw32.b.wide:
  %vw32.bp = getelementptr i16, ptr addrspace(1) %b, i32 %vw32.pos
  %vw32.bw = load <32 x i16>, ptr addrspace(1) %vw32.bp, align 1
  br label %vw32.cmp
vw32.b.narrow:
  %vw32.bq = getelementptr i8, ptr addrspace(1) %b, i32 %vw32.pos
  %vw32.bb = load <32 x i8>, ptr addrspace(1) %vw32.bq, align 1
  %vw32.bz = zext <32 x i8> %vw32.bb to <32 x i16>
  br label %vw32.cmp
vw32.cmp:
  %vw32.bv = phi <32 x i16> [ %vw32.bw, %vw32.b.wide ], [ %vw32.bz, %vw32.b.narrow ]
  %vw32.ne = icmp ne <32 x i16> %vw32.av, %vw32.bv
  %vw32.bits = bitcast <32 x i1> %vw32.ne to i32
  %vw32.any = icmp ne i32 %vw32.bits, 0
  br i1 %vw32.any, label %vw32.diff, label %vw32.repeat
vw32.diff:
  ; Scalar reload at the mismatch index; see latin64.diff for the rationale.
  ; load_char widens Latin1 lanes the same way the vector compare did.
  %vw32.lane = call hotspotcc i32 @jeandle.string_first_lane32(<32 x i1> %vw32.ne)
  %vw32.mismatch = add i32 %vw32.pos, %vw32.lane
  %vw32.ca = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %a, i32 %vw32.mismatch, i1 %au)
  %vw32.cb = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %b, i32 %vw32.mismatch, i1 %bu)
  %vw32.value = sub i32 %vw32.ca, %vw32.cb
  ret i32 %vw32.value
vw32.repeat:
  %vw32.next = add nuw i32 %vw32.block, 1
  %vw32.more = icmp ne i32 %vw32.next, %wide.blocks
  br i1 %vw32.more, label %vw32.a.select, label %after32
after32:
  %end32 = and i32 %n, -32
  %tail32 = and i32 %n, 31
  br label %vector.check
vector.check:
  %base16 = phi i32 [ %end32, %after32 ], [ 0, %wide.dispatch ]
  %len16 = phi i32 [ %tail32, %after32 ], [ %n, %wide.dispatch ]
  %blocks16 = lshr i32 %len16, 4
  %fits16 = icmp ne i32 %blocks16, 0
  br i1 %fits16, label %vector.load, label %narrow.check
narrow.check:
  %pos = and i32 %n, -16
  %remaining = and i32 %n, 15
  %has8 = icmp uge i32 %remaining, 8
  br i1 %has8, label %n8.a.select, label %narrow.check4
n8.a.select:
  br i1 %au, label %n8.a.wide, label %n8.a.narrow
n8.a.wide:
  %n8.ap = getelementptr i16, ptr addrspace(1) %a, i32 %pos
  %n8.aw = load <8 x i16>, ptr addrspace(1) %n8.ap, align 2
  br label %n8.a.done
n8.a.narrow:
  %n8.aq = getelementptr i8, ptr addrspace(1) %a, i32 %pos
  %n8.ab = load <8 x i8>, ptr addrspace(1) %n8.aq, align 1
  %n8.az = zext <8 x i8> %n8.ab to <8 x i16>
  br label %n8.a.done
n8.a.done:
  %n8.av = phi <8 x i16> [ %n8.aw, %n8.a.wide ], [ %n8.az, %n8.a.narrow ]
  br i1 %bu, label %n8.b.wide, label %n8.b.narrow
n8.b.wide:
  %n8.bp = getelementptr i16, ptr addrspace(1) %b, i32 %pos
  %n8.bw = load <8 x i16>, ptr addrspace(1) %n8.bp, align 2
  br label %n8.cmp
n8.b.narrow:
  %n8.bq = getelementptr i8, ptr addrspace(1) %b, i32 %pos
  %n8.bb = load <8 x i8>, ptr addrspace(1) %n8.bq, align 1
  %n8.bz = zext <8 x i8> %n8.bb to <8 x i16>
  br label %n8.cmp
n8.cmp:
  %n8.bv = phi <8 x i16> [ %n8.bw, %n8.b.wide ], [ %n8.bz, %n8.b.narrow ]
  %n8.ne = icmp ne <8 x i16> %n8.av, %n8.bv
  %n8.bits = bitcast <8 x i1> %n8.ne to i8
  %n8.any = icmp ne i8 %n8.bits, 0
  %pos8.done = add i32 %pos, 8
  br i1 %n8.any, label %n8.diff, label %narrow.check4
n8.diff:
  %n8.little = icmp eq i8 bitcast (<8 x i1> <i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i8), 1
  %n8.reverse = call i8 @llvm.bitreverse.i8(i8 %n8.bits)
  %n8.ordered = select i1 %n8.little, i8 %n8.bits, i8 %n8.reverse
  %n8.lane8 = call i8 @llvm.cttz.i8(i8 %n8.ordered, i1 true)
  %n8.lane = zext i8 %n8.lane8 to i32
  %n8.mismatch = add i32 %pos, %n8.lane
  %n8.ca32 = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %a, i32 %n8.mismatch, i1 %au)
  %n8.cb32 = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %b, i32 %n8.mismatch, i1 %bu)
  %n8.value = sub i32 %n8.ca32, %n8.cb32
  ret i32 %n8.value
narrow.check4:
  %pos4v = phi i32 [ %pos, %narrow.check ], [ %pos8.done, %n8.cmp ]
  %rem4 = sub i32 %n, %pos4v
  %has4 = icmp uge i32 %rem4, 4
  br i1 %has4, label %n4.a.select, label %tail.check
n4.a.select:
  br i1 %au, label %n4.a.wide, label %n4.a.narrow
n4.a.wide:
  %n4.ap = getelementptr i16, ptr addrspace(1) %a, i32 %pos4v
  %n4.aw = load <4 x i16>, ptr addrspace(1) %n4.ap, align 2
  br label %n4.a.done
n4.a.narrow:
  %n4.aq = getelementptr i8, ptr addrspace(1) %a, i32 %pos4v
  %n4.ab = load <4 x i8>, ptr addrspace(1) %n4.aq, align 1
  %n4.az = zext <4 x i8> %n4.ab to <4 x i16>
  br label %n4.a.done
n4.a.done:
  %n4.av = phi <4 x i16> [ %n4.aw, %n4.a.wide ], [ %n4.az, %n4.a.narrow ]
  br i1 %bu, label %n4.b.wide, label %n4.b.narrow
n4.b.wide:
  %n4.bp = getelementptr i16, ptr addrspace(1) %b, i32 %pos4v
  %n4.bw = load <4 x i16>, ptr addrspace(1) %n4.bp, align 2
  br label %n4.cmp
n4.b.narrow:
  %n4.bq = getelementptr i8, ptr addrspace(1) %b, i32 %pos4v
  %n4.bb = load <4 x i8>, ptr addrspace(1) %n4.bq, align 1
  %n4.bz = zext <4 x i8> %n4.bb to <4 x i16>
  br label %n4.cmp
n4.cmp:
  %n4.bv = phi <4 x i16> [ %n4.bw, %n4.b.wide ], [ %n4.bz, %n4.b.narrow ]
  ; Four code units fit one integer. Locate the first differing unit directly
  ; from the integer XOR, without transferring a vector predicate mask.
  %n4.packed.a = bitcast <4 x i16> %n4.av to i64
  %n4.packed.b = bitcast <4 x i16> %n4.bv to i64
  %n4.xor = xor i64 %n4.packed.a, %n4.packed.b
  %n4.any = icmp ne i64 %n4.xor, 0
  br i1 %n4.any, label %n4.diff, label %n4.equal
n4.diff:
  %n4.little = icmp eq i4 bitcast (<4 x i1> <i1 true, i1 false, i1 false, i1 false> to i4), 1
  %n4.trailing = call i64 @llvm.cttz.i64(i64 %n4.xor, i1 true)
  %n4.leading = call i64 @llvm.ctlz.i64(i64 %n4.xor, i1 true)
  %n4.first.bit = select i1 %n4.little, i64 %n4.trailing, i64 %n4.leading
  %n4.lane.shift = and i64 %n4.first.bit, -16
  %n4.reverse.shift = sub i64 48, %n4.lane.shift
  %n4.shift = select i1 %n4.little, i64 %n4.lane.shift, i64 %n4.reverse.shift
  %n4.shifted.a = lshr i64 %n4.packed.a, %n4.shift
  %n4.shifted.b = lshr i64 %n4.packed.b, %n4.shift
  %n4.ca = trunc i64 %n4.shifted.a to i16
  %n4.cb = trunc i64 %n4.shifted.b to i16
  %n4.ca32 = zext i16 %n4.ca to i32
  %n4.cb32 = zext i16 %n4.cb to i32
  %n4.value = sub i32 %n4.ca32, %n4.cb32
  ret i32 %n4.value
n4.equal:
  br label %tail.check
vector.load:
  %block16 = phi i32 [ 0, %vector.check ], [ %next16, %vector.next ]
  %off16 = shl i32 %block16, 4
  %vpos = add i32 %base16, %off16
  %va = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %a, i32 %vpos, i1 %au)
  %vb = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %b, i32 %vpos, i1 %bu)
  %neq = icmp ne <16 x i16> %va, %vb
  %any = call i1 @llvm.vector.reduce.or.v16i1(<16 x i1> %neq)
  br i1 %any, label %vector.diff, label %vector.next
vector.diff:
  ; Scalar reload at the mismatch index; see latin64.diff for the rationale.
  ; load_char widens Latin1 lanes the same way the vector compare did.
  %lane = call hotspotcc i32 @jeandle.string_first_lane(<16 x i1> %neq)
  %mismatch = add i32 %vpos, %lane
  %ca.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %a, i32 %mismatch, i1 %au)
  %cb.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %b, i32 %mismatch, i1 %bu)
  %diff = sub i32 %ca.char, %cb.char
  ret i32 %diff
vector.next:
  %next16 = add nuw i32 %block16, 1
  %more16 = icmp ne i32 %next16, %blocks16
  br i1 %more16, label %vector.load, label %narrow.check
tail.check:
  %tail.base = and i32 %n, -4
  %tail.count = and i32 %n, 3
  %has.tail = icmp ne i32 %tail.count, 0
  br i1 %has.tail, label %tail.load, label %equal
tail.load:
  %tail.index = phi i32 [ 0, %tail.check ], [ %tail.next.index, %tail.next ]
  %i = add i32 %tail.base, %tail.index
  %a.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %a, i32 %i, i1 %au)
  %b.char = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %b, i32 %i, i1 %bu)
  %chars.eq = icmp eq i32 %a.char, %b.char
  br i1 %chars.eq, label %tail.next, label %tail.diff
tail.diff:
  %scalar.diff = sub i32 %a.char, %b.char
  ret i32 %scalar.diff
tail.next:
  %tail.next.index = add nuw i32 %tail.index, 1
  %more = icmp ult i32 %tail.next.index, %tail.count
  br i1 %more, label %tail.load, label %equal
equal:
  %length.diff = sub i32 %ac, %bc
  ret i32 %length.diff
}

; Candidate confirmation needs equality only. Widen Latin1 lanes before
; comparing so a UTF16 high-byte mismatch cannot be mistaken for a match.
define private hotspotcc i1 @jeandle.string_region_equals_ul(ptr addrspace(1) %src, ptr addrspace(1) %tgt, i32 %count) noinline optnone "lower-phase"="1" nounwind "jeandle.not-guaranteed-safepoint" {
entry:
  br label %wide.check
wide.check:
  %pos = phi i32 [ 0, %entry ], [ %next32, %wide32.next ], [ %next16, %wide16.next ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %remaining = sub i32 %count, %pos
  %has16 = icmp uge i32 %remaining, 16
  br i1 %has16, label %wide.dispatch, label %narrow8.check
wide.dispatch:
  %avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %has32 = icmp uge i32 %remaining, 32
  %use32 = and i1 %avx512, %has32
  br i1 %use32, label %wide32.load, label %wide16.load
wide32.load:
  %wide32.sp = getelementptr i16, ptr addrspace(1) %src, i32 %pos
  %wide32.tp = getelementptr i8, ptr addrspace(1) %tgt, i32 %pos
  %wide32.sv = load <32 x i16>, ptr addrspace(1) %wide32.sp, align 1
  %wide32.tv = load <32 x i8>, ptr addrspace(1) %wide32.tp, align 1
  %wide32.tz = zext <32 x i8> %wide32.tv to <32 x i16>
  %wide32.ne = icmp ne <32 x i16> %wide32.sv, %wide32.tz
  %wide32.bits = bitcast <32 x i1> %wide32.ne to i32
  %wide32.different = icmp ne i32 %wide32.bits, 0
  br i1 %wide32.different, label %different, label %wide32.next
wide32.next:
  %next32 = add i32 %pos, 32
  br label %wide.check
wide16.load:
  %wide16.sp = getelementptr i16, ptr addrspace(1) %src, i32 %pos
  %wide16.tp = getelementptr i8, ptr addrspace(1) %tgt, i32 %pos
  %wide16.sv = load <16 x i16>, ptr addrspace(1) %wide16.sp, align 1
  %wide16.tv = load <16 x i8>, ptr addrspace(1) %wide16.tp, align 1
  %wide16.tz = zext <16 x i8> %wide16.tv to <16 x i16>
  %wide16.ne = icmp ne <16 x i16> %wide16.sv, %wide16.tz
  %wide16.bits = bitcast <16 x i1> %wide16.ne to i16
  %wide16.different = icmp ne i16 %wide16.bits, 0
  br i1 %wide16.different, label %different, label %wide16.next
wide16.next:
  %next16 = add i32 %pos, 16
  br label %wide.check
narrow8.check:
  %has8 = icmp uge i32 %remaining, 8
  br i1 %has8, label %narrow8.load, label %narrow4.check
narrow8.load:
  %narrow8.sp = getelementptr i16, ptr addrspace(1) %src, i32 %pos
  %narrow8.tp = getelementptr i8, ptr addrspace(1) %tgt, i32 %pos
  %narrow8.sv = load <8 x i16>, ptr addrspace(1) %narrow8.sp, align 1
  %narrow8.tv = load <8 x i8>, ptr addrspace(1) %narrow8.tp, align 1
  %narrow8.tz = zext <8 x i8> %narrow8.tv to <8 x i16>
  %narrow8.ne = icmp ne <8 x i16> %narrow8.sv, %narrow8.tz
  %narrow8.bits = bitcast <8 x i1> %narrow8.ne to i8
  %narrow8.different = icmp ne i8 %narrow8.bits, 0
  br i1 %narrow8.different, label %different, label %narrow8.next
narrow8.next:
  %next8 = add i32 %pos, 8
  br label %narrow4.check
narrow4.check:
  %pos4 = phi i32 [ %pos, %narrow8.check ], [ %next8, %narrow8.next ]
  %remaining4 = sub i32 %count, %pos4
  %has4 = icmp uge i32 %remaining4, 4
  br i1 %has4, label %narrow4.load, label %tail.check
narrow4.load:
  %narrow4.sp = getelementptr i16, ptr addrspace(1) %src, i32 %pos4
  %narrow4.tp = getelementptr i8, ptr addrspace(1) %tgt, i32 %pos4
  %narrow4.sv = load <4 x i16>, ptr addrspace(1) %narrow4.sp, align 1
  %narrow4.tv = load <4 x i8>, ptr addrspace(1) %narrow4.tp, align 1
  %narrow4.tz = zext <4 x i8> %narrow4.tv to <4 x i16>
  %narrow4.ne = icmp ne <4 x i16> %narrow4.sv, %narrow4.tz
  %narrow4.bits = bitcast <4 x i1> %narrow4.ne to i4
  %narrow4.different = icmp ne i4 %narrow4.bits, 0
  br i1 %narrow4.different, label %different, label %narrow4.next
narrow4.next:
  %next4 = add i32 %pos4, 4
  br label %tail.check
tail.check:
  %i = phi i32 [ %pos4, %narrow4.check ], [ %next4, %narrow4.next ], [ %next, %tail.next ]
  %more = icmp ult i32 %i, %count
  br i1 %more, label %tail.load, label %equal
tail.load:
  %sc = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %src, i32 %i, i1 true)
  %tc = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %tgt, i32 %i, i1 false)
  %same = icmp eq i32 %sc, %tc
  br i1 %same, label %tail.next, label %different
tail.next:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %next = add i32 %i, 1
  br label %tail.check
equal:
  ret i1 true
different:
  ret i1 false
}

define private hotspotcc i32 @jeandle.string_find_char(ptr addrspace(1) %data, i32 %ch, i32 %from, i32 %max, i1 %utf16) noinline optnone "lower-phase"="1" nounwind "jeandle.not-guaranteed-safepoint" {
entry:
  %not.char = icmp ugt i32 %ch, 65535
  %invalid = and i1 %utf16, %not.char
  br i1 %invalid, label %miss, label %prepare
prepare:
  %byte = and i32 %ch, 255
  %value = select i1 %utf16, i32 %ch, i32 %byte
  ; The vector-only preheader keeps broadcasts out of short scalar searches.
  %initial.left = sub i32 %max, %from
  %minimum.width = select i1 %utf16, i32 8, i32 16
  %initial.vector = icmp sge i32 %initial.left, %minimum.width
  br i1 %initial.vector, label %vector.prepare, label %tail.check
vector.prepare:
  ; Valid nonnegative positions fit a full block through these inclusive bounds.
  %last.full32 = sub i32 %max, 32
  %last.full16 = sub i32 %max, 16
  %c = trunc i32 %value to i16
  %ins = insertelement <16 x i16> poison, i16 %c, i32 0
  %splat = shufflevector <16 x i16> %ins, <16 x i16> poison, <16 x i32> zeroinitializer
  %byte.char = trunc i32 %byte to i8
  %byte.ins = insertelement <32 x i8> poison, i8 %byte.char, i32 0
  %byte.splat = shufflevector <32 x i8> %byte.ins, <32 x i8> poison, <32 x i32> zeroinitializer
  %byte16.ins = insertelement <16 x i8> poison, i8 %byte.char, i32 0
  %byte16.splat = shufflevector <16 x i8> %byte16.ins, <16 x i8> poison, <16 x i32> zeroinitializer
  br i1 %utf16, label %vector.check, label %latin.check
latin.check:
  %latin.pos = phi i32 [ %from, %vector.prepare ], [ %latin.next, %latin.next.block ], [ %latin64.next, %latin64.next.block ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %latin.avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %last.full64 = sub i32 %max, 64
  %latin.fits64 = icmp sle i32 %latin.pos, %last.full64
  %latin.use64 = and i1 %latin.avx512, %latin.fits64
  br i1 %latin.use64, label %latin64.load, label %latin.check32
latin.check32:
  %latin.wide = icmp sle i32 %latin.pos, %last.full32
  br i1 %latin.wide, label %latin.load, label %vector.check
latin64.load:
  %latin64.off = zext i32 %latin.pos to i64
  %latin64.ptr = getelementptr i8, ptr addrspace(1) %data, i64 %latin64.off
  %latin64.v = load <64 x i8>, ptr addrspace(1) %latin64.ptr, align 1
  %latin64.splat.ins = insertelement <64 x i8> poison, i8 %byte.char, i32 0
  %latin64.splat = shufflevector <64 x i8> %latin64.splat.ins, <64 x i8> poison, <64 x i32> zeroinitializer
  %latin64.matches = icmp eq <64 x i8> %latin64.v, %latin64.splat
  %latin64.bits = bitcast <64 x i1> %latin64.matches to i64
  %latin64.any = icmp ne i64 %latin64.bits, 0
  br i1 %latin64.any, label %latin64.hit, label %latin64.next.block
latin64.hit:
  %latin64.lane = call hotspotcc i32 @jeandle.string_first_lane64(<64 x i1> %latin64.matches)
  %latin64.result = add i32 %latin.pos, %latin64.lane
  ret i32 %latin64.result
latin64.next.block:
  %latin64.next = add i32 %latin.pos, 64
  br label %latin.check
latin.load:
  %latin.offset = zext i32 %latin.pos to i64
  %latin.ptr = getelementptr i8, ptr addrspace(1) %data, i64 %latin.offset
  %latin.v = load <32 x i8>, ptr addrspace(1) %latin.ptr, align 1
  %latin.matches = icmp eq <32 x i8> %latin.v, %byte.splat
  ; FIXME: Upstream AArch64 LLVM vectorToScalarBitmask corrupts v16i8 masks
  ; with Neon disabled, losing bits 8-15 in each chunk. This bitcast and the
  ; string_first_lane* bitcasts can miss matches or return incorrect indices.
  ; See https://github.com/llvm/llvm-project/issues/238712.
  %latin.bits = bitcast <32 x i1> %latin.matches to i32
  %latin.any = icmp ne i32 %latin.bits, 0
  br i1 %latin.any, label %latin.hit, label %latin.next.block
latin.hit:
  %latin.lane = call hotspotcc i32 @jeandle.string_first_lane32(<32 x i1> %latin.matches)
  %latin.result = add i32 %latin.pos, %latin.lane
  ret i32 %latin.result
latin.next.block:
  %latin.next = add i32 %latin.pos, 32
  br label %latin.check
vector.check:
  %pos = phi i32 [ %from, %vector.prepare ], [ %latin.pos, %latin.check32 ], [ %next, %vector.next ], [ %vw32.pos.next, %vw32.next ]
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %wide = icmp sle i32 %pos, %last.full16
  br i1 %wide, label %vector.dispatch, label %narrow.check
vector.dispatch:
  %vw32.avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %vw32.last.full32 = sub i32 %max, 32
  %vw32.fits = icmp sle i32 %pos, %vw32.last.full32
  ; The 32-lane helper loads 16-bit units, so only the UTF16 scan may use it;
  ; Latin1 already has its own 64/32/16-byte tiering above.
  %vw32.eligible = and i1 %utf16, %vw32.fits
  %vw32.use = and i1 %vw32.avx512, %vw32.eligible
  br i1 %vw32.use, label %vw32.load, label %vw16.dispatch
vw16.dispatch:
  br i1 %utf16, label %vector.load, label %latin16.load
vw32.load:
  %vw32.splat.ins = insertelement <32 x i16> poison, i16 %c, i32 0
  %vw32.splat = shufflevector <32 x i16> %vw32.splat.ins, <32 x i16> poison, <32 x i32> zeroinitializer
  %vw32.pos64 = zext i32 %pos to i64
  %vw32.ptr = getelementptr i16, ptr addrspace(1) %data, i64 %vw32.pos64
  %vw32.v = load <32 x i16>, ptr addrspace(1) %vw32.ptr, align 1
  %vw32.eq = icmp eq <32 x i16> %vw32.v, %vw32.splat
  %vw32.any = call i1 @llvm.vector.reduce.or.v32i1(<32 x i1> %vw32.eq)
  br i1 %vw32.any, label %vw32.hit, label %vw32.next
vw32.hit:
  %vw32.lane = call hotspotcc i32 @jeandle.string_first_lane32(<32 x i1> %vw32.eq)
  %vw32.result = add i32 %pos, %vw32.lane
  ret i32 %vw32.result
vw32.next:
  %vw32.pos.next = add i32 %pos, 32
  br label %vector.check
latin16.load:
  %latin16.offset = zext i32 %pos to i64
  %latin16.ptr = getelementptr i8, ptr addrspace(1) %data, i64 %latin16.offset
  %latin16.v = load <16 x i8>, ptr addrspace(1) %latin16.ptr, align 1
  %latin16.eq = icmp eq <16 x i8> %latin16.v, %byte16.splat
  br label %vector.matches
vector.load:
  %v = call hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) %data, i32 %pos, i1 %utf16)
  %word.eq = icmp eq <16 x i16> %v, %splat
  br label %vector.matches
vector.matches:
  %eq = phi <16 x i1> [ %latin16.eq, %latin16.load ], [ %word.eq, %vector.load ]
  %any = call i1 @llvm.vector.reduce.or.v16i1(<16 x i1> %eq)
  br i1 %any, label %vector.hit, label %vector.next
vector.hit:
  %lane = call hotspotcc i32 @jeandle.string_first_lane(<16 x i1> %eq)
  %result = add i32 %pos, %lane
  ret i32 %result
vector.next:
  %next = add i32 %pos, 16
  br label %vector.check
narrow.check:
  ; Only UTF16 may read eight words; Latin1 already has byte-vector tiers.
  %last.full8 = sub i32 %max, 8
  %fits8 = icmp sle i32 %pos, %last.full8
  %use8 = and i1 %utf16, %fits8
  br i1 %use8, label %narrow.load, label %tail.check
narrow.load:
  %n8.offset = zext i32 %pos to i64
  %n8.ptr = getelementptr i16, ptr addrspace(1) %data, i64 %n8.offset
  %n8.v = load <8 x i16>, ptr addrspace(1) %n8.ptr, align 1
  %n8.ins = insertelement <8 x i16> poison, i16 %c, i32 0
  %n8.splat = shufflevector <8 x i16> %n8.ins, <8 x i16> poison, <8 x i32> zeroinitializer
  %n8.eq = icmp eq <8 x i16> %n8.v, %n8.splat
  %n8.bits = bitcast <8 x i1> %n8.eq to i8
  %n8.any = icmp ne i8 %n8.bits, 0
  br i1 %n8.any, label %narrow.hit, label %narrow.next
narrow.hit:
  %n8.little = icmp eq i8 bitcast (<8 x i1> <i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i8), 1
  %n8.reverse = call i8 @llvm.bitreverse.i8(i8 %n8.bits)
  %n8.ordered = select i1 %n8.little, i8 %n8.bits, i8 %n8.reverse
  %n8.lane8 = call i8 @llvm.cttz.i8(i8 %n8.ordered, i1 true)
  %n8.lane = zext i8 %n8.lane8 to i32
  %n8.result = add i32 %pos, %n8.lane
  ret i32 %n8.result
narrow.next:
  %n8.next = add i32 %pos, 8
  br label %tail.check
tail.check:
  %i = phi i32 [ %from, %prepare ], [ %pos, %narrow.check ], [ %n8.next, %narrow.next ], [ %i.next, %tail.next ]
  %more = icmp slt i32 %i, %max
  br i1 %more, label %tail.load, label %miss
tail.load:
  %x = call hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) %data, i32 %i, i1 %utf16)
  %same = icmp eq i32 %x, %value
  br i1 %same, label %tail.hit, label %tail.next
tail.hit:
  ret i32 %i
tail.next:
  call hotspotcc void @jeandle.safepoint_poll() [ "deopt"() ]
  %i.next = add i32 %i, 1
  br label %tail.check
miss:
  ret i32 -1
}

define private hotspotcc <16 x i16> @jeandle.string_load_vector(ptr addrspace(1) nocapture readonly %data, i32 %pos, i1 %utf16) noinline optnone "lower-phase"="1" #0 memory(argmem: read) {
entry:
  %offset = zext i32 %pos to i64
  br i1 %utf16, label %wide, label %narrow
wide:
  %up = getelementptr i16, ptr addrspace(1) %data, i64 %offset
  %uv = load <16 x i16>, ptr addrspace(1) %up, align 2
  ret <16 x i16> %uv
narrow:
  %lp = getelementptr i8, ptr addrspace(1) %data, i64 %offset
  %lv = load <16 x i8>, ptr addrspace(1) %lp, align 1
  %widened = zext <16 x i8> %lv to <16 x i16>
  ret <16 x i16> %widened
}

define private hotspotcc i32 @jeandle.string_load_char(ptr addrspace(1) nocapture readonly %data, i32 %pos, i1 %utf16) noinline optnone "lower-phase"="1" #0 memory(argmem: read) {
entry:
  %offset = zext i32 %pos to i64
  br i1 %utf16, label %wide, label %narrow
wide:
  %up = getelementptr i16, ptr addrspace(1) %data, i64 %offset
  %uc = load atomic i16, ptr addrspace(1) %up unordered, align 2
  %u32 = zext i16 %uc to i32
  ret i32 %u32
narrow:
  %lp = getelementptr i8, ptr addrspace(1) %data, i64 %offset
  %lc = load atomic i8, ptr addrspace(1) %lp unordered, align 1
  %l32 = zext i8 %lc to i32
  ret i32 %l32
}

; A constant lane-zero predicate identifies the target's bitcast lane order.
; Constant folding selects cttz on little-endian layouts and ctlz on big-endian
; layouts, without a runtime test. Every caller proves the mask is nonzero.
define private hotspotcc i32 @jeandle.string_first_lane(<16 x i1> %mask) noinline optnone "lower-phase"="1" #0 memory(none) {
entry:
  %bits = bitcast <16 x i1> %mask to i16
  %little = icmp eq i16 bitcast (<16 x i1> <i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i16), 1
  %low = call i16 @llvm.cttz.i16(i16 %bits, i1 true)
  %high = call i16 @llvm.ctlz.i16(i16 %bits, i1 true)
  %first = select i1 %little, i16 %low, i16 %high
  %result = zext i16 %first to i32
  ret i32 %result
}

define private hotspotcc i32 @jeandle.string_first_lane32(<32 x i1> %mask) noinline optnone "lower-phase"="1" #0 memory(none) {
entry:
  %bits = bitcast <32 x i1> %mask to i32
  %little = icmp eq i32 bitcast (<32 x i1> <
      i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i32), 1
  %low = call i32 @llvm.cttz.i32(i32 %bits, i1 true)
  %high = call i32 @llvm.ctlz.i32(i32 %bits, i1 true)
  %first = select i1 %little, i32 %low, i32 %high
  ret i32 %first
}

define private hotspotcc i32 @jeandle.string_first_lane64(<64 x i1> %mask) noinline optnone "lower-phase"="1" #0 memory(none) {
entry:
  %bits = bitcast <64 x i1> %mask to i64
  %little = icmp eq i64 bitcast (<64 x i1> <
      i1 true, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false,
      i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false, i1 false> to i64), 1
  %low = call i64 @llvm.cttz.i64(i64 %bits, i1 true)
  %high = call i64 @llvm.ctlz.i64(i64 %bits, i1 true)
  %first = select i1 %little, i64 %low, i64 %high
  %result = trunc i64 %first to i32
  ret i32 %result
}

declare i1 @llvm.vector.reduce.or.v16i1(<16 x i1>)
declare i1 @llvm.vector.reduce.or.v32i1(<32 x i1>)
declare i32 @llvm.vector.reduce.add.v4i32(<4 x i32>)
declare i32 @llvm.vector.reduce.add.v8i32(<8 x i32>)
declare i32 @llvm.vector.reduce.add.v16i32(<16 x i32>)
declare i8 @llvm.bitreverse.i8(i8)
declare i4 @llvm.bitreverse.i4(i4)
declare i64 @llvm.bitreverse.i64(i64)
declare i16 @llvm.bitreverse.i16(i16)
declare i32 @llvm.bitreverse.i32(i32)
declare i64 @llvm.cttz.i64(i64, i1 immarg)
declare i64 @llvm.ctlz.i64(i64, i1 immarg)
declare i16 @llvm.cttz.i16(i16, i1 immarg)
declare i16 @llvm.ctlz.i16(i16, i1 immarg)
declare i32 @llvm.cttz.i32(i32, i1 immarg)
declare i32 @llvm.ctlz.i32(i32, i1 immarg)
declare i8 @llvm.cttz.i8(i8, i1 immarg)
declare i4 @llvm.cttz.i4(i4, i1 immarg)
declare void @llvm.memcpy.p1.p1.i64(ptr addrspace(1) noalias nocapture writeonly, ptr addrspace(1) noalias nocapture readonly, i64, i1 immarg)

; =============================================================================
; jeandle.memcmp - Vectorized bcmp-Style Equality Check
; =============================================================================
;
; Purpose:
;   Provides an always-present, local definition for the memcmp symbol used
;   by array equality.
;
; Semantics (bcmp, not memcmp):
;   Returns 0 when the two ranges are equal, 1 when they are not. Every
;   in-tree call site only tests the result against zero, so
;   libc memcmp's first-difference index and sign are dead values; computing
;   them cost a cttz plus two re-loads on every mismatch in the previous
;   version. LLVM itself makes the same simplification (memcmp -> bcmp)
;   whenever a result is only compared with zero, so any pass-introduced
;   memcmp call that could resolve here also only tests equality.
;
; Java array byte lengths fit in 35 bits, including long[] and double[].
; Testing block ends against n keeps the bounded batch length visible.
; Structure (never reads outside [0, n); every load is align 1):
;   n >= 32 : 32-byte vector loop over [0, n-32), then one overlapping
;             <32 x i8> comparison anchored at n-32, so every length is
;             covered by whole vector comparisons with no scalar tail.
;   n >= 8  : i64 loop over [0, n-8), then one overlapping i64 comparison
;             anchored at n-8 (at most 3 loop iterations in this range).
;   n >= 4  : i32 comparisons at the beginning and end.
;   n >= 2  : i16 comparisons at the beginning and end.
;   n == 1  : one byte comparison.
;   A mismatch returns immediately; no first-difference index is recovered,
;   so the implementation is endianness-independent.
;   32 bytes exploits AVX2-class hosts directly; on SSE2/NEON baselines LLVM
;   legalizes <32 x i8> into two <16 x i8> comparisons per iteration, which
;   is never worse than the previous 16-byte loop.
; =============================================================================
define private hotspotcc i32 @jeandle.memcmp(ptr addrspace(1) nocapture readonly %a, ptr addrspace(1) nocapture readonly %b, i64 noundef %n) "lower-phase"="1" #0 noinline {
entry:
  %n_is_zero = icmp eq i64 %n, 0
  br i1 %n_is_zero, label %return_zero, label %size_dispatch

size_dispatch:
  %is_vector_sized = icmp ugt i64 %n, 31
  br i1 %is_vector_sized, label %vec_width.check, label %qword_dispatch

vec_width.check:
  ; 64-byte tier on AVX-512 VL+BW targets; the constant global lets the
  ; optimizer drop it everywhere else.
  %avx512 = load i1, ptr @VM_Version.string_vector_512bit
  %is_64_sized = icmp ugt i64 %n, 63
  %use_64 = and i1 %avx512, %is_64_sized
  br i1 %use_64, label %vec64_preheader, label %vec_preheader

; ---------------------------------------------------------------------------
; 64-byte vector path (n >= 64), same overlapping-block contract as the
; 32-byte path: the loop drains [0, n-64) and the final comparison at n-64
; covers the tail, overlapping already-compared bytes for non-multiples.
; ---------------------------------------------------------------------------
vec64_preheader:
  %vec64_limit = sub nuw i64 %n, 64
  %has_vec64_body = icmp ne i64 %vec64_limit, 0
  br i1 %has_vec64_body, label %vec64_loop, label %vec64_final

vec64_loop:
  %vec64_i = phi i64 [ 0, %vec64_preheader ], [ %vec64_i_next, %vec64_loop_continue ]
  %vec64_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %vec64_i
  %vec64_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %vec64_i
  %vec64_a = load <64 x i8>, ptr addrspace(1) %vec64_a_ptr, align 1
  %vec64_b = load <64 x i8>, ptr addrspace(1) %vec64_b_ptr, align 1
  %vec64_ne = icmp ne <64 x i8> %vec64_a, %vec64_b
  %vec64_ne_mask = bitcast <64 x i1> %vec64_ne to i64
  %vec64_any_ne = icmp ne i64 %vec64_ne_mask, 0
  br i1 %vec64_any_ne, label %return_one, label %vec64_loop_continue

vec64_loop_continue:
  %vec64_i_next = add i64 %vec64_i, 64
  %vec64_next_end = add nuw i64 %vec64_i_next, 64
  %vec64_more = icmp ult i64 %vec64_next_end, %n
  br i1 %vec64_more, label %vec64_loop, label %vec64_final

vec64_final:
  %vec64_final_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %vec64_limit
  %vec64_final_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %vec64_limit
  %vec64_final_a = load <64 x i8>, ptr addrspace(1) %vec64_final_a_ptr, align 1
  %vec64_final_b = load <64 x i8>, ptr addrspace(1) %vec64_final_b_ptr, align 1
  %vec64_final_ne = icmp ne <64 x i8> %vec64_final_a, %vec64_final_b
  %vec64_final_mask = bitcast <64 x i1> %vec64_final_ne to i64
  %vec64_final_any = icmp ne i64 %vec64_final_mask, 0
  br i1 %vec64_final_any, label %return_one, label %return_zero

qword_dispatch:
  %is_qword_sized = icmp ugt i64 %n, 7
  br i1 %is_qword_sized, label %qword_preheader, label %dword_dispatch

; ---------------------------------------------------------------------------
; 32-byte vector path (n >= 32). The loop drains [0, n-32); the final
; overlapping comparison at n-32 covers the last 32 bytes, so a length that
; is a multiple of 32 compares the last chunk exactly once, and any other
; length overlaps already-compared bytes instead of needing a scalar tail.
; ---------------------------------------------------------------------------
vec_preheader:
  %vec_limit = sub nuw i64 %n, 32
  %has_vec_body = icmp ne i64 %vec_limit, 0
  br i1 %has_vec_body, label %vec_loop, label %vec_final

vec_loop:
  %vec_i = phi i64 [ 0, %vec_preheader ], [ %vec_i_next, %vec_loop_continue ]
  %vec_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %vec_i
  %vec_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %vec_i
  %vec_a = load <32 x i8>, ptr addrspace(1) %vec_a_ptr, align 1
  %vec_b = load <32 x i8>, ptr addrspace(1) %vec_b_ptr, align 1
  %vec_ne = icmp ne <32 x i8> %vec_a, %vec_b
  %vec_ne_mask = bitcast <32 x i1> %vec_ne to i32
  %vec_any_ne = icmp ne i32 %vec_ne_mask, 0
  br i1 %vec_any_ne, label %return_one, label %vec_loop_continue

vec_loop_continue:
  %vec_i_next = add i64 %vec_i, 32
  %vec_next_end = add nuw i64 %vec_i_next, 32
  %vec_more = icmp ult i64 %vec_next_end, %n
  br i1 %vec_more, label %vec_loop, label %vec_final

vec_final:
  %final_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %vec_limit
  %final_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %vec_limit
  %final_a = load <32 x i8>, ptr addrspace(1) %final_a_ptr, align 1
  %final_b = load <32 x i8>, ptr addrspace(1) %final_b_ptr, align 1
  %final_ne = icmp ne <32 x i8> %final_a, %final_b
  %final_ne_mask = bitcast <32 x i1> %final_ne to i32
  %final_any_ne = icmp ne i32 %final_ne_mask, 0
  br i1 %final_any_ne, label %return_one, label %return_zero

; ---------------------------------------------------------------------------
; Overlapping qword path (8 <= n < 32). The loop drains [0, n-8); the final
; comparison at n-8 covers the last 8 bytes, overlapping bytes the loop
; already compared when n is not a multiple of 8.
; ---------------------------------------------------------------------------
qword_preheader:
  %qword_limit = sub nuw i64 %n, 8
  %has_qword_body = icmp ne i64 %qword_limit, 0
  br i1 %has_qword_body, label %qword_loop, label %qword_final

qword_loop:
  %qword_i = phi i64 [ 0, %qword_preheader ], [ %qword_i_next, %qword_loop_continue ]
  %qword_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %qword_i
  %qword_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %qword_i
  %qword_a = load i64, ptr addrspace(1) %qword_a_ptr, align 1
  %qword_b = load i64, ptr addrspace(1) %qword_b_ptr, align 1
  %qword_ne = icmp ne i64 %qword_a, %qword_b
  br i1 %qword_ne, label %return_one, label %qword_loop_continue

qword_loop_continue:
  %qword_i_next = add i64 %qword_i, 8
  %qword_next_end = add nuw i64 %qword_i_next, 8
  %qword_more = icmp ult i64 %qword_next_end, %n
  br i1 %qword_more, label %qword_loop, label %qword_final

qword_final:
  %qword_fa_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %qword_limit
  %qword_fb_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %qword_limit
  %qword_fa = load i64, ptr addrspace(1) %qword_fa_ptr, align 1
  %qword_fb = load i64, ptr addrspace(1) %qword_fb_ptr, align 1
  %qword_fne = icmp ne i64 %qword_fa, %qword_fb
  br i1 %qword_fne, label %return_one, label %return_zero

; ---------------------------------------------------------------------------
; Tiny bulk equality compares only bytes inside the validated ranges.
; Operand ranges may overlap; all packed accesses are unaligned.
; ---------------------------------------------------------------------------
dword_dispatch:
  %is_dword_sized = icmp ugt i64 %n, 3
  br i1 %is_dword_sized, label %dword_first, label %word_dispatch

dword_first:
  %dword_a = load i32, ptr addrspace(1) %a, align 1
  %dword_b = load i32, ptr addrspace(1) %b, align 1
  %dword_ne = icmp ne i32 %dword_a, %dword_b
  br i1 %dword_ne, label %return_one, label %dword_tail_check

dword_tail_check:
  %dword_limit = sub nuw i64 %n, 4
  %has_dword_tail = icmp ne i64 %dword_limit, 0
  br i1 %has_dword_tail, label %dword_tail, label %return_zero

dword_tail:
  %dword_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %dword_limit
  %dword_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %dword_limit
  %dword_fa = load i32, ptr addrspace(1) %dword_a_ptr, align 1
  %dword_fb = load i32, ptr addrspace(1) %dword_b_ptr, align 1
  %dword_fne = icmp ne i32 %dword_fa, %dword_fb
  br i1 %dword_fne, label %return_one, label %return_zero

word_dispatch:
  %is_word_sized = icmp ugt i64 %n, 1
  br i1 %is_word_sized, label %word_first, label %byte_compare

word_first:
  %word_a = load i16, ptr addrspace(1) %a, align 1
  %word_b = load i16, ptr addrspace(1) %b, align 1
  %word_ne = icmp ne i16 %word_a, %word_b
  br i1 %word_ne, label %return_one, label %word_tail_check

word_tail_check:
  %word_limit = sub nuw i64 %n, 2
  %has_word_tail = icmp ne i64 %word_limit, 0
  br i1 %has_word_tail, label %word_tail, label %return_zero

word_tail:
  %word_a_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %a, i64 %word_limit
  %word_b_ptr = getelementptr inbounds nuw i8, ptr addrspace(1) %b, i64 %word_limit
  %word_fa = load i16, ptr addrspace(1) %word_a_ptr, align 1
  %word_fb = load i16, ptr addrspace(1) %word_b_ptr, align 1
  %word_fne = icmp ne i16 %word_fa, %word_fb
  br i1 %word_fne, label %return_one, label %return_zero

byte_compare:
  %byte_a = load i8, ptr addrspace(1) %a, align 1
  %byte_b = load i8, ptr addrspace(1) %b, align 1
  %byte_eq = icmp eq i8 %byte_a, %byte_b
  br i1 %byte_eq, label %return_zero, label %return_one

return_zero:
  ret i32 0

return_one:
  ret i32 1
}
declare i1 @llvm.expect.with.probability.i1(i1, i1, double) nounwind readnone

attributes #0 = { nounwind "gc-leaf-function" }

; Java array lengths are nonnegative signed integers.
!0 = !{i32 0, i32 -2147483648}

!1 = distinct !{!1, !2}
!2 = !{!"llvm.licm.disable"}

!3 = !{}
!4 = !{i32 -1}

!5 = distinct !{!5, !6}
!6 = !{!"jeandle.leaf.intrinsic.loop", i32 1}
