package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.StringSemanticType;

/**
 * Emits on-demand LLVM IR runtime helpers, OO dispatch/cast helpers, and external libc declarations.
 * Package-private collaborator of {@link LlvmCodeGenerator}.
 */
final class LlvmRuntimeEmitter {

    static final String STR_C_STRING_FN = "__mar_str_c_string";
    static final String STR_IS_NULL_TERM_FN = "__mar_str_is_null_terminated";
    static final String STR_TO_C_READY_FN = "__mar_str_to_c_ready";
    static final String STR_FROM_BYTES_FN = "__mar_str_from_bytes";
    static final String STR_FROM_ARC_BUF_FN = "__mar_str_from_arc_buf";
    static final String STR_FROM_C_STRING_FN = "__mar_str_from_c_string";
    static final String STR_TO_BYTES_FN = "__mar_str_to_bytes";
    static final String STR_CONCAT_FN = "__mar_str_concat";
    static final String STR_EQ_FN = "__mar_str_eq";
    static final String STR_CMP_FN = "__mar_str_cmp";
    static final String STR_HASH_FN = "__mar_str_hash";
    static final String STR_UTF8_NEXT_FN = "__mar_str_utf8_next";
    static final String I64_TO_STR_FN = "__mar_i64_to_string";
    static final String U64_TO_STR_FN = "__mar_u64_to_string";
    static final String I128_TO_STR_FN = "__mar_i128_to_string";
    static final String U128_TO_STR_FN = "__mar_u128_to_string";
    static final String CHAR_TO_STR_FN = "__mar_char_to_string";
    static final String F64_TO_STR_FN = "__mar_f64_to_string";
    static final String F128_TO_STR_FN = "__mar_f128_to_string";
    static final String F128_CMP_FN = "__mar_f128_cmp";
    static final String F128_PACK_ROUND_FN = "__mar_f128_pack_round";
    static final String F128_ADD_FN = "__mar_f128_add";
    static final String F128_SUB_FN = "__mar_f128_sub";
    static final String F128_MUL_FN = "__mar_f128_mul";
    static final String F128_DIV_FN = "__mar_f128_div";
    static final String F128_REM_FN = "__mar_f128_rem";
    static final String F128_TO_IEEE_BITS_FN = "__mar_f128_to_ieee_bits";
    static final String F64_TO_F128_FN = "__mar_f64_to_f128";
    static final String F128_TO_I128_FN = "__mar_f128_to_i128";
    static final String I128_TO_IEEE_BITS_FN = "__mar_i128_to_ieee_bits";
    static final String I128_TO_F128_FN = "__mar_i128_to_f128";
    static final String F64_TO_F16_FN = "__mar_f64_to_f16";
    static final String F16_TO_F32_FN = "__mar_f16_to_f32";
    static final String I128_UDIV_FN = "__mar_i128_udiv";
    static final String I128_UREM_FN = "__mar_i128_urem";
    static final String I128_SDIV_FN = "__mar_i128_sdiv";
    static final String I128_SREM_FN = "__mar_i128_srem";
    static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    static final String BYTES_HASH_FN = "__mar_bytes_hash";
    static final String HASH_SEED_STATE_GLOBAL = "__mar_hash_seed_state";
    static final String HASH_SEED_K0_GLOBAL = "__mar_hash_seed_k0_val";
    static final String HASH_SEED_K1_GLOBAL = "__mar_hash_seed_k1_val";
    static final String HASH_TRY_OS_ENTROPY_FN = "__mar_hash_try_os_entropy";
    static final String HASH_SPLITMIX64_FN = "__mar_hash_splitmix64";
    static final String HASH_ENSURE_SEED_FN = "__mar_hash_ensure_seed";
    static final String HASH_SET_SEED_FN = "__mar_hash_set_seed";
    static final String HASH_SEED_K0_FN = "__mar_hash_seed_k0";
    static final String HASH_SEED_K1_FN = "__mar_hash_seed_k1";
    static final String SIPHASH13_FN = "__mar_siphash13";
    static final String LEN_TO_INT_FN = "__mar_len_to_i32";
    static final String LEN_TO_UINT_FN = "__mar_len_to_u32";
    static final String PARSE_I128_FN = "__mar_parse_i128";
    static final String PARSE_U128_FN = "__mar_parse_u128";
    static final String PARSE_IEEE_BITS_FN = "__mar_parse_ieee_bits";
    static final String PARSE_BOOL_FN = "__mar_parse_bool";
    static final String DUMMY_TYPEINFO_GLOBAL = "__mar_typeinfo_dummy";
    static final String DUMMY_VTABLE_GLOBAL = "__mar_vtable_dummy";
    static final String DUMMY_NEW_FN = "__mar_dummy_new";
    static final String DUMMY_IS_DYNAMIC_FN = "__mar_dummy_is_dynamic";
    static final String DUMMY_TO_DYNAMIC_FN = "__mar_dummy_to_dynamic";
    static final String DUMMY_DYNAMIC_COPY_FN = "__mar_dummy_dynamic_copy";
    static final String DUMMY_CLONE_FN = "__mar_dummy_clone";
    static final String DUMMY_ADD_ALL_FN = "__mar_dummy_add_all";
    static final String DUMMY_EQUALS_FN = "__mar_dummy_equals";
    static final String DUMMY_EQUALS_REC_FN = "__mar_dummy_equals_rec";
    static final String DYN_VAL_EQ_REC_FN = "__mar_dyn_val_eq_rec";
    static final String DUMMY_HASH_FN = "__mar_dummy_hash";
    static final String DUMMY_HASH_REC_FN = "__mar_dummy_hash_rec";
    static final String DYN_VAL_HASH_REC_FN = "__mar_dyn_val_hash_rec";
    static final String DUMMY_TO_STRING_FN = "__mar_dummy_to_string";
    static final String DUMMY_TO_STRING_REC_FN = "__mar_dummy_to_string_rec";
    static final String DYN_VAL_FORMAT_REC_FN = "__mar_dyn_val_format_rec";
    static final String DUMMY_MATCHES_SCHEMA_FN = "__mar_dummy_matches_schema";
    static final String DUMMY_HAS_LOOKUP_FN = "__mar_dummy_has_lookup";
    static final String DUMMY_SET_FN = "__mar_dummy_set";
    static final String DUMMY_FORCE_SET_FN = "__mar_dummy_force_set";
    static final String DUMMY_SET_IF_ABSENT_FN = "__mar_dummy_set_if_absent";
    static final String DUMMY_GET_FN = "__mar_dummy_get";
    static final String DUMMY_HAS_FN = "__mar_dummy_has";
    static final String DUMMY_REMOVE_FN = "__mar_dummy_remove";
    static final String DUMMY_CLEAR_FN = "__mar_dummy_clear";
    static final String DUMMY_TYPE_OF_FN = "__mar_dummy_type_of";
    static final String DUMMY_FIELD_COUNT_FN = "__mar_dummy_field_count";
    static final String DUMMY_FIELDS_FN = "__mar_dummy_fields";
    static final String DYN_VAL_TO_STR_FN = "__mar_dyn_val_to_string";
    static final String STATIC_DUMMY_HAS_FN = "__mar_static_dummy_has";
    static final String STATIC_DUMMY_TYPE_OF_FN = "__mar_static_dummy_type_of";
    static final String STATIC_DUMMY_GET_FN = "__mar_static_dummy_get";
    static final String STATIC_DUMMY_SET_FN = "__mar_static_dummy_set";
    static final String STATIC_DUMMY_TO_DYNAMIC_FN = "__mar_static_dummy_to_dynamic";

    static final String OO_IS_SUBTYPE_FN = "__mar_is_subtype";
    static final String OO_CHECK_TYPEINFO_FN = "__mar_check_typeinfo";
    static final String OO_CHECK_CLASS_CAST_FN = "__mar_check_class_cast";
    static final String OO_LOOKUP_ITABLE_FN = "__mar_lookup_itable";
    static final String OO_DYN_TO_IFACE_FN = "__mar_dyn_to_iface";
    static final String OO_IFACE_CAST_FN = "__mar_iface_cast";
    static final String OO_FIND_ITABLE_FN = "__mar_find_itable";
    static final String OO_IS_CLASS_FN = "__mar_is_class";
    static final String OO_IS_IFACE_INSTANCE_FN = "__mar_is_iface_instance";
    static final String OO_TRY_OBJ_TO_IFACE_FN = "__mar_try_obj_to_iface";
    static final String OO_TRY_IFACE_TO_IFACE_FN = "__mar_try_iface_to_iface";
    static final String CSTR_EQ_FN = "__mar_cstr_eq";
    static final String DIR_VISIBLE_FN = "__mar_dir_visible";
    static final String HAS_ENTRY_VISIBLE_FN = "__mar_has_entry_visible";
    static final String HAS_LOOKUP_FN = "__mar_has_lookup";

    static final String EX_FRAME_LLVM_TYPE = "%__mar_ex_frame";
    static final String EX_TOP_GLOBAL = "__mar_ex_top";
    static final String EX_CURRENT_GLOBAL = "__mar_current_ex";
    static final String EX_PUSH_FN = "__mar_ex_push";
    static final String EX_POP_FN = "__mar_ex_pop";
    static final String EX_THROW_FN = "__mar_throw";
    static final String EX_THROW_BUILTIN_FN = "__mar_throw_builtin";
    static final String EX_UNCAUGHT_FN = "__mar_uncaught_exception";

    static final String TRACE_FRAME_LLVM_TYPE = "%__mar_trace_frame";
    static final String TRACE_TOP_GLOBAL = "__mar_trace_top";
    static final String TRACE_POP_FRAME_FN = "__mar_trace_pop_frame";
    static final String TRACE_DEPTH_FN = "__mar_trace_depth";
    static final String TRACE_FN_FN = "__mar_trace_fn";
    static final String TRACE_MOD_FN = "__mar_trace_mod";
    static final String TRACE_FILE_FN = "__mar_trace_file";
    static final String TRACE_LINE_FN = "__mar_trace_line";
    static final String WRITE_STDERR_FN = "__mar_write_stderr";

    static final String DUMMY_DROP_FN = "__mar_dummy_drop";

    static final String ARC_HEADER_LLVM_TYPE = "%__mar_arc_header";
    static final String ARC_ENTRY_LLVM_TYPE = "%__mar_arc_entry";
    static final String ARC_NODE_LLVM_TYPE = "%__mar_arc_node";
    static final String ARC_LOCK_GLOBAL = "__mar_arc_lock";
    static final String ARC_LOCK_ACQUIRE_FN = "__mar_arc_lock_acquire";
    static final String ARC_LOCK_RELEASE_FN = "__mar_arc_lock_release";
    static final String ARC_TABLE_FIND_UNLOCKED_FN = "__mar_arc_table_find_slot_unlocked";
    static final String ARC_TAKE_DROP_FN = "__mar_arc_take_drop_fn";
    static final String ARC_ENTRIES_GLOBAL = "__mar_arc_entries";
    static final String ARC_CAP_GLOBAL = "__mar_arc_cap";
    static final String ARC_USED_GLOBAL = "__mar_arc_used";
    static final String ARC_LIVE_GLOBAL = "__mar_arc_live";
    static final String ARC_HEADERS_GLOBAL = "__mar_arc_headers";
    static final String ARC_TOP_GLOBAL = "__mar_arc_top";
    static final String ARC_TABLE_FIND_FN = "__mar_arc_table_find_slot";
    static final String ARC_TABLE_REHASH_FN = "__mar_arc_table_rehash";
    static final String ARC_TABLE_INSERT_FN = "__mar_arc_table_insert";
    static final String ARC_TABLE_REMOVE_FN = "__mar_arc_table_remove";
    static final String ARC_TRY_ALLOC_FN = "__mar_arc_try_alloc";
    static final String ARC_TRY_ALLOC_AUX_FN = "__mar_arc_try_alloc_aux";
    static final String ARC_ALLOC_FN = "__mar_arc_alloc";
    static final String ARC_ALLOC_AUX_FN = "__mar_arc_alloc_aux";
    static final String ARC_TRY_ALLOC_UNINIT_FN = "__mar_arc_try_alloc_uninit";
    static final String ARC_TRY_ALLOC_UNINIT_AUX_FN = "__mar_arc_try_alloc_uninit_aux";
    static final String ARC_ALLOC_UNINIT_FN = "__mar_arc_alloc_uninit";
    static final String ARC_ALLOC_UNINIT_AUX_FN = "__mar_arc_alloc_uninit_aux";
    static final String ARC_GET_AUX_FN = "__mar_arc_get_aux";
    static final String ARC_RETAIN_FN = "__mar_arc_retain";
    static final String ARC_RELEASE_FN = "__mar_arc_release";
    static final String ARC_WEAK_RETAIN_FN = "__mar_arc_weak_retain";
    static final String ARC_WEAK_RELEASE_FN = "__mar_arc_weak_release";
    static final String ARC_WEAK_LOCK_FN = "__mar_arc_weak_lock";
    static final String ARC_IS_MANAGED_FN = "__mar_arc_is_managed";
    static final String ARC_LIVE_COUNT_FN = "__mar_arc_live_count";
    static final String ARC_HEADER_COUNT_FN = "__mar_arc_header_count";
    static final String ARC_SCOPE_PUSH_FN = "__mar_arc_scope_push";
    static final String ARC_UNWIND_TO_FN = "__mar_arc_unwind_to";
    static final String ARC_SLOT_RELEASE_PTR_FN = "__mar_arc_slot_release_ptr";
    static final String ARC_SLOT_RELEASE_FAT0_FN = "__mar_arc_slot_release_fat0";
    static final String ARC_SLOT_RELEASE_FAT1_FN = "__mar_arc_slot_release_fat1";
    static final String ARC_SLOT_RELEASE_WEAK_PTR_FN = "__mar_arc_slot_release_weak_ptr";
    static final String ARC_SLOT_RELEASE_WEAK_FAT0_FN = "__mar_arc_slot_release_weak_fat0";
    static final String ARC_SLOT_RELEASE_WEAK_FAT1_FN = "__mar_arc_slot_release_weak_fat1";
    static final String ARC_SLOT_RELEASE_SLICE_VIEW_FN = "__mar_arc_slot_release_slice_view";
    static final String ARC_SLOT_RELEASE_WEAK_SLICE_VIEW_FN = "__mar_arc_slot_release_weak_slice_view";
    static final String ARC_RETAIN_DYNVAL_FN = "__mar_arc_retain_dynval";
    static final String ARC_RELEASE_DYNVAL_FN = "__mar_arc_release_dynval";
    static final String ARC_SLOT_RELEASE_DYNVAL_FN = "__mar_arc_slot_release_dynval";

    static final String SWAP_SYNC_LLVM_TYPE = "%__mar_swap_sync";
    static final String SWAP_SIGNAL_FN = "__mar_swap_signal";
    static final String SWAP_WAIT_FN = "__mar_swap_wait";

    static final String MON_ENTRY_LLVM_TYPE = "%__mar_mon_entry";
    static final String MON_ENTER_FN = "__mar_monitor_enter";
    static final String MON_EXIT_FN = "__mar_monitor_exit";
    static final String MON_EXIT_SLOT_FN = "__mar_monitor_exit_slot";
    static final String TYPE_NAME_FN = "__mar_type_name";
    static final String TYPE_EQ_FN = "__mar_type_eq";
    static final String TYPE_SUPER_FN = "__mar_type_super";
    static final String TYPE_IS_SUBTYPE_FN = "__mar_type_is_subtype";
    static final String SAFE_FREE_FN = "__mar_safe_free";
    static final String RAW_ALLOC_FN = "__mar_raw_alloc";
    static final String RAW_CALLOC_FN = "__mar_raw_calloc";
    static final String RAW_REALLOC_FN = "__mar_raw_realloc";
    static final String RAW_FREE_FN = "__mar_raw_free";
    static final String SET_ALLOCATOR_FN = "__mar_set_allocator";
    static final String RESET_ALLOCATOR_FN = "__mar_reset_allocator";
    static final String ALLOC_HOOK_GLOBAL = "__mar_alloc_hook";
    static final String CALLOC_HOOK_GLOBAL = "__mar_calloc_hook";
    static final String REALLOC_HOOK_GLOBAL = "__mar_realloc_hook";
    static final String FREE_HOOK_GLOBAL = "__mar_free_hook";

    private final IrModuleBuilder module;
    private final LlvmOoRuntimeEmitter ooEmitter;
    private final LlvmStringRuntimeEmitter stringEmitter;
    private final LlvmIeeeConvRuntimeEmitter ieeeConvEmitter;
    private final LlvmIeeeDecimalRuntimeEmitter ieeeDecEmitter;
    private final LlvmDummyRuntimeEmitter dummyEmitter;
    private final LlvmExceptionRuntimeEmitter exceptionEmitter;
    private final LlvmArcRuntimeEmitter arcEmitter;
    private final LlvmSwapRuntimeEmitter swapEmitter;
    private final LlvmSyncRuntimeEmitter syncEmitter;

    private boolean emittedOoTypes = false;
    private boolean emittedDummyTypes = false;
    private boolean needStrCString = false;
    private boolean needStrIsNullTerm = false;
    private boolean needStrToCReady = false;
    private boolean needStrFromBytes = false;
    private boolean needStrFromArcBuf = false;
    private boolean needStrFromCString = false;
    private boolean needStrToBytes = false;
    private boolean needStrConcat = false;
    private boolean needStrEq = false;
    private boolean needStrCmp = false;
    private boolean needStrHash = false;
    private boolean needStrUtf8Next = false;
    private boolean needI64ToStr = false;
    private boolean needU64ToStr = false;
    private boolean needI128ToStr = false;
    private boolean needU128ToStr = false;
    private boolean needCharToStr = false;
    private boolean needF64ToStr = false;
    private boolean needF128ToStr = false;
    private boolean needF128Cmp = false;
    private boolean needF128PackRound = false;
    private boolean needF128Add = false;
    private boolean needF128Sub = false;
    private boolean needF128Mul = false;
    private boolean needF128Div = false;
    private boolean needF128Rem = false;
    private boolean needF128ToIeeeBits = false;
    private boolean needF64ToF128 = false;
    private boolean needF128ToI128 = false;
    private boolean needI128ToIeeeBits = false;
    private boolean needI128ToF128 = false;
    private boolean needF64ToF16 = false;
    private boolean needF16ToF32 = false;
    private boolean needI128Udiv = false;
    private boolean needI128Urem = false;
    private boolean needI128Sdiv = false;
    private boolean needI128Srem = false;
    private boolean needPtrToStr = false;
    private boolean needSliceToStr = false;
    private boolean needBytesHash = false;
    private boolean needHashSeedRuntime = false;
    private boolean needLenToInt = false;
    private boolean needLenToUint = false;
    private boolean needParseI128 = false;
    private boolean needParseU128 = false;
    private boolean needParseIeeeBits = false;
    private boolean needDummyTypeInfo = false;
    private boolean needDummyRuntime = false;
    private boolean needStaticDummyRuntime = false;
    private boolean needDummyHasLookup = false;
    private boolean needDummyEquals = false;
    private boolean needDummyHash = false;
    private boolean needDummyToString = false;
    private boolean needDummySchemaCheck = false;
    private boolean needDynValToStr = false;
    private boolean needParseBool = false;

    private boolean needOoIsSubtype = false;
    private boolean needOoCheckTypeInfo = false;
    private boolean needOoCheckClassCast = false;
    private boolean needOoLookupItable = false;
    private boolean needOoDynToIface = false;
    private boolean needOoIfaceCast = false;
    private boolean needOoFindItable = false;
    private boolean needOoIsClass = false;
    private boolean needOoIsIfaceInstance = false;
    private boolean needOoTryObjToIface = false;
    private boolean needOoTryIfaceToIface = false;
    private boolean needCstrEq = false;
    private boolean needDirVisible = false;
    private boolean needHasEntryVisible = false;
    private boolean needHasLookup = false;
    private boolean needTraceRuntime = false;
    private boolean needExceptionRuntime = false;
    private boolean emittedExceptionRuntime = false;
    private boolean needArcRuntime = false;
    private boolean needArcDynVal = false;
    private boolean needSwapRuntime = false;
    private boolean needMonitorRuntime = false;
    private boolean needTypeRuntime = false;
    private boolean needSafeFree = false;
    private boolean needAllocatorRuntime = false;
    private boolean needAtomicRuntime = false;
    private boolean needFiberRuntime = false;

    LlvmRuntimeEmitter(IrModuleBuilder module, LlvmCodeGenerator cg) {
        this.module = module;
        this.ooEmitter = new LlvmOoRuntimeEmitter(module, this);
        this.stringEmitter = new LlvmStringRuntimeEmitter(module, this, cg);
        this.ieeeConvEmitter = new LlvmIeeeConvRuntimeEmitter(module, this);
        this.ieeeDecEmitter = new LlvmIeeeDecimalRuntimeEmitter(module, this);
        this.dummyEmitter = new LlvmDummyRuntimeEmitter(module, this, cg);
        this.exceptionEmitter = new LlvmExceptionRuntimeEmitter(module, this, cg);
        this.arcEmitter = new LlvmArcRuntimeEmitter(module, this, cg);
        this.swapEmitter = new LlvmSwapRuntimeEmitter(module, cg);
        this.syncEmitter = new LlvmSyncRuntimeEmitter(module, this, cg);
    }

    // ==================== Shared Slice, Interface & String IR Helpers ====================

    static String packSlice(FunctionBuilder fn, String ptrOperand, String lenOperand, String hint) {
        String s0 = fn.nextTemp(hint + ".0");
        String s1 = fn.nextTemp(hint);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + ptrOperand + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + lenOperand + ", 1");
        return s1;
    }

    static String packSliceView(FunctionBuilder fn, String ptrOperand, String lenOperand, String ownerOperand, String hint) {
        String s0 = fn.nextTemp(hint + ".0");
        String s1 = fn.nextTemp(hint + ".1");
        String s2 = fn.nextTemp(hint);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " undef, ptr " + ptrOperand + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + s0 + ", i64 " + lenOperand + ", 1");
        fn.emit(s2 + " = insertvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + s1 + ", ptr " + ownerOperand + ", 2");
        return s2;
    }

    static String packInterface(FunctionBuilder fn, String objPtr, String itablePtr, String hint) {
        String i0 = fn.nextTemp(hint + ".0");
        String i1 = fn.nextTemp(hint);
        fn.emit(i0 + " = insertvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " undef, ptr " + objPtr + ", 0");
        fn.emit(i1 + " = insertvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + i0 + ", ptr " + itablePtr + ", 1");
        return i1;
    }

    static String packDelegate(FunctionBuilder fn, String fnPtr, String envPtr, String hint) {
        String d0 = fn.nextTemp(hint + ".0");
        String d1 = fn.nextTemp(hint + ".1");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " undef, ptr " + fnPtr + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + d0 + ", ptr " + envPtr + ", 1");
        return d1;
    }

    static LlvmValue buildConstantStringValue(StringGlobal global, FunctionBuilder fn) {
        String packed = packSlice(fn, global.globalName(), Long.toString(global.utf8ByteLength()), "str");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, StringSemanticType.INSTANCE);
    }

    void declareDummyTypes() {
        if (emittedDummyTypes) {
            return;
        }
        emittedDummyTypes = true;
        module.addTypeDefinition(LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " = type { i32, ptr, i64, i64, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + " = type { "
                + LlvmTypeMapper.SLICE_LLVM_TYPE + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " }");
        module.addTypeDefinition(LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + " = type { ptr, ptr, i64, i64 }");
        module.addTypeDefinition(LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + " = type { "
                + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr, i64, i32, ptr, i64 }");
        module.addTypeDefinition(LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " = type { i64, ptr, ptr, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.DYN_SLICE_DESC_LLVM_TYPE + " = type { ptr, ptr }");
    }

    void declareOoTypes() {
        if (emittedOoTypes) {
            return;
        }
        emittedOoTypes = true;
        module.addTypeDefinition(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " = type { ptr, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + " = type { ptr, ptr, ptr, i32, i32, ptr, ptr, ptr, ptr }");
        module.addTypeDefinition(LlvmTypeMapper.TYPEINFO_LLVM_TYPE + " = type { ptr, ptr, i64, ptr, i64, ptr }");
    }

    // ==================== On-Demand Request Flags ====================

    void requireStrCString() { needStrCString = true; }
    void requireStrIsNullTerm() { needStrIsNullTerm = true; }
    void requireStrToCReady() { needStrToCReady = true; }
    void requireStrFromBytes() { needStrFromBytes = true; }
    void requireStrFromArcBuf() { needStrFromArcBuf = true; }
    void requireStrFromCString() { needStrFromBytes = true; needStrFromCString = true; }
    void requireStrToBytes() { needStrToBytes = true; }
    void requireStrConcat() { needStrConcat = true; }
    void requireStrEq() { needStrEq = true; }
    void requireStrCmp() { needStrCmp = true; }
    void requireStrHash() { needStrHash = true; }
    void requireStrUtf8Next() { needStrUtf8Next = true; }
    void requireI64ToStr() { needI64ToStr = true; }
    void requireU64ToStr() { needU64ToStr = true; }
    void requireI128ToStr() { needI128ToStr = true; }
    void requireU128ToStr() { needU128ToStr = true; }
    void requireCharToStr() { needCharToStr = true; }
    void requireF64ToStr() { needF64ToStr = true; }
    void requireF128ToStr() { needF128ToStr = true; }
    void requireF128Cmp() { needF128Cmp = true; }
    void requireF128PackRound() { needF128PackRound = true; }
    void requireF128Add() { needF128PackRound = true; needF128Add = true; }
    void requireF128Sub() { needF128PackRound = true; needF128Add = true; needF128Sub = true; }
    void requireF128Mul() { needF128PackRound = true; needF128Mul = true; }
    void requireF128Div() { needF128PackRound = true; needF128Div = true; }
    void requireF128Rem() { needF128PackRound = true; needF128Rem = true; }
    void requireF128ToIeeeBits() { needF128ToIeeeBits = true; }
    void requireF64ToF128() { needF64ToF128 = true; }
    void requireF128ToI128() { needF128ToI128 = true; }
    void requireI128ToIeeeBits() { needI128ToIeeeBits = true; }
    void requireI128ToF128() { needI128ToF128 = true; }
    void requireF64ToF16() { needF64ToF16 = true; }
    void requireF16ToF32() { needF16ToF32 = true; }
    void requireI128Udiv() { needI128Udiv = true; }
    void requireI128Urem() { needI128Urem = true; }
    void requireI128Sdiv() { needI128Udiv = true; needI128Sdiv = true; }
    void requireI128Srem() { needI128Urem = true; needI128Srem = true; }
    void requirePtrToStr() { needPtrToStr = true; }
    void requireSliceToStr() { needSliceToStr = true; }
    void requireBytesHash() { needHashSeedRuntime = true; needBytesHash = true; }
    void requireHashSeedRuntime() { needHashSeedRuntime = true; }
    void requireLenToInt() { needLenToInt = true; }
    void requireLenToUint() { needLenToUint = true; }
    void requireParseI128() { needParseI128 = true; }
    void requireParseU128() { needParseU128 = true; }
    void requireParseIeeeBits() { needStrEq = true; needParseIeeeBits = true; }
    void requireDummyTypeInfo() {
        declareOoTypes();
        needDummyTypeInfo = true;
    }

    void requireDummyRuntime() {
        declareDummyTypes();
        requireDummyTypeInfo();
        requireArcDynVal();
        needStrEq = true;
        needCstrEq = true;
        requireOoIsClass();
        requireExceptionRuntime();
        needF64ToF128 = true;
        needI128ToF128 = true;
        needF128ToIeeeBits = true;
        needI128ToIeeeBits = true;
        needDummyRuntime = true;
        needStaticDummyRuntime = true;
    }

    void requireDummyHasLookup() {
        requireDummyRuntime();
        requireCstrEq();
        requireOoIsSubtype();
        requireOoFindItable();
        needDummyHasLookup = true;
    }

    void requireDummyEquals() {
        requireDummyRuntime();
        requireStrEq();
        requireCstrEq();
        requireOoIsSubtype();
        requireF128Cmp();
        declareMemcmp();
        needDummyEquals = true;
    }

    void requireDummyHash() {
        requireDummyRuntime();
        requireStrHash();
        requireBytesHash();
        requireOoIsSubtype();
        needDummyHash = true;
    }

    void requireDummyToString() {
        requireDummyRuntime();
        requireDynValToStr();
        requireStrConcat();
        requireOoIsSubtype();
        declareStrlen();
        needDummyToString = true;
    }

    void requireDummySchemaCheck() {
        requireDummyRuntime();
        requireCstrEq();
        requireOoIsSubtype();
        needDummySchemaCheck = true;
    }
    void requireStaticDummyRuntime() {
        declareDummyTypes();
        requireArcRuntime();
        needStrEq = true;
        needCstrEq = true;
        requireOoIsClass();
        requireExceptionRuntime();
        needF64ToF128 = true;
        needI128ToF128 = true;
        needF128ToIeeeBits = true;
        needI128ToIeeeBits = true;
        needStaticDummyRuntime = true;
    }
    void requireDynValToStr() {
        declareDummyTypes();
        needI128ToStr = true;
        needU128ToStr = true;
        needF64ToStr = true;
        needF128ToStr = true;
        needCharToStr = true;
        needPtrToStr = true;
        needDynValToStr = true;
    }
    void requireParseBool() { needStrEq = true; needParseBool = true; }

    void requireOoIsSubtype() {
        declareOoTypes();
        needOoIsSubtype = true;
    }

    void requireOoCheckTypeInfo() {
        requireOoIsSubtype();
        needOoCheckTypeInfo = true;
    }

    void requireOoCheckClassCast() {
        requireOoCheckTypeInfo();
        needOoCheckClassCast = true;
    }

    void requireOoFindItable() {
        declareOoTypes();
        needOoFindItable = true;
    }

    void requireOoLookupItable() {
        requireOoFindItable();
        needOoLookupItable = true;
    }

    void requireOoDynToIface() {
        requireOoLookupItable();
        needOoDynToIface = true;
    }

    void requireOoIfaceCast() {
        requireOoLookupItable();
        needOoIfaceCast = true;
    }

    void requireOoIsClass() {
        declareOoTypes();
        needOoIsSubtype = true;
        needOoIsClass = true;
    }

    void requireOoIsIfaceInstance() {
        declareOoTypes();
        needOoIsSubtype = true;
        needOoIsIfaceInstance = true;
    }

    void requireOoTryObjToIface() {
        requireOoFindItable();
        needOoTryObjToIface = true;
    }

    void requireOoTryIfaceToIface() {
        requireOoFindItable();
        needOoTryIfaceToIface = true;
    }

    void requireCstrEq() {
        needCstrEq = true;
    }

    void requireDirVisible() {
        needDirVisible = true;
    }

    void requireHasEntryVisible() {
        requireOoIsSubtype();
        requireDirVisible();
        needHasEntryVisible = true;
    }

    void requireHasLookup() {
        declareOoTypes();
        requireCstrEq();
        requireOoIsSubtype();
        requireOoFindItable();
        requireHasEntryVisible();
        needHasLookup = true;
    }

    // ==================== Libc Extern Declarations ====================

    void declareMalloc() { module.declareExtern("malloc", "declare ptr @malloc(i64)"); }
    void declareCalloc() { module.declareExtern("calloc", "declare ptr @calloc(i64, i64)"); }
    void declareRealloc() { module.declareExtern("realloc", "declare ptr @realloc(ptr, i64)"); }
    void declareFree() { module.declareExtern("free", "declare void @free(ptr)"); }

    void requireArcRuntime() {
        arcEmitter.declareArcTypes();
        needArcRuntime = true;
    }

    void requireArcDynVal() {
        declareDummyTypes();
        requireArcRuntime();
        needArcDynVal = true;
    }
    void declareMemcpy() { module.declareExtern("memcpy", "declare ptr @memcpy(ptr, ptr, i64)"); }
    void declareMemcmp() { module.declareExtern("memcmp", "declare i32 @memcmp(ptr, ptr, i64)"); }
    void declareStrlen() { module.declareExtern("strlen", "declare i64 @strlen(ptr)"); }
    void declareAbort() { module.declareExtern("abort", "declare void @abort()"); }
    void declarePrintf() { module.declareExtern("printf", "declare i32 @printf(ptr, ...)"); }
    void declareFflush() { module.declareExtern("fflush", "declare i32 @fflush(ptr)"); }
    void declareExit() { module.declareExtern("exit", "declare void @exit(i32) noreturn"); }

    void requireSwapRuntime() {
        swapEmitter.declareSwapTypes();
        needSwapRuntime = true;
    }

    void requireMonitorRuntime() {
        syncEmitter.declareMonitorTypes();
        requireArcRuntime();
        requireExceptionRuntime();
        needMonitorRuntime = true;
    }

    void requireTypeRuntime() {
        declareOoTypes();
        declareStrlen();
        requireCstrEq();
        requireOoIsSubtype();
        needTypeRuntime = true;
    }

    void requireSafeFree() {
        requireArcRuntime();
        requireExceptionRuntime();
        requireAllocatorRuntime();
        declareFree();
        needSafeFree = true;
    }

    void requireAllocatorRuntime() { needAllocatorRuntime = true; }
    void requireAtomicRuntime() { needAtomicRuntime = true; }
    void requireFiberRuntime() {
        needFiberRuntime = true;
        requireArcRuntime();
        requireExceptionRuntime();
        requireTraceRuntime();
    }

    void requireTraceRuntime() {
        exceptionEmitter.declareTraceFrameType();
        requireArcRuntime();
        needTraceRuntime = true;
    }

    void requireExceptionRuntime() {
        requireTraceRuntime();
        exceptionEmitter.declareExceptionFrameType();
        needExceptionRuntime = true;
    }

    void emitSetjmpCall(String resultTemp, String framePtr, FunctionBuilder fn) {
        requireExceptionRuntime();
        exceptionEmitter.emitSetjmpCall(resultTemp, framePtr, fn);
    }

    void emitThrowBuiltin(CompositeSemanticType exceptionClass, String message, FunctionBuilder fn) {
        exceptionEmitter.emitThrowBuiltin(exceptionClass, message, fn);
    }

    // ==================== Helper Emission Entry Point ====================

    private final java.util.Set<String> emittedHelpers = new java.util.HashSet<>();

    private boolean markOnce(String key) {
        return emittedHelpers.add(key);
    }

    boolean emitRequestedHelpers() {
        boolean any = false;
        if (needSliceToStr && markOnce("sliceToStr")) {
            needU64ToStr = true;
            needStrConcat = true;
            stringEmitter.emitSliceToStringHelper();
            any = true;
        }
        if (needStrHash && markOnce("strHash")) {
            needBytesHash = true;
            stringEmitter.emitStrHashHelper();
            any = true;
        }
        if (needStrCString && markOnce("strCString")) { stringEmitter.emitStrCStringHelper(); any = true; }
        if (needStrIsNullTerm && markOnce("strIsNullTerm")) { stringEmitter.emitStrIsNullTerminatedHelper(); any = true; }
        if (needStrToCReady && markOnce("strToCReady")) { stringEmitter.emitStrToCReadyHelper(); any = true; }
        if (needStrFromBytes && markOnce("strFromBytes")) { stringEmitter.emitStrFromBytesHelper(); any = true; }
        if (needStrFromArcBuf && markOnce("strFromArcBuf")) { stringEmitter.emitStrFromArcBufHelper(); any = true; }
        if (needStrFromCString && markOnce("strFromCString")) { stringEmitter.emitStrFromCStringHelper(); any = true; }
        if (needStrToBytes && markOnce("strToBytes")) { stringEmitter.emitStrToBytesHelper(); any = true; }
        if (needStrConcat && markOnce("strConcat")) { stringEmitter.emitStrConcatHelper(); any = true; }
        if (needStrEq && markOnce("strEq")) { stringEmitter.emitStrEqHelper(); any = true; }
        if (needStrCmp && markOnce("strCmp")) { stringEmitter.emitStrCmpHelper(); any = true; }
        if (needStrUtf8Next && markOnce("strUtf8Next")) { stringEmitter.emitStrUtf8NextHelper(); any = true; }
        if (needI64ToStr && markOnce("i64ToStr")) { stringEmitter.emitIntToStringHelper(I64_TO_STR_FN, "i64", 24, true); any = true; }
        if (needU64ToStr && markOnce("u64ToStr")) { stringEmitter.emitIntToStringHelper(U64_TO_STR_FN, "i64", 24, false); any = true; }
        if (needI128ToStr && markOnce("i128ToStr")) { stringEmitter.emitIntToStringHelper(I128_TO_STR_FN, "i128", 48, true); any = true; }
        if (needU128ToStr && markOnce("u128ToStr")) { stringEmitter.emitIntToStringHelper(U128_TO_STR_FN, "i128", 48, false); any = true; }
        if (needLenToInt && markOnce("lenToInt")) { stringEmitter.emitLenToNarrowIntHelper(LEN_TO_INT_FN, 0x7FFF_FFFFL); any = true; }
        if (needLenToUint && markOnce("lenToUint")) { stringEmitter.emitLenToNarrowIntHelper(LEN_TO_UINT_FN, 0xFFFF_FFFFL); any = true; }
        if (needCharToStr && markOnce("charToStr")) { stringEmitter.emitCharToStringHelper(); any = true; }
        if (needF64ToStr && markOnce("f64ToStr")) { stringEmitter.emitF64ToStringHelper(); any = true; }
        if (needF128ToStr && markOnce("f128ToStr")) { ieeeDecEmitter.emitF128ToStringHelper(); any = true; }
        if (needF128Cmp && markOnce("f128Cmp")) { ieeeConvEmitter.emitF128CmpHelper(); any = true; }
        if (needF128PackRound && markOnce("f128PackRound")) { ieeeConvEmitter.emitF128PackRoundHelper(); any = true; }
        if (needF128Add && markOnce("f128Add")) { ieeeConvEmitter.emitF128AddHelper(); any = true; }
        if (needF128Sub && markOnce("f128Sub")) { ieeeConvEmitter.emitF128SubHelper(); any = true; }
        if (needF128Mul && markOnce("f128Mul")) { ieeeConvEmitter.emitF128MulHelper(); any = true; }
        if (needF128Div && markOnce("f128Div")) { ieeeConvEmitter.emitF128DivHelper(); any = true; }
        if (needF128Rem && markOnce("f128Rem")) { ieeeConvEmitter.emitF128RemHelper(); any = true; }
        if (needF128ToIeeeBits && markOnce("f128ToIeeeBits")) { ieeeConvEmitter.emitF128ToIeeeBitsHelper(); any = true; }
        if (needF64ToF128 && markOnce("f64ToF128")) { ieeeConvEmitter.emitF64ToF128Helper(); any = true; }
        if (needF128ToI128 && markOnce("f128ToI128")) { ieeeConvEmitter.emitF128ToI128Helper(); any = true; }
        if (needI128ToIeeeBits && markOnce("i128ToIeeeBits")) { ieeeConvEmitter.emitI128ToIeeeBitsHelper(); any = true; }
        if (needI128ToF128 && markOnce("i128ToF128")) { ieeeConvEmitter.emitI128ToF128Helper(); any = true; }
        if (needF64ToF16 && markOnce("f64ToF16")) { ieeeConvEmitter.emitF64ToF16Helper(); any = true; }
        if (needF16ToF32 && markOnce("f16ToF32")) { ieeeConvEmitter.emitF16ToF32Helper(); any = true; }
        if (needI128Udiv && markOnce("i128Udiv")) { ieeeConvEmitter.emitI128UdivRemHelper(I128_UDIV_FN, false); any = true; }
        if (needI128Urem && markOnce("i128Urem")) { ieeeConvEmitter.emitI128UdivRemHelper(I128_UREM_FN, true); any = true; }
        if (needI128Sdiv && markOnce("i128Sdiv")) { ieeeConvEmitter.emitI128SdivHelper(); any = true; }
        if (needI128Srem && markOnce("i128Srem")) { ieeeConvEmitter.emitI128SremHelper(); any = true; }
        if (needPtrToStr && markOnce("ptrToStr")) { stringEmitter.emitPtrToStringHelper(); any = true; }
        if (needHashSeedRuntime && markOnce("hashSeedRuntime")) { stringEmitter.emitHashSeedRuntime(); any = true; }
        if (needBytesHash && markOnce("bytesHash")) { needHashSeedRuntime = true; stringEmitter.emitBytesHashHelper(); any = true; }
        if (needParseI128 && markOnce("parseI128")) { stringEmitter.emitParseIntHelper(PARSE_I128_FN, true); any = true; }
        if (needParseU128 && markOnce("parseU128")) { stringEmitter.emitParseIntHelper(PARSE_U128_FN, false); any = true; }
        if (needParseIeeeBits && markOnce("parseIeeeBits")) { ieeeDecEmitter.emitParseIeeeBitsHelper(); any = true; }
        if (needDummyTypeInfo && markOnce("dummyTypeInfo")) { dummyEmitter.emitDummyTypeInfoGlobals(); any = true; }
        if (needDummyRuntime && markOnce("dummyRuntime")) { dummyEmitter.emitDynamicDummyHelpers(); any = true; }
        if (needStaticDummyRuntime && markOnce("staticDummyRuntime")) { dummyEmitter.emitStaticDummyHelpers(); any = true; }
        if (needDummyHasLookup && markOnce("dummyHasLookup")) { dummyEmitter.emitDummyHasLookupHelper(); any = true; }
        if (needDummyEquals && markOnce("dummyEquals")) { dummyEmitter.emitDummyEqualsHelpers(); any = true; }
        if (needDummyHash && markOnce("dummyHash")) { dummyEmitter.emitDummyHashHelpers(); any = true; }
        if (needDummyToString && markOnce("dummyToString")) { dummyEmitter.emitDummyToStringHelpers(); any = true; }
        if (needDummySchemaCheck && markOnce("dummySchemaCheck")) { dummyEmitter.emitDummySchemaCheckHelper(); any = true; }
        if (needDynValToStr && markOnce("dynValToStr")) { dummyEmitter.emitDynValToStrHelper(); any = true; }
        if (needParseBool && markOnce("parseBool")) { stringEmitter.emitParseBoolHelper(); any = true; }

        if (needOoIsSubtype && markOnce("ooIsSubtype")) { ooEmitter.emitOoIsSubtypeHelper(); any = true; }
        if (needOoCheckTypeInfo && markOnce("ooCheckTypeInfo")) { ooEmitter.emitOoCheckTypeInfoHelper(); any = true; }
        if (needOoCheckClassCast && markOnce("ooCheckClassCast")) { ooEmitter.emitOoCheckClassCastHelper(); any = true; }
        if (needOoFindItable && markOnce("ooFindItable")) { ooEmitter.emitOoFindItableHelper(); any = true; }
        if (needOoLookupItable && markOnce("ooLookupItable")) { ooEmitter.emitOoLookupItableHelper(); any = true; }
        if (needOoDynToIface && markOnce("ooDynToIface")) { ooEmitter.emitOoDynToIfaceHelper(); any = true; }
        if (needOoIfaceCast && markOnce("ooIfaceCast")) { ooEmitter.emitOoIfaceCastHelper(); any = true; }
        if (needOoIsClass && markOnce("ooIsClass")) { ooEmitter.emitOoIsClassHelper(); any = true; }
        if (needOoIsIfaceInstance && markOnce("ooIsIfaceInstance")) { ooEmitter.emitOoIsIfaceInstanceHelper(); any = true; }
        if (needOoTryObjToIface && markOnce("ooTryObjToIface")) { ooEmitter.emitOoTryObjToIfaceHelper(); any = true; }
        if (needOoTryIfaceToIface && markOnce("ooTryIfaceToIface")) { ooEmitter.emitOoTryIfaceToIfaceHelper(); any = true; }
        if (needCstrEq && markOnce("cstrEq")) { ooEmitter.emitCstrEqHelper(); any = true; }
        if (needDirVisible && markOnce("dirVisible")) { ooEmitter.emitDirVisibleHelper(); any = true; }
        if (needHasEntryVisible && markOnce("hasEntryVisible")) { ooEmitter.emitHasEntryVisibleHelper(); any = true; }
        if (needHasLookup && markOnce("hasLookup")) { ooEmitter.emitHasLookupHelper(); any = true; }

        if (needTraceRuntime && markOnce("traceRuntime")) {
            exceptionEmitter.emitTraceRuntimeHelpers();
            any = true;
        }
        if (needExceptionRuntime && !emittedExceptionRuntime) {
            emittedExceptionRuntime = true;
            exceptionEmitter.emitExceptionRuntimeHelpers();
            any = true;
        }
        if (needArcRuntime && markOnce("arcRuntime")) {
            arcEmitter.emitArcRuntimeHelpers();
            any = true;
        }
        if (needArcDynVal && markOnce("arcDynVal")) {
            arcEmitter.emitArcDynValHelpers();
            any = true;
        }
        if (needSwapRuntime && markOnce("swapRuntime")) {
            swapEmitter.emitSwapRuntimeHelpers();
            any = true;
        }
        if (needMonitorRuntime && markOnce("monitorRuntime")) {
            syncEmitter.emitMonitorHelpers();
            any = true;
        }
        if (needTypeRuntime && markOnce("typeRuntime")) {
            syncEmitter.emitTypeHelpers();
            any = true;
        }
        if (needSafeFree && markOnce("safeFree")) {
            syncEmitter.emitSafeFreeHelper();
            any = true;
        }
        if (needAllocatorRuntime && markOnce("allocatorRuntime")) {
            arcEmitter.emitAllocatorRuntimeHelpers();
            any = true;
        }
        if (needAtomicRuntime && markOnce("atomicRuntime")) {
            syncEmitter.emitAtomicHelpers();
            any = true;
        }
        if (needFiberRuntime && markOnce("fiberRuntime")) {
            syncEmitter.emitFiberHelpers();
            any = true;
        }
        return any;
    }
}
