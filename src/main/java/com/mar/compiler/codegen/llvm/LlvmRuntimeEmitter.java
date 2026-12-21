package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.type.StringSemanticType;

/**
 * Emits on-demand LLVM IR runtime helpers, OO dispatch/cast helpers, and external libc declarations.
 * Package-private collaborator of {@link LlvmCodeGenerator}.
 */
final class LlvmRuntimeEmitter {

    static final String STR_C_STRING_FN = "__mar_str_c_string";
    static final String STR_IS_NULL_TERM_FN = "__mar_str_is_null_terminated";
    static final String STR_TO_C_READY_FN = "__mar_str_to_c_ready";
    static final String STR_CONCAT_FN = "__mar_str_concat";
    static final String STR_EQ_FN = "__mar_str_eq";
    static final String STR_HASH_FN = "__mar_str_hash";
    static final String I64_TO_STR_FN = "__mar_i64_to_string";
    static final String U64_TO_STR_FN = "__mar_u64_to_string";
    static final String I128_TO_STR_FN = "__mar_i128_to_string";
    static final String U128_TO_STR_FN = "__mar_u128_to_string";
    static final String CHAR_TO_STR_FN = "__mar_char_to_string";
    static final String F64_TO_STR_FN = "__mar_f64_to_string";
    static final String F128_TO_STR_FN = "__mar_f128_to_string";
    static final String F128_CMP_FN = "__mar_f128_cmp";
    static final String F128_TO_IEEE_BITS_FN = "__mar_f128_to_ieee_bits";
    static final String F64_TO_F128_FN = "__mar_f64_to_f128";
    static final String F128_TO_I128_FN = "__mar_f128_to_i128";
    static final String I128_TO_IEEE_BITS_FN = "__mar_i128_to_ieee_bits";
    static final String I128_TO_F128_FN = "__mar_i128_to_f128";
    static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    static final String BYTES_HASH_FN = "__mar_bytes_hash";
    static final String LEN_TO_INT_FN = "__mar_len_to_i32";
    static final String LEN_TO_UINT_FN = "__mar_len_to_u32";
    static final String PARSE_I128_FN = "__mar_parse_i128";
    static final String PARSE_U128_FN = "__mar_parse_u128";
    static final String PARSE_IEEE_BITS_FN = "__mar_parse_ieee_bits";
    static final String PARSE_BOOL_FN = "__mar_parse_bool";
    static final String DUMMY_NEW_FN = "__mar_dummy_new";
    static final String DUMMY_SET_FN = "__mar_dummy_set";
    static final String DUMMY_SET_IF_ABSENT_FN = "__mar_dummy_set_if_absent";
    static final String DUMMY_GET_FN = "__mar_dummy_get";
    static final String DUMMY_HAS_FN = "__mar_dummy_has";
    static final String DUMMY_REMOVE_FN = "__mar_dummy_remove";
    static final String DUMMY_TYPE_OF_FN = "__mar_dummy_type_of";
    static final String DUMMY_FIELD_COUNT_FN = "__mar_dummy_field_count";
    static final String DUMMY_FIELDS_FN = "__mar_dummy_fields";
    static final String DYN_VAL_TO_STR_FN = "__mar_dyn_val_to_string";
    static final String STATIC_DUMMY_HAS_FN = "__mar_static_dummy_has";
    static final String STATIC_DUMMY_TYPE_OF_FN = "__mar_static_dummy_type_of";
    static final String STATIC_DUMMY_GET_FN = "__mar_static_dummy_get";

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

    private final IrModuleBuilder module;

    private boolean emittedOoTypes = false;
    private boolean emittedDummyTypes = false;
    private boolean needStrCString = false;
    private boolean needStrIsNullTerm = false;
    private boolean needStrToCReady = false;
    private boolean needStrConcat = false;
    private boolean needStrEq = false;
    private boolean needStrHash = false;
    private boolean needI64ToStr = false;
    private boolean needU64ToStr = false;
    private boolean needI128ToStr = false;
    private boolean needU128ToStr = false;
    private boolean needCharToStr = false;
    private boolean needF64ToStr = false;
    private boolean needF128ToStr = false;
    private boolean needF128Cmp = false;
    private boolean needF128ToIeeeBits = false;
    private boolean needF64ToF128 = false;
    private boolean needF128ToI128 = false;
    private boolean needI128ToIeeeBits = false;
    private boolean needI128ToF128 = false;
    private boolean needPtrToStr = false;
    private boolean needSliceToStr = false;
    private boolean needBytesHash = false;
    private boolean needLenToInt = false;
    private boolean needLenToUint = false;
    private boolean needParseI128 = false;
    private boolean needParseU128 = false;
    private boolean needParseIeeeBits = false;
    private boolean needDummyRuntime = false;
    private boolean needStaticDummyRuntime = false;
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

    LlvmRuntimeEmitter(IrModuleBuilder module) {
        this.module = module;
    }

    // ==================== Shared Slice, Interface & String IR Helpers ====================

    static String packSlice(FunctionBuilder fn, String ptrOperand, String lenOperand, String hint) {
        String s0 = fn.nextTemp(hint + ".0");
        String s1 = fn.nextTemp(hint);
        fn.emit(s0 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " undef, ptr " + ptrOperand + ", 0");
        fn.emit(s1 + " = insertvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + s0 + ", i64 " + lenOperand + ", 1");
        return s1;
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
        module.addTypeDefinition(LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " = type { i32, ptr, i64, i64 }");
        module.addTypeDefinition(LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + " = type { "
                + LlvmTypeMapper.SLICE_LLVM_TYPE + ", " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " }");
        module.addTypeDefinition(LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + " = type { ptr, i64, i64 }");
        module.addTypeDefinition(LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + " = type { "
                + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr, i64, i32 }");
        module.addTypeDefinition(LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " = type { i64, ptr, ptr }");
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
    void requireStrConcat() { needStrConcat = true; }
    void requireStrEq() { needStrEq = true; }
    void requireStrHash() { needStrHash = true; }
    void requireI64ToStr() { needI64ToStr = true; }
    void requireU64ToStr() { needU64ToStr = true; }
    void requireI128ToStr() { needI128ToStr = true; }
    void requireU128ToStr() { needU128ToStr = true; }
    void requireCharToStr() { needCharToStr = true; }
    void requireF64ToStr() { needF64ToStr = true; }
    void requireF128ToStr() { needF128ToStr = true; }
    void requireF128Cmp() { needF128Cmp = true; }
    void requireF128ToIeeeBits() { needF128ToIeeeBits = true; }
    void requireF64ToF128() { needF64ToF128 = true; }
    void requireF128ToI128() { needF128ToI128 = true; }
    void requireI128ToIeeeBits() { needI128ToIeeeBits = true; }
    void requireI128ToF128() { needI128ToF128 = true; }
    void requirePtrToStr() { needPtrToStr = true; }
    void requireSliceToStr() { needSliceToStr = true; }
    void requireBytesHash() { needBytesHash = true; }
    void requireLenToInt() { needLenToInt = true; }
    void requireLenToUint() { needLenToUint = true; }
    void requireParseI128() { needParseI128 = true; }
    void requireParseU128() { needParseU128 = true; }
    void requireParseIeeeBits() { needStrEq = true; needParseIeeeBits = true; }
    void requireDummyRuntime() { declareDummyTypes(); needStrEq = true; needDummyRuntime = true; }
    void requireStaticDummyRuntime() { declareDummyTypes(); needStrEq = true; needStaticDummyRuntime = true; }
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
    void declareMemcpy() { module.declareExtern("memcpy", "declare ptr @memcpy(ptr, ptr, i64)"); }
    void declareMemcmp() { module.declareExtern("memcmp", "declare i32 @memcmp(ptr, ptr, i64)"); }
    void declareStrlen() { module.declareExtern("strlen", "declare i64 @strlen(ptr)"); }
    void declareAbort() { module.declareExtern("abort", "declare void @abort()"); }

    // ==================== Helper Emission Entry Point ====================

    void emitRequestedHelpers() {
        if (needSliceToStr) {
            needU64ToStr = true;
            needStrConcat = true;
            emitSliceToStringHelper();
        }
        if (needStrHash) {
            needBytesHash = true;
            emitStrHashHelper();
        }
        if (needStrCString) emitStrCStringHelper();
        if (needStrIsNullTerm) emitStrIsNullTerminatedHelper();
        if (needStrToCReady) emitStrToCReadyHelper();
        if (needStrConcat) emitStrConcatHelper();
        if (needStrEq) emitStrEqHelper();
        if (needI64ToStr) emitIntToStringHelper(I64_TO_STR_FN, "i64", 24, true);
        if (needU64ToStr) emitIntToStringHelper(U64_TO_STR_FN, "i64", 24, false);
        if (needI128ToStr) emitIntToStringHelper(I128_TO_STR_FN, "i128", 48, true);
        if (needU128ToStr) emitIntToStringHelper(U128_TO_STR_FN, "i128", 48, false);
        if (needLenToInt) emitLenToNarrowIntHelper(LEN_TO_INT_FN, 0x7FFF_FFFFL);
        if (needLenToUint) emitLenToNarrowIntHelper(LEN_TO_UINT_FN, 0xFFFF_FFFFL);
        if (needCharToStr) emitCharToStringHelper();
        if (needF64ToStr) emitF64ToStringHelper();
        if (needF128ToStr) emitF128ToStringHelper();
        if (needF128Cmp) emitF128CmpHelper();
        if (needF128ToIeeeBits) emitF128ToIeeeBitsHelper();
        if (needF64ToF128) emitF64ToF128Helper();
        if (needF128ToI128) emitF128ToI128Helper();
        if (needI128ToIeeeBits) emitI128ToIeeeBitsHelper();
        if (needI128ToF128) emitI128ToF128Helper();
        if (needPtrToStr) emitPtrToStringHelper();
        if (needBytesHash) emitBytesHashHelper();
        if (needParseI128) emitParseIntHelper(PARSE_I128_FN, true);
        if (needParseU128) emitParseIntHelper(PARSE_U128_FN, false);
        if (needParseIeeeBits) emitParseIeeeBitsHelper();
        if (needDummyRuntime) emitDynamicDummyHelpers();
        if (needStaticDummyRuntime) emitStaticDummyHelpers();
        if (needDynValToStr) emitDynValToStrHelper();
        if (needParseBool) emitParseBoolHelper();

        if (needOoIsSubtype) emitOoIsSubtypeHelper();
        if (needOoCheckTypeInfo) emitOoCheckTypeInfoHelper();
        if (needOoCheckClassCast) emitOoCheckClassCastHelper();
        if (needOoFindItable) emitOoFindItableHelper();
        if (needOoLookupItable) emitOoLookupItableHelper();
        if (needOoDynToIface) emitOoDynToIfaceHelper();
        if (needOoIfaceCast) emitOoIfaceCastHelper();
        if (needOoIsClass) emitOoIsClassHelper();
        if (needOoIsIfaceInstance) emitOoIsIfaceInstanceHelper();
        if (needOoTryObjToIface) emitOoTryObjToIfaceHelper();
        if (needOoTryIfaceToIface) emitOoTryIfaceToIfaceHelper();
        if (needCstrEq) emitCstrEqHelper();
        if (needDirVisible) emitDirVisibleHelper();
        if (needHasEntryVisible) emitHasEntryVisibleHelper();
        if (needHasLookup) emitHasLookupHelper();
    }

    // ==================== OO Runtime Helpers ====================

    private void emitOoIsSubtypeHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actual, ptr %target)"
        );
        String curAddr = fn.emitEntryAlloca("ptr", "cur");
        fn.emit("store ptr %actual, ptr " + curAddr);

        String loopLbl = fn.nextLabel("sub.loop");
        String chkLbl = fn.nextLabel("sub.chk");
        String nextLbl = fn.nextLabel("sub.next");
        String yesLbl = fn.nextLabel("sub.yes");
        String noLbl = fn.nextLabel("sub.no");

        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String isNull = fn.nextTemp("isnull");
        fn.emit(cur + " = load ptr, ptr " + curAddr);
        fn.emit(isNull + " = icmp eq ptr " + cur + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + noLbl + ", label %" + chkLbl);

        fn.startBlock(chkLbl);
        String eq = fn.nextTemp("eq");
        fn.emit(eq + " = icmp eq ptr " + cur + ", %target");
        fn.emitTerminator("br i1 " + eq + ", label %" + yesLbl + ", label %" + nextLbl);

        fn.startBlock(nextLbl);
        String superPtr = fn.nextTemp("sup.p");
        String sup = fn.nextTemp("sup");
        fn.emit(superPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr " + cur + ", i32 0, i32 1");
        fn.emit(sup + " = load ptr, ptr " + superPtr);
        fn.emit("store ptr " + sup + ", ptr " + curAddr);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(yesLbl);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(noLbl);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitOoCheckTypeInfoHelper() {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + OO_CHECK_TYPEINFO_FN + "(ptr %actual, ptr %target)"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("cast.ok");
        String failLbl = fn.nextLabel("cast.fail");
        fn.emit(ok + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actual, ptr %target)");
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + failLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitOoCheckClassCastHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_CHECK_CLASS_CAST_FN + "(ptr %obj, ptr %target)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("cc.null");
        String checkLbl = fn.nextLabel("cc.check");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String vtable = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        fn.emit(vtable + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vtable);
        fn.emit("call void @" + OO_CHECK_TYPEINFO_FN + "(ptr " + ti + ", ptr %target)");
        fn.emitTerminator("ret ptr %obj");
        module.addFunction(fn);
    }

    private void emitOoFindItableHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_FIND_ITABLE_FN + "(ptr %ti, ptr %ifaceId)"
        );
        String countPtr = fn.nextTemp("cnt.p");
        String count = fn.nextTemp("cnt");
        String arrPtr = fn.nextTemp("arr.p");
        String arr = fn.nextTemp("arr");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        fn.emit(countPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 2");
        fn.emit(count + " = load i64, ptr " + countPtr);
        fn.emit(arrPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %ti, i32 0, i32 3");
        fn.emit(arr + " = load ptr, ptr " + arrPtr);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLbl = fn.nextLabel("it.cond");
        String bodyLbl = fn.nextLabel("it.body");
        String hitLbl = fn.nextLabel("it.hit");
        String stepLbl = fn.nextLabel("it.step");
        String missLbl = fn.nextLabel("it.miss");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + count);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + missLbl);

        fn.startBlock(bodyLbl);
        String entryPtr = fn.nextTemp("ep");
        String idPtr = fn.nextTemp("idp");
        String idVal = fn.nextTemp("idv");
        String match = fn.nextTemp("match");
        fn.emit(entryPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
        fn.emit(idPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
        fn.emit(idVal + " = load ptr, ptr " + idPtr);
        fn.emit(match + " = icmp eq ptr " + idVal + ", %ifaceId");
        fn.emitTerminator("br i1 " + match + ", label %" + hitLbl + ", label %" + stepLbl);

        fn.startBlock(hitLbl);
        String itPtr = fn.nextTemp("itp");
        String itVal = fn.nextTemp("itv");
        fn.emit(itPtr + " = getelementptr " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 1");
        fn.emit(itVal + " = load ptr, ptr " + itPtr);
        fn.emitTerminator("ret ptr " + itVal);

        fn.startBlock(stepLbl);
        String nextI = fn.nextTemp("ni");
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(missLbl);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    private void emitOoLookupItableHelper() {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr %ti, ptr %ifaceId)"
        );
        String found = fn.nextTemp("found");
        String isNull = fn.nextTemp("isnull");
        String failLbl = fn.nextLabel("it.fail");
        String okLbl = fn.nextLabel("it.ok");
        fn.emit(found + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr %ti, ptr %ifaceId)");
        fn.emit(isNull + " = icmp eq ptr " + found + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + failLbl + ", label %" + okLbl);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        fn.emitTerminator("ret ptr " + found);
        module.addFunction(fn);
    }

    private void emitOoIsClassHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_CLASS_FN + "(ptr %obj, ptr %targetTi)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ic.null");
        String checkLbl = fn.nextLabel("ic.chk");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(checkLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String res = fn.nextTemp("res");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(res + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr %targetTi)");
        fn.emitTerminator("ret i1 " + res);
        module.addFunction(fn);
    }

    private void emitOoIsIfaceInstanceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + OO_IS_IFACE_INSTANCE_FN + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %targetTi)"
        );
        String obj = fn.nextTemp("obj");
        String it = fn.nextTemp("it");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ii.null");
        String checkLbl = fn.nextLabel("ii.chk");
        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(checkLbl);
        String ti = fn.nextTemp("ti");
        String res = fn.nextTemp("res");
        fn.emit(ti + " = load ptr, ptr " + it);
        fn.emit(res + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ti + ", ptr %targetTi)");
        fn.emitTerminator("ret i1 " + res);
        module.addFunction(fn);
    }

    private void emitOoTryObjToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_TRY_OBJ_TO_IFACE_FN + "(ptr %obj, ptr %ifaceId)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("toi.null");
        String checkLbl = fn.nextLabel("toi.chk");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String it = fn.nextTemp("it");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(it + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        fn.emitTerminator("ret ptr " + it);
        module.addFunction(fn);
    }

    private void emitOoTryIfaceToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + OO_TRY_IFACE_TO_IFACE_FN + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %ifaceId)"
        );
        String obj = fn.nextTemp("obj");
        String oldIt = fn.nextTemp("oldit");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("tii.null");
        String checkLbl = fn.nextLabel("tii.chk");
        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(oldIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret ptr null");

        fn.startBlock(checkLbl);
        String ti = fn.nextTemp("ti");
        String it = fn.nextTemp("it");
        fn.emit(ti + " = load ptr, ptr " + oldIt);
        fn.emit(it + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        fn.emitTerminator("ret ptr " + it);
        module.addFunction(fn);
    }

    private void emitOoDynToIfaceHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + OO_DYN_TO_IFACE_FN
                        + "(ptr %obj, ptr %ifaceId)"
        );
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("d2i.null");
        String lookupLbl = fn.nextLabel("d2i.lookup");
        fn.emit(isNull + " = icmp eq ptr %obj, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + lookupLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(lookupLbl);
        String vt = fn.nextTemp("vt");
        String ti = fn.nextTemp("ti");
        String itable = fn.nextTemp("it");
        fn.emit(vt + " = load ptr, ptr %obj");
        fn.emit(ti + " = load ptr, ptr " + vt);
        fn.emit(itable + " = call ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        String packed = packInterface(fn, "%obj", itable, "iface");
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitOoIfaceCastHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + OO_IFACE_CAST_FN
                        + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, ptr %ifaceId)"
        );
        String obj = fn.nextTemp("obj");
        String oldIt = fn.nextTemp("oldit");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("ic.null");
        String lookupLbl = fn.nextLabel("ic.lookup");

        fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 0");
        fn.emit(oldIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %src, 1");
        fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + lookupLbl);

        fn.startBlock(nullLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer");

        fn.startBlock(lookupLbl);
        String ti = fn.nextTemp("ti");
        String newIt = fn.nextTemp("newit");
        fn.emit(ti + " = load ptr, ptr " + oldIt);
        fn.emit(newIt + " = call ptr @" + OO_LOOKUP_ITABLE_FN + "(ptr " + ti + ", ptr %ifaceId)");
        String packed = packInterface(fn, obj, newIt, "iface");
        fn.emitTerminator("ret " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    // ==================== Dynamic 'has' Runtime Helpers ====================

    private void emitCstrEqHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + CSTR_EQ_FN + "(ptr %a, ptr %b)"
        );
        String same = fn.nextTemp("same");
        String retTrue = fn.nextLabel("eq.true");
        String chkNull = fn.nextLabel("eq.chknull");
        String retFalse = fn.nextLabel("eq.false");
        String loopInit = fn.nextLabel("eq.init");
        String loop = fn.nextLabel("eq.loop");
        String next = fn.nextLabel("eq.next");

        fn.emit(same + " = icmp eq ptr %a, %b");
        fn.emitTerminator("br i1 " + same + ", label %" + retTrue + ", label %" + chkNull);

        fn.startBlock(chkNull);
        String aNull = fn.nextTemp("anull");
        String bNull = fn.nextTemp("bnull");
        String anyNull = fn.nextTemp("anynull");
        fn.emit(aNull + " = icmp eq ptr %a, null");
        fn.emit(bNull + " = icmp eq ptr %b, null");
        fn.emit(anyNull + " = or i1 " + aNull + ", " + bNull);
        fn.emitTerminator("br i1 " + anyNull + ", label %" + retFalse + ", label %" + loopInit);

        fn.startBlock(loopInit);
        String idxAddr = fn.emitEntryAlloca("i64", "i");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(loop);
        String i = fn.nextTemp("iv");
        String pa = fn.nextTemp("pa");
        String pb = fn.nextTemp("pb");
        String ca = fn.nextTemp("ca");
        String cb = fn.nextTemp("cb");
        String eq = fn.nextTemp("ceq");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(pa + " = getelementptr i8, ptr %a, i64 " + i);
        fn.emit(pb + " = getelementptr i8, ptr %b, i64 " + i);
        fn.emit(ca + " = load i8, ptr " + pa);
        fn.emit(cb + " = load i8, ptr " + pb);
        fn.emit(eq + " = icmp eq i8 " + ca + ", " + cb);
        fn.emitTerminator("br i1 " + eq + ", label %" + next + ", label %" + retFalse);

        fn.startBlock(next);
        String isZero = fn.nextTemp("z");
        String stepLbl = fn.nextLabel("eq.step");
        fn.emit(isZero + " = icmp eq i8 " + ca + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + retTrue + ", label %" + stepLbl);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitDirVisibleHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)"
        );
        String o0 = fn.nextTemp("o0");
        String isRoot = fn.nextTemp("isroot");
        String retTrue = fn.nextLabel("dv.true");
        String retFalse = fn.nextLabel("dv.false");
        String loopInit = fn.nextLabel("dv.init");
        String loop = fn.nextLabel("dv.loop");
        String endCheck = fn.nextLabel("dv.endchk");
        String cmpChar = fn.nextLabel("dv.cmp");
        String stepLbl = fn.nextLabel("dv.step");

        fn.emit(o0 + " = load i8, ptr %ownerDir");
        fn.emit(isRoot + " = icmp eq i8 " + o0 + ", 0");
        fn.emitTerminator("br i1 " + isRoot + ", label %" + retTrue + ", label %" + loopInit);

        fn.startBlock(loopInit);
        String idxAddr = fn.emitEntryAlloca("i64", "i");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(loop);
        String i = fn.nextTemp("iv");
        String po = fn.nextTemp("po");
        String pc = fn.nextTemp("pc");
        String co = fn.nextTemp("co");
        String cc = fn.nextTemp("cc");
        String oEnd = fn.nextTemp("oend");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(po + " = getelementptr i8, ptr %ownerDir, i64 " + i);
        fn.emit(pc + " = getelementptr i8, ptr %callerDir, i64 " + i);
        fn.emit(co + " = load i8, ptr " + po);
        fn.emit(cc + " = load i8, ptr " + pc);
        fn.emit(oEnd + " = icmp eq i8 " + co + ", 0");
        fn.emitTerminator("br i1 " + oEnd + ", label %" + endCheck + ", label %" + cmpChar);

        fn.startBlock(endCheck);
        String cEnd = fn.nextTemp("cend");
        String cDot = fn.nextTemp("cdot");
        String ok = fn.nextTemp("ok");
        fn.emit(cEnd + " = icmp eq i8 " + cc + ", 0");
        fn.emit(cDot + " = icmp eq i8 " + cc + ", 46");
        fn.emit(ok + " = or i1 " + cEnd + ", " + cDot);
        fn.emitTerminator("ret i1 " + ok);

        fn.startBlock(cmpChar);
        String sameC = fn.nextTemp("samec");
        fn.emit(sameC + " = icmp eq i8 " + co + ", " + cc);
        fn.emitTerminator("br i1 " + sameC + ", label %" + stepLbl + ", label %" + retFalse);

        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loop);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    /**
     * Checks whether a single access level (0=public, 1=private, 2=internal, 3=protected, 4=family)
     * declared on %ownerTi in %ownerDir is accessible on an instance of %actualTi from (%callerTi, %callerDir).
     */
    private void emitHasEntryVisibleHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + HAS_ENTRY_VISIBLE_FN
                        + "(i32 %accessKind, ptr %ownerTi, ptr %ownerDir, ptr %actualTi, ptr %callerTi, ptr %callerDir)"
        );
        String retTrue = fn.nextLabel("vis.true");
        String retFalse = fn.nextLabel("vis.false");
        String chkOwn = fn.nextLabel("vis.own");
        String chkSwitch = fn.nextLabel("vis.sw");
        String internalLbl = fn.nextLabel("vis.internal");
        String protLbl = fn.nextLabel("vis.prot");
        String famLbl = fn.nextLabel("vis.fam");
        String protSubLbl = fn.nextLabel("vis.protsub");

        String isPub = fn.nextTemp("ispub");
        fn.emit(isPub + " = icmp eq i32 %accessKind, 0");
        fn.emitTerminator("br i1 " + isPub + ", label %" + retTrue + ", label %" + chkOwn);

        fn.startBlock(chkOwn);
        String hasCaller = fn.nextTemp("hasc");
        String sameOwn = fn.nextTemp("sameown");
        String ownOk = fn.nextTemp("ownok");
        fn.emit(hasCaller + " = icmp ne ptr %callerTi, null");
        fn.emit(sameOwn + " = icmp eq ptr %callerTi, %ownerTi");
        fn.emit(ownOk + " = and i1 " + hasCaller + ", " + sameOwn);
        fn.emitTerminator("br i1 " + ownOk + ", label %" + retTrue + ", label %" + chkSwitch);

        fn.startBlock(chkSwitch);
        fn.emitTerminator("switch i32 %accessKind, label %" + retFalse + " [ i32 2, label %" + internalLbl
                + " i32 3, label %" + protLbl + " i32 4, label %" + famLbl + " ]");

        fn.startBlock(internalLbl);
        String dirOk = fn.nextTemp("dirok");
        fn.emit(dirOk + " = call i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)");
        fn.emitTerminator("ret i1 " + dirOk);

        fn.startBlock(famLbl);
        String famDirOk = fn.nextTemp("fdirok");
        fn.emit(famDirOk + " = call i1 @" + DIR_VISIBLE_FN + "(ptr %ownerDir, ptr %callerDir)");
        fn.emitTerminator("br i1 " + famDirOk + ", label %" + retTrue + ", label %" + protLbl);

        fn.startBlock(protLbl);
        fn.emitTerminator("br i1 " + hasCaller + ", label %" + protSubLbl + ", label %" + retFalse);

        fn.startBlock(protSubLbl);
        String isSub = fn.nextTemp("issub");
        String recvSub = fn.nextTemp("rsub");
        String both = fn.nextTemp("pboth");
        fn.emit(isSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %callerTi, ptr %ownerTi)");
        fn.emit(recvSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actualTi, ptr %callerTi)");
        fn.emit(both + " = and i1 " + isSub + ", " + recvSub);
        fn.emitTerminator("ret i1 " + both);

        fn.startBlock(retTrue);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(retFalse);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    /**
     * Looks up a unique matching %__mar_attr_entry on %actualTi for 'has' / 'has set'.
     * queryKind: 0=exact-only, 1=object, 2=Class (queryTarget=TypeInfo*), 3=Interface (queryTarget=IfaceId*), 4=Delegate (queryTarget=rawFnTagStr)
     * needFlags: bit 0 = needRead, bit 1 = needWrite
     * Returns ptr to %__mar_attr_entry, or null if not found / inaccessible / ambiguous.
     */
    private void emitHasLookupHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + HAS_LOOKUP_FN
                        + "(ptr %actualTi, ptr %queryTag, i32 %queryKind, ptr %queryTarget, i32 %needFlags, ptr %callerTi, ptr %callerDir)"
        );

        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String exposedCountAddr = fn.emitEntryAlloca("i32", "ecnt");
        String exposedMatchAddr = fn.emitEntryAlloca("ptr", "ematch");
        String totalCountAddr = fn.emitEntryAlloca("i32", "tcnt");
        String totalMatchAddr = fn.emitEntryAlloca("ptr", "tmatch");
        String exactCountAddr = fn.emitEntryAlloca("i32", "xcnt");
        String exactMatchAddr = fn.emitEntryAlloca("ptr", "xmatch");

        String tiNull = fn.nextTemp("tinull");
        String retNull = fn.nextLabel("hl.null");
        String startLbl = fn.nextLabel("hl.start");
        fn.emit(tiNull + " = icmp eq ptr %actualTi, null");
        fn.emitTerminator("br i1 " + tiNull + ", label %" + retNull + ", label %" + startLbl);

        fn.startBlock(startLbl);
        String countPtr = fn.nextTemp("acnt.p");
        String count = fn.nextTemp("acnt");
        String arrPtr = fn.nextTemp("aarr.p");
        String arr = fn.nextTemp("aarr");
        fn.emit(countPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %actualTi, i32 0, i32 4");
        fn.emit(count + " = load i64, ptr " + countPtr);
        fn.emit(arrPtr + " = getelementptr " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE + ", ptr %actualTi, i32 0, i32 5");
        fn.emit(arr + " = load ptr, ptr " + arrPtr);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i32 0, ptr " + exposedCountAddr);
        fn.emit("store ptr null, ptr " + exposedMatchAddr);
        fn.emit("store i32 0, ptr " + totalCountAddr);
        fn.emit("store ptr null, ptr " + totalMatchAddr);
        fn.emit("store i32 0, ptr " + exactCountAddr);
        fn.emit("store ptr null, ptr " + exactMatchAddr);

        String condLbl = fn.nextLabel("hl.cond");
        String bodyLbl = fn.nextLabel("hl.body");
        String chkReadVis = fn.nextLabel("hl.rvis");
        String chkWriteVis = fn.nextLabel("hl.wvis");
        String chkType = fn.nextLabel("hl.type");
        String chkCov = fn.nextLabel("hl.cov");
        String qObjLbl = fn.nextLabel("hl.qobj");
        String qClsLbl = fn.nextLabel("hl.qcls");
        String qIfLbl = fn.nextLabel("hl.qif");
        String qDelLbl = fn.nextLabel("hl.qdel");
        String onExact = fn.nextLabel("hl.exact");
        String onMatch = fn.nextLabel("hl.match");
        String onExposed = fn.nextLabel("hl.exp");
        String stepLbl = fn.nextLabel("hl.step");
        String finishLbl = fn.nextLabel("hl.finish");

        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String hasMore = fn.nextTemp("more");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(hasMore + " = icmp ult i64 " + i + ", " + count);
        fn.emitTerminator("br i1 " + hasMore + ", label %" + bodyLbl + ", label %" + finishLbl);

        fn.startBlock(bodyLbl);
        String entry = fn.nextTemp("ent");
        String flagsPtr = fn.nextTemp("fl.p");
        String flags = fn.nextTemp("fl");
        String rwMask = fn.nextTemp("rw");
        String rwOk = fn.nextTemp("rwok");
        fn.emit(entry + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
        fn.emit(flagsPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 3");
        fn.emit(flags + " = load i32, ptr " + flagsPtr);
        fn.emit(rwMask + " = and i32 " + flags + ", %needFlags");
        fn.emit(rwOk + " = icmp eq i32 " + rwMask + ", %needFlags");
        fn.emitTerminator("br i1 " + rwOk + ", label %" + chkReadVis + ", label %" + stepLbl);

        // Visibility check for read & write
        fn.startBlock(chkReadVis);
        String accPtr = fn.nextTemp("acc.p");
        String accPacked = fn.nextTemp("acc");
        String ownTiPtr = fn.nextTemp("oti.p");
        String ownTi = fn.nextTemp("oti");
        String ownDirPtr = fn.nextTemp("odir.p");
        String ownDir = fn.nextTemp("odir");
        fn.emit(accPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 4");
        fn.emit(accPacked + " = load i32, ptr " + accPtr);
        fn.emit(ownTiPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 5");
        fn.emit(ownTi + " = load ptr, ptr " + ownTiPtr);
        fn.emit(ownDirPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 6");
        fn.emit(ownDir + " = load ptr, ptr " + ownDirPtr);

        String needR = fn.nextTemp("needr");
        String isNeedR = fn.nextTemp("isneedr");
        String doRVis = fn.nextLabel("hl.dorvis");
        fn.emit(needR + " = and i32 %needFlags, 1");
        fn.emit(isNeedR + " = icmp ne i32 " + needR + ", 0");
        fn.emitTerminator("br i1 " + isNeedR + ", label %" + doRVis + ", label %" + chkWriteVis);

        fn.startBlock(doRVis);
        String getAcc = fn.nextTemp("gacc");
        String rVisOk = fn.nextTemp("rvis");
        fn.emit(getAcc + " = and i32 " + accPacked + ", 65535");
        fn.emit(rVisOk + " = call i1 @" + HAS_ENTRY_VISIBLE_FN
                + "(i32 " + getAcc + ", ptr " + ownTi + ", ptr " + ownDir
                + ", ptr %actualTi, ptr %callerTi, ptr %callerDir)");
        fn.emitTerminator("br i1 " + rVisOk + ", label %" + chkWriteVis + ", label %" + stepLbl);

        fn.startBlock(chkWriteVis);
        String needW = fn.nextTemp("needw");
        String isNeedW = fn.nextTemp("isneedw");
        String doWVis = fn.nextLabel("hl.dowvis");
        fn.emit(needW + " = and i32 %needFlags, 2");
        fn.emit(isNeedW + " = icmp ne i32 " + needW + ", 0");
        fn.emitTerminator("br i1 " + isNeedW + ", label %" + doWVis + ", label %" + chkType);

        fn.startBlock(doWVis);
        String setAcc = fn.nextTemp("sacc");
        String wVisOk = fn.nextTemp("wvis");
        fn.emit(setAcc + " = lshr i32 " + accPacked + ", 16");
        fn.emit(wVisOk + " = call i1 @" + HAS_ENTRY_VISIBLE_FN
                + "(i32 " + setAcc + ", ptr " + ownTi + ", ptr " + ownDir
                + ", ptr %actualTi, ptr %callerTi, ptr %callerDir)");
        fn.emitTerminator("br i1 " + wVisOk + ", label %" + chkType + ", label %" + stepLbl);

        // Type match check: exact first, then covariant
        fn.startBlock(chkType);
        String tagPtr = fn.nextTemp("tag.p");
        String tag = fn.nextTemp("tag");
        String isExact = fn.nextTemp("isexact");
        fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 0");
        fn.emit(tag + " = load ptr, ptr " + tagPtr);
        fn.emit(isExact + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tag + ", ptr %queryTag)");
        fn.emitTerminator("br i1 " + isExact + ", label %" + onExact + ", label %" + chkCov);

        fn.startBlock(chkCov);
        fn.emitTerminator("switch i32 %queryKind, label %" + stepLbl
                + " [ i32 1, label %" + qObjLbl
                + " i32 2, label %" + qClsLbl
                + " i32 3, label %" + qIfLbl
                + " i32 4, label %" + qDelLbl + " ]");

        // queryKind 1: object -> matches if FLAG_IS_REF (bit 3 = 8)
        fn.startBlock(qObjLbl);
        String refBit = fn.nextTemp("refbit");
        String isRef = fn.nextTemp("isref");
        fn.emit(refBit + " = and i32 " + flags + ", 8");
        fn.emit(isRef + " = icmp ne i32 " + refBit + ", 0");
        fn.emitTerminator("br i1 " + isRef + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 2: Class -> entry.attrTypeInfo != null && is_subtype(entry.attrTypeInfo, queryTarget)
        fn.startBlock(qClsLbl);
        String atiPtr1 = fn.nextTemp("ati1.p");
        String ati1 = fn.nextTemp("ati1");
        String ati1Ok = fn.nextTemp("ati1ok");
        String qClsSub = fn.nextLabel("hl.qclssub");
        fn.emit(atiPtr1 + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 1");
        fn.emit(ati1 + " = load ptr, ptr " + atiPtr1);
        fn.emit(ati1Ok + " = icmp ne ptr " + ati1 + ", null");
        fn.emitTerminator("br i1 " + ati1Ok + ", label %" + qClsSub + ", label %" + stepLbl);

        fn.startBlock(qClsSub);
        String clsSub = fn.nextTemp("clssub");
        fn.emit(clsSub + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr " + ati1 + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + clsSub + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 3: Interface -> entry.attrTypeInfo != null && find_itable(entry.attrTypeInfo, queryTarget) != null
        fn.startBlock(qIfLbl);
        String atiPtr2 = fn.nextTemp("ati2.p");
        String ati2 = fn.nextTemp("ati2");
        String ati2Ok = fn.nextTemp("ati2ok");
        String qIfFind = fn.nextLabel("hl.qiffind");
        fn.emit(atiPtr2 + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entry + ", i32 0, i32 1");
        fn.emit(ati2 + " = load ptr, ptr " + atiPtr2);
        fn.emit(ati2Ok + " = icmp ne ptr " + ati2 + ", null");
        fn.emitTerminator("br i1 " + ati2Ok + ", label %" + qIfFind + ", label %" + stepLbl);

        fn.startBlock(qIfFind);
        String foundIt = fn.nextTemp("fit");
        String ifOk = fn.nextTemp("ifok");
        fn.emit(foundIt + " = call ptr @" + OO_FIND_ITABLE_FN + "(ptr " + ati2 + ", ptr %queryTarget)");
        fn.emit(ifOk + " = icmp ne ptr " + foundIt + ", null");
        fn.emitTerminator("br i1 " + ifOk + ", label %" + onMatch + ", label %" + stepLbl);

        // queryKind 4: Delegate -> !needWrite && (flags & 16) != 0 (FLAG_IS_RAW_FN) && cstr_eq(tag, queryTarget)
        fn.startBlock(qDelLbl);
        String rawBit = fn.nextTemp("rawbit");
        String isRaw = fn.nextTemp("israw");
        String noWrite = fn.nextTemp("nowr");
        String isNoWrite = fn.nextTemp("isnowr");
        String rawOk = fn.nextTemp("rawok");
        String qDelCmp = fn.nextLabel("hl.qdelcmp");
        fn.emit(rawBit + " = and i32 " + flags + ", 16");
        fn.emit(isRaw + " = icmp ne i32 " + rawBit + ", 0");
        fn.emit(noWrite + " = and i32 %needFlags, 2");
        fn.emit(isNoWrite + " = icmp eq i32 " + noWrite + ", 0");
        fn.emit(rawOk + " = and i1 " + isRaw + ", " + isNoWrite);
        fn.emitTerminator("br i1 " + rawOk + ", label %" + qDelCmp + ", label %" + stepLbl);

        fn.startBlock(qDelCmp);
        String delEq = fn.nextTemp("deleq");
        fn.emit(delEq + " = call i1 @" + CSTR_EQ_FN + "(ptr " + tag + ", ptr %queryTarget)");
        fn.emitTerminator("br i1 " + delEq + ", label %" + onMatch + ", label %" + stepLbl);

        // Record exact match
        fn.startBlock(onExact);
        String xc = fn.nextTemp("xc");
        String nxc = fn.nextTemp("nxc");
        fn.emit(xc + " = load i32, ptr " + exactCountAddr);
        fn.emit(nxc + " = add i32 " + xc + ", 1");
        fn.emit("store i32 " + nxc + ", ptr " + exactCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + exactMatchAddr);
        fn.emitTerminator("br label %" + onMatch);

        // Record total match & check @Expose (bit 2 = 4)
        fn.startBlock(onMatch);
        String tc = fn.nextTemp("tc");
        String ntc = fn.nextTemp("ntc");
        String expBit = fn.nextTemp("expbit");
        String isExp = fn.nextTemp("isexp");
        fn.emit(tc + " = load i32, ptr " + totalCountAddr);
        fn.emit(ntc + " = add i32 " + tc + ", 1");
        fn.emit("store i32 " + ntc + ", ptr " + totalCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + totalMatchAddr);
        fn.emit(expBit + " = and i32 " + flags + ", 4");
        fn.emit(isExp + " = icmp ne i32 " + expBit + ", 0");
        fn.emitTerminator("br i1 " + isExp + ", label %" + onExposed + ", label %" + stepLbl);

        fn.startBlock(onExposed);
        String ec = fn.nextTemp("ec");
        String nec = fn.nextTemp("nec");
        fn.emit(ec + " = load i32, ptr " + exposedCountAddr);
        fn.emit(nec + " = add i32 " + ec + ", 1");
        fn.emit("store i32 " + nec + ", ptr " + exposedCountAddr);
        fn.emit("store ptr " + entry + ", ptr " + exposedMatchAddr);
        fn.emitTerminator("br label %" + stepLbl);

        // Loop increment
        fn.startBlock(stepLbl);
        String ni = fn.nextTemp("ni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        // Final disambiguation: exposedCount == 1 -> exposedMatch; >1 -> null; totalCount == 1 -> totalMatch; exactCount == 1 -> exactMatch; else null
        fn.startBlock(finishLbl);
        String fec = fn.nextTemp("fec");
        String ecOne = fn.nextTemp("ec1");
        String retExpLbl = fn.nextLabel("hl.retexp");
        String chkExpAmb = fn.nextLabel("hl.expamb");
        String chkTot = fn.nextLabel("hl.chktot");
        String retTotLbl = fn.nextLabel("hl.rettot");
        String chkExact = fn.nextLabel("hl.chkexact");
        String retExactLbl = fn.nextLabel("hl.retexact");

        fn.emit(fec + " = load i32, ptr " + exposedCountAddr);
        fn.emit(ecOne + " = icmp eq i32 " + fec + ", 1");
        fn.emitTerminator("br i1 " + ecOne + ", label %" + retExpLbl + ", label %" + chkExpAmb);

        fn.startBlock(retExpLbl);
        String em = fn.nextTemp("em");
        fn.emit(em + " = load ptr, ptr " + exposedMatchAddr);
        fn.emitTerminator("ret ptr " + em);

        fn.startBlock(chkExpAmb);
        String ecGt1 = fn.nextTemp("ecgt1");
        fn.emit(ecGt1 + " = icmp ugt i32 " + fec + ", 1");
        fn.emitTerminator("br i1 " + ecGt1 + ", label %" + retNull + ", label %" + chkTot);

        fn.startBlock(chkTot);
        String ftc = fn.nextTemp("ftc");
        String tcOne = fn.nextTemp("tc1");
        fn.emit(ftc + " = load i32, ptr " + totalCountAddr);
        fn.emit(tcOne + " = icmp eq i32 " + ftc + ", 1");
        fn.emitTerminator("br i1 " + tcOne + ", label %" + retTotLbl + ", label %" + chkExact);

        fn.startBlock(retTotLbl);
        String tm = fn.nextTemp("tm");
        fn.emit(tm + " = load ptr, ptr " + totalMatchAddr);
        fn.emitTerminator("ret ptr " + tm);

        fn.startBlock(chkExact);
        String fxc = fn.nextTemp("fxc");
        String xcOne = fn.nextTemp("xc1");
        fn.emit(fxc + " = load i32, ptr " + exactCountAddr);
        fn.emit(xcOne + " = icmp eq i32 " + fxc + ", 1");
        fn.emitTerminator("br i1 " + xcOne + ", label %" + retExactLbl + ", label %" + retNull);

        fn.startBlock(retExactLbl);
        String xm = fn.nextTemp("xm");
        fn.emit(xm + " = load ptr, ptr " + exactMatchAddr);
        fn.emitTerminator("ret ptr " + xm);

        fn.startBlock(retNull);
        fn.emitTerminator("ret ptr null");
        module.addFunction(fn);
    }

    // ==================== Individual Runtime Helpers ====================

    private void emitLenToNarrowIntHelper(String fnName, long maxAllowed) {
        declareAbort();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + fnName + "(i64 %len) inlinehint"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("len.ok");
        String trapLbl = fn.nextLabel("len.trap");
        fn.emit(ok + " = icmp ule i64 %len, " + maxAllowed);
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = trunc i64 %len to i32");
        fn.emitTerminator("ret i32 " + res);
        module.addFunction(fn);
    }

    private void emitStrCStringHelper() {
        StringGlobal empty = module.internString("");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal ptr @" + STR_C_STRING_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String isNull = fn.nextTemp("isnull");
        String res = fn.nextTemp("res");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emit(res + " = select i1 " + isNull + ", ptr " + empty.globalName() + ", ptr " + ptr);
        fn.emitTerminator("ret ptr " + res);
        module.addFunction(fn);
    }

    private void emitStrIsNullTerminatedHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + STR_IS_NULL_TERM_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isNull = fn.nextTemp("isnull");
        String nonNullLbl = fn.nextLabel("nonnull");
        String retFalseLbl = fn.nextLabel("retfalse");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + retFalseLbl + ", label %" + nonNullLbl);

        fn.startBlock(retFalseLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(nonNullLbl);
        String endPtr = fn.nextTemp("end");
        String ch = fn.nextTemp("ch");
        String isZero = fn.nextTemp("iszero");
        fn.emit(endPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + len);
        fn.emit(ch + " = load i8, ptr " + endPtr);
        fn.emit(isZero + " = icmp eq i8 " + ch + ", 0");
        fn.emitTerminator("ret i1 " + isZero);
        module.addFunction(fn);
    }

    private void emitStrToCReadyHelper() {
        declareMalloc();
        declareMemcpy();
        StringGlobal empty = module.internString("");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_TO_C_READY_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("null");
        String checkLbl = fn.nextLabel("check");
        String okLbl = fn.nextLabel("ok");
        String copyLbl = fn.nextLabel("copy");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + checkLbl);

        fn.startBlock(nullLbl);
        String emptySlice = packSlice(fn, empty.globalName(), "0", "empty");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + emptySlice);

        fn.startBlock(checkLbl);
        String endPtr = fn.nextTemp("end");
        String ch = fn.nextTemp("ch");
        String isZero = fn.nextTemp("iszero");
        fn.emit(endPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + len);
        fn.emit(ch + " = load i8, ptr " + endPtr);
        fn.emit(isZero + " = icmp eq i8 " + ch + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + okLbl + ", label %" + copyLbl);

        fn.startBlock(okLbl);
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s");

        fn.startBlock(copyLbl);
        String allocSize = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(allocSize + " = add i64 " + len + ", 1");
        fn.emit(buf + " = call ptr @malloc(i64 " + allocSize + ")");
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + ptr + ", i64 " + len + ")");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nulPtr);
        String copied = packSlice(fn, buf, len, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + copied);
        module.addFunction(fn);
    }

    private void emitStrConcatHelper() {
        declareMalloc();
        declareMemcpy();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b)"
        );
        String aPtr = fn.nextTemp("ap");
        String aLen = fn.nextTemp("alen");
        String bPtr = fn.nextTemp("bp");
        String bLen = fn.nextTemp("blen");
        String total = fn.nextTemp("total");
        String allocSz = fn.nextTemp("sz");
        String buf = fn.nextTemp("buf");

        fn.emit(aPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 0");
        fn.emit(aLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 1");
        fn.emit(bPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 0");
        fn.emit(bLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 1");
        fn.emit(total + " = add i64 " + aLen + ", " + bLen);
        fn.emit(allocSz + " = add i64 " + total + ", 1");
        fn.emit(buf + " = call ptr @malloc(i64 " + allocSz + ")");

        String copyALbl = fn.nextLabel("copyA");
        String checkBLbl = fn.nextLabel("checkB");
        String copyBLbl = fn.nextLabel("copyB");
        String finishLbl = fn.nextLabel("finish");

        String hasA = fn.nextTemp("hasA");
        fn.emit(hasA + " = icmp ne i64 " + aLen + ", 0");
        fn.emitTerminator("br i1 " + hasA + ", label %" + copyALbl + ", label %" + checkBLbl);

        fn.startBlock(copyALbl);
        fn.emit("call ptr @memcpy(ptr " + buf + ", ptr " + aPtr + ", i64 " + aLen + ")");
        fn.emitTerminator("br label %" + checkBLbl);

        fn.startBlock(checkBLbl);
        String hasB = fn.nextTemp("hasB");
        fn.emit(hasB + " = icmp ne i64 " + bLen + ", 0");
        fn.emitTerminator("br i1 " + hasB + ", label %" + copyBLbl + ", label %" + finishLbl);

        fn.startBlock(copyBLbl);
        String dstB = fn.nextTemp("dstB");
        fn.emit(dstB + " = getelementptr i8, ptr " + buf + ", i64 " + aLen);
        fn.emit("call ptr @memcpy(ptr " + dstB + ", ptr " + bPtr + ", i64 " + bLen + ")");
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(finishLbl);
        String nulPtr = fn.nextTemp("nul");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + total);
        fn.emit("store i8 0, ptr " + nulPtr);
        String res = packSlice(fn, buf, total, "res");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
        module.addFunction(fn);
    }

    private void emitStrEqHelper() {
        declareMemcmp();

        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + STR_EQ_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b)"
        );
        String aPtr = fn.nextTemp("ap");
        String aLen = fn.nextTemp("alen");
        String bPtr = fn.nextTemp("bp");
        String bLen = fn.nextTemp("blen");
        String sameLen = fn.nextTemp("samelen");
        String checkZeroLbl = fn.nextLabel("checkzero");
        String cmpLbl = fn.nextLabel("cmp");
        String falseLbl = fn.nextLabel("retfalse");
        String trueLbl = fn.nextLabel("rettrue");

        fn.emit(aPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 0");
        fn.emit(aLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %a, 1");
        fn.emit(bPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 0");
        fn.emit(bLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %b, 1");
        fn.emit(sameLen + " = icmp eq i64 " + aLen + ", " + bLen);
        fn.emitTerminator("br i1 " + sameLen + ", label %" + checkZeroLbl + ", label %" + falseLbl);

        fn.startBlock(checkZeroLbl);
        String isZero = fn.nextTemp("iszero");
        fn.emit(isZero + " = icmp eq i64 " + aLen + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + trueLbl + ", label %" + cmpLbl);

        fn.startBlock(cmpLbl);
        String cmpRes = fn.nextTemp("memcmp");
        String eq = fn.nextTemp("eq");
        fn.emit(cmpRes + " = call i32 @memcmp(ptr " + aPtr + ", ptr " + bPtr + ", i64 " + aLen + ")");
        fn.emit(eq + " = icmp eq i32 " + cmpRes + ", 0");
        fn.emitTerminator("ret i1 " + eq);

        fn.startBlock(falseLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(trueLbl);
        fn.emitTerminator("ret i1 true");
        module.addFunction(fn);
    }

    private void emitStrHashHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + STR_HASH_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String res = fn.nextTemp("res");
        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(res + " = call i64 @" + BYTES_HASH_FN + "(ptr " + ptr + ", i64 " + len + ")");
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    private void emitBytesHashHelper() {
        FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + BYTES_HASH_FN + "(ptr %p, i64 %len)");
        String hashAddr = fn.emitEntryAlloca("i64", "hash");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit("store i64 " + 0xcbf29ce484222325L + ", ptr " + hashAddr);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLbl = fn.nextLabel("bh.cond");
        String bodyLbl = fn.nextLabel("bh.body");
        String doneLbl = fn.nextLabel("bh.done");
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", %len");
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String bPtr = fn.nextTemp("bp");
        String b = fn.nextTemp("b");
        String b64 = fn.nextTemp("b64");
        String h = fn.nextTemp("h");
        String hx = fn.nextTemp("hx");
        String hm = fn.nextTemp("hm");
        String nextI = fn.nextTemp("ni");
        fn.emit(bPtr + " = getelementptr i8, ptr %p, i64 " + i);
        fn.emit(b + " = load i8, ptr " + bPtr);
        fn.emit(b64 + " = zext i8 " + b + " to i64");
        fn.emit(h + " = load i64, ptr " + hashAddr);
        fn.emit(hx + " = xor i64 " + h + ", " + b64);
        fn.emit(hm + " = mul i64 " + hx + ", " + 0x100000001b3L);
        fn.emit("store i64 " + hm + ", ptr " + hashAddr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(doneLbl);
        String res = fn.nextTemp("res");
        fn.emit(res + " = load i64, ptr " + hashAddr);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    private void emitIntToStringHelper(String fnName, String intType, int bufSize, boolean signed) {
        declareMalloc();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + fnName + "(" + intType + " %val)"
        );
        String tmp = fn.emitEntryAlloca("[" + bufSize + " x i8]", "tmp");
        String curAddr = fn.emitEntryAlloca(intType, "cur");
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        String isNeg = null;
        if (signed) {
            isNeg = fn.nextTemp("isneg");
            String neg = fn.nextTemp("neg");
            String mag = fn.nextTemp("mag");
            fn.emit(isNeg + " = icmp slt " + intType + " %val, 0");
            fn.emit(neg + " = sub " + intType + " 0, %val");
            fn.emit(mag + " = select i1 " + isNeg + ", " + intType + " " + neg + ", " + intType + " %val");
            fn.emit("store " + intType + " " + mag + ", ptr " + curAddr);
        } else {
            fn.emit("store " + intType + " %val, ptr " + curAddr);
        }
        fn.emit("store i64 0, ptr " + lenAddr);

        String loopLbl = fn.nextLabel("digits");
        String signLbl = fn.nextLabel("sign");
        String revInitLbl = fn.nextLabel("rev.init");

        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String cur = fn.nextTemp("c");
        String q = fn.nextTemp("q");
        String r = fn.nextTemp("r");
        String r8 = fn.nextTemp("r8");
        String digit = fn.nextTemp("dig");
        String len = fn.nextTemp("l");
        String dstTmp = fn.nextTemp("tp");
        String nextLen = fn.nextTemp("nl");
        String cont = fn.nextTemp("cont");
        fn.emit(cur + " = load " + intType + ", ptr " + curAddr);
        fn.emit(q + " = udiv " + intType + " " + cur + ", 10");
        fn.emit(r + " = urem " + intType + " " + cur + ", 10");
        fn.emit(r8 + " = trunc " + intType + " " + r + " to i8");
        fn.emit(digit + " = add i8 " + r8 + ", 48");
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(dstTmp + " = getelementptr i8, ptr " + tmp + ", i64 " + len);
        fn.emit("store i8 " + digit + ", ptr " + dstTmp);
        fn.emit(nextLen + " = add i64 " + len + ", 1");
        fn.emit("store i64 " + nextLen + ", ptr " + lenAddr);
        fn.emit("store " + intType + " " + q + ", ptr " + curAddr);
        fn.emit(cont + " = icmp ne " + intType + " " + q + ", 0");
        fn.emitTerminator("br i1 " + cont + ", label %" + loopLbl + ", label %" + (signed ? signLbl : revInitLbl));

        if (signed) {
            fn.startBlock(signLbl);
            String addSignLbl = fn.nextLabel("addsign");
            fn.emitTerminator("br i1 " + isNeg + ", label %" + addSignLbl + ", label %" + revInitLbl);

            fn.startBlock(addSignLbl);
            String sl = fn.nextTemp("sl");
            String sp = fn.nextTemp("sp");
            String sl2 = fn.nextTemp("sl2");
            fn.emit(sl + " = load i64, ptr " + lenAddr);
            fn.emit(sp + " = getelementptr i8, ptr " + tmp + ", i64 " + sl);
            fn.emit("store i8 45, ptr " + sp);
            fn.emit(sl2 + " = add i64 " + sl + ", 1");
            fn.emit("store i64 " + sl2 + ", ptr " + lenAddr);
            fn.emitTerminator("br label %" + revInitLbl);
        }

        fn.startBlock(revInitLbl);
        String finalLen = fn.nextTemp("flen");
        fn.emit(finalLen + " = load i64, ptr " + lenAddr);
        emitReverseCopyAndReturnSlice(fn, tmp, finalLen, bufSize, idxAddr);
        module.addFunction(fn);
    }

    private void emitPtrToStringHelper() {
        declareMalloc();
        StringGlobal nul = module.internString("null");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr %p)"
        );
        String tmp = fn.emitEntryAlloca("[24 x i8]", "tmp");
        String curAddr = fn.emitEntryAlloca("i64", "cur");
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");

        String isNull = fn.nextTemp("isnull");
        String nullLbl = fn.nextLabel("p.null");
        String hexInitLbl = fn.nextLabel("p.hexinit");
        String hexLoopLbl = fn.nextLabel("p.hexloop");
        String revInitLbl = fn.nextLabel("p.revinit");

        fn.emit(isNull + " = icmp eq ptr %p, null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + hexInitLbl);

        fn.startBlock(nullLbl);
        LlvmValue nulStr = buildConstantStringValue(nul, fn);
        fn.emitTerminator("ret " + nulStr.typed());

        fn.startBlock(hexInitLbl);
        String pi = fn.nextTemp("pi");
        fn.emit(pi + " = ptrtoint ptr %p to i64");
        fn.emit("store i64 " + pi + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + lenAddr);
        fn.emitTerminator("br label %" + hexLoopLbl);

        fn.startBlock(hexLoopLbl);
        String cur = fn.nextTemp("c");
        String nib = fn.nextTemp("nib");
        String nib8 = fn.nextTemp("nib8");
        String lt10 = fn.nextTemp("lt10");
        String dDec = fn.nextTemp("ddec");
        String dHex = fn.nextTemp("dhex");
        String ch = fn.nextTemp("ch");
        String len = fn.nextTemp("l");
        String tp = fn.nextTemp("tp");
        String nextLen = fn.nextTemp("nl");
        String nextCur = fn.nextTemp("nc");
        String cont = fn.nextTemp("cont");
        fn.emit(cur + " = load i64, ptr " + curAddr);
        fn.emit(nib + " = and i64 " + cur + ", 15");
        fn.emit(nib8 + " = trunc i64 " + nib + " to i8");
        fn.emit(lt10 + " = icmp ult i8 " + nib8 + ", 10");
        fn.emit(dDec + " = add i8 " + nib8 + ", 48");
        fn.emit(dHex + " = add i8 " + nib8 + ", 87");
        fn.emit(ch + " = select i1 " + lt10 + ", i8 " + dDec + ", i8 " + dHex);
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(tp + " = getelementptr i8, ptr " + tmp + ", i64 " + len);
        fn.emit("store i8 " + ch + ", ptr " + tp);
        fn.emit(nextLen + " = add i64 " + len + ", 1");
        fn.emit("store i64 " + nextLen + ", ptr " + lenAddr);
        fn.emit(nextCur + " = lshr i64 " + cur + ", 4");
        fn.emit("store i64 " + nextCur + ", ptr " + curAddr);
        fn.emit(cont + " = icmp ne i64 " + nextCur + ", 0");
        fn.emitTerminator("br i1 " + cont + ", label %" + hexLoopLbl + ", label %" + revInitLbl);

        fn.startBlock(revInitLbl);
        String l0 = fn.nextTemp("l0");
        String px = fn.nextTemp("px");
        String l1 = fn.nextTemp("l1");
        String p0 = fn.nextTemp("p0");
        String finalLen = fn.nextTemp("flen");
        fn.emit(l0 + " = load i64, ptr " + lenAddr);
        fn.emit(px + " = getelementptr i8, ptr " + tmp + ", i64 " + l0);
        fn.emit("store i8 120, ptr " + px);
        fn.emit(l1 + " = add i64 " + l0 + ", 1");
        fn.emit(p0 + " = getelementptr i8, ptr " + tmp + ", i64 " + l1);
        fn.emit("store i8 48, ptr " + p0);
        fn.emit(finalLen + " = add i64 " + l0 + ", 2");
        emitReverseCopyAndReturnSlice(fn, tmp, finalLen, 24, idxAddr);
        module.addFunction(fn);
    }

    private void emitReverseCopyAndReturnSlice(
            FunctionBuilder fn,
            String tmpBuf,
            String finalLen,
            int allocBytes,
            String idxAddr
    ) {
        String revCondLbl = fn.nextLabel("rev.cond");
        String revBodyLbl = fn.nextLabel("rev.body");
        String doneLbl = fn.nextLabel("done");

        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @malloc(i64 " + allocBytes + ")");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(revCondLbl);
        String i = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + finalLen);
        fn.emitTerminator("br i1 " + cmp + ", label %" + revBodyLbl + ", label %" + doneLbl);

        fn.startBlock(revBodyLbl);
        String lastIdx = fn.nextTemp("li");
        String srcIdx = fn.nextTemp("si");
        String srcPtr = fn.nextTemp("srcp");
        String ch = fn.nextTemp("ch");
        String dstPtr = fn.nextTemp("dstp");
        String nextI = fn.nextTemp("ni");
        fn.emit(lastIdx + " = sub i64 " + finalLen + ", 1");
        fn.emit(srcIdx + " = sub i64 " + lastIdx + ", " + i);
        fn.emit(srcPtr + " = getelementptr i8, ptr " + tmpBuf + ", i64 " + srcIdx);
        fn.emit(ch + " = load i8, ptr " + srcPtr);
        fn.emit(dstPtr + " = getelementptr i8, ptr " + buf + ", i64 " + i);
        fn.emit("store i8 " + ch + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + revCondLbl);

        fn.startBlock(doneLbl);
        String nulPtr = fn.nextTemp("nul");
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, finalLen, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
    }

    private void emitCharToStringHelper() {
        declareMalloc();
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 %cp)"
        );
        String lenAddr = fn.emitEntryAlloca("i64", "len");
        String buf = fn.nextTemp("buf");
        fn.emit(buf + " = call ptr @malloc(i64 5)");

        String c1Lbl = fn.nextLabel("utf1");
        String chk2Lbl = fn.nextLabel("chk2");
        String c2Lbl = fn.nextLabel("utf2");
        String chk3Lbl = fn.nextLabel("chk3");
        String c3Lbl = fn.nextLabel("utf3");
        String c4Lbl = fn.nextLabel("utf4");
        String doneLbl = fn.nextLabel("done");

        String le7f = fn.nextTemp("le7f");
        fn.emit(le7f + " = icmp ule i32 %cp, 127");
        fn.emitTerminator("br i1 " + le7f + ", label %" + c1Lbl + ", label %" + chk2Lbl);

        fn.startBlock(c1Lbl);
        String b10 = fn.nextTemp("b");
        fn.emit(b10 + " = trunc i32 %cp to i8");
        fn.emit("store i8 " + b10 + ", ptr " + buf);
        fn.emit("store i64 1, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(chk2Lbl);
        String le7ff = fn.nextTemp("le7ff");
        fn.emit(le7ff + " = icmp ule i32 %cp, 2047");
        fn.emitTerminator("br i1 " + le7ff + ", label %" + c2Lbl + ", label %" + chk3Lbl);

        fn.startBlock(c2Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 6, 0x1F, 0xC0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 2, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(chk3Lbl);
        String leffff = fn.nextTemp("leffff");
        fn.emit(leffff + " = icmp ule i32 %cp, 65535");
        fn.emitTerminator("br i1 " + leffff + ", label %" + c3Lbl + ", label %" + c4Lbl);

        fn.startBlock(c3Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 12, 0x0F, 0xE0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 6, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 2, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 3, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(c4Lbl);
        emitUtf8StoreByte(fn, buf, 0, "%cp", 18, 0x07, 0xF0);
        emitUtf8StoreByte(fn, buf, 1, "%cp", 12, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 2, "%cp", 6, 0x3F, 0x80);
        emitUtf8StoreByte(fn, buf, 3, "%cp", 0, 0x3F, 0x80);
        fn.emit("store i64 4, ptr " + lenAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String len = fn.nextTemp("len");
        String nul = fn.nextTemp("nul");
        fn.emit(len + " = load i64, ptr " + lenAddr);
        fn.emit(nul + " = getelementptr i8, ptr " + buf + ", i64 " + len);
        fn.emit("store i8 0, ptr " + nul);
        String packed = packSlice(fn, buf, len, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitUtf8StoreByte(FunctionBuilder fn, String buf, int offset, String cp, int shift, int mask, int prefix) {
        String shifted = cp;
        if (shift > 0) {
            shifted = fn.nextTemp("sh");
            fn.emit(shifted + " = lshr i32 " + cp + ", " + shift);
        }
        String masked = fn.nextTemp("mk");
        String combined = fn.nextTemp("cb");
        String b = fn.nextTemp("b");
        String p = fn.nextTemp("p");
        fn.emit(masked + " = and i32 " + shifted + ", " + mask);
        fn.emit(combined + " = or i32 " + masked + ", " + prefix);
        fn.emit(b + " = trunc i32 " + combined + " to i8");
        fn.emit(p + " = getelementptr i8, ptr " + buf + ", i64 " + offset);
        fn.emit("store i8 " + b + ", ptr " + p);
    }

    private void emitF64ToStringHelper() {
        declareMalloc();
        module.declareExtern("snprintf", "declare i32 @snprintf(ptr, i64, ptr, ...)");
        StringGlobal fmt = module.internString("%g");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double %val)"
        );
        String buf = fn.nextTemp("buf");
        String n = fn.nextTemp("n");
        String neg = fn.nextTemp("neg");
        String clamped = fn.nextTemp("cl");
        String len = fn.nextTemp("len");
        fn.emit(buf + " = call ptr @malloc(i64 64)");
        fn.emit(n + " = call i32 (ptr, i64, ptr, ...) @snprintf(ptr " + buf + ", i64 64, ptr " + fmt.globalName() + ", double %val)");
        fn.emit(neg + " = icmp slt i32 " + n + ", 0");
        fn.emit(clamped + " = select i1 " + neg + ", i32 0, i32 " + n);
        fn.emit(len + " = zext i32 " + clamped + " to i64");
        String packed = packSlice(fn, buf, len, "s");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    /**
     * Portable, pure-LLVM-IR IEEE 754 binary128 ({@code fp128}) formatter preserving up to 34
     * significant decimal digits across the entire quad-precision exponent range
     * ({@code 1e-4951 .. 1.1897e+4932}) without relying on platform {@code long double} ABI or libquadmath.
     */
    /**
     * Pure-LLVM-IR IEEE 754 binary128 comparison without external soft-float builtins
     * ({@code __eqtf2}/{@code __gttf2}/{@code __unordtf2}), returning:
     * {@code -1} ({@code a < b}), {@code 0} ({@code a == b}, including {@code +0 == -0}),
     * {@code 1} ({@code a > b}), or {@code 2} (unordered / NaN).
     */
    private void emitF128CmpHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + F128_CMP_FN + "(fp128 %a, fp128 %b) inlinehint"
        );
        // SIGN_MASK = 2^127 - 1 = 170141183460469231731687303715884105727
        // INF_BITS  = 0x7FFF << 112 = 170135991163610696904058773219554885632
        String signMask = "170141183460469231731687303715884105727";
        String infBits = "170135991163610696904058773219554885632";

        String ab = fn.nextTemp("ab");
        String bb = fn.nextTemp("bb");
        String aAbs = fn.nextTemp("aabs");
        String bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan");
        String bNan = fn.nextTemp("bnan");
        String unord = fn.nextTemp("unord");
        String aNeg = fn.nextTemp("aneg");
        String bNeg = fn.nextTemp("bneg");
        String aNegK = fn.nextTemp("anegk");
        String bNegK = fn.nextTemp("bnegk");
        String aKey = fn.nextTemp("akey");
        String bKey = fn.nextTemp("bkey");
        String isLt = fn.nextTemp("lt");
        String isGt = fn.nextTemp("gt");
        String r1 = fn.nextTemp("r1");
        String r2 = fn.nextTemp("r2");
        String res = fn.nextTemp("res");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(aAbs + " = and i128 " + ab + ", " + signMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + signMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(unord + " = or i1 " + aNan + ", " + bNan);
        fn.emit(aNeg + " = icmp slt i128 " + ab + ", 0");
        fn.emit(bNeg + " = icmp slt i128 " + bb + ", 0");
        fn.emit(aNegK + " = sub i128 0, " + aAbs);
        fn.emit(bNegK + " = sub i128 0, " + bAbs);
        fn.emit(aKey + " = select i1 " + aNeg + ", i128 " + aNegK + ", i128 " + aAbs);
        fn.emit(bKey + " = select i1 " + bNeg + ", i128 " + bNegK + ", i128 " + bAbs);
        fn.emit(isLt + " = icmp slt i128 " + aKey + ", " + bKey);
        fn.emit(isGt + " = icmp sgt i128 " + aKey + ", " + bKey);
        fn.emit(r1 + " = select i1 " + isGt + ", i32 1, i32 0");
        fn.emit(r2 + " = select i1 " + isLt + ", i32 -1, i32 " + r1);
        fn.emit(res + " = select i1 " + unord + ", i32 2, i32 " + r2);
        fn.emitTerminator("ret i32 " + res);
        module.addFunction(fn);
    }

    private String emitCtlz128Via64(FunctionBuilder fn, String val128) {
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        String hi128 = fn.nextTemp("cz.hi128");
        String hi = fn.nextTemp("cz.hi");
        String lo = fn.nextTemp("cz.lo");
        String hiZero = fn.nextTemp("cz.hiz");
        String lzh = fn.nextTemp("cz.lzh");
        String lzl = fn.nextTemp("cz.lzl");
        String lzlP64 = fn.nextTemp("cz.lzl64");
        String lz64 = fn.nextTemp("cz.lz64");
        String lz32 = fn.nextTemp("cz.lz32");
        fn.emit(hi128 + " = lshr i128 " + val128 + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(lo + " = trunc i128 " + val128 + " to i64");
        fn.emit(hiZero + " = icmp eq i64 " + hi + ", 0");
        fn.emit(lzh + " = call i64 @llvm.ctlz.i64(i64 " + hi + ", i1 false)");
        fn.emit(lzl + " = call i64 @llvm.ctlz.i64(i64 " + lo + ", i1 false)");
        fn.emit(lzlP64 + " = add i64 " + lzl + ", 64");
        fn.emit(lz64 + " = select i1 " + hiZero + ", i64 " + lzlP64 + ", i64 " + lzh);
        fn.emit(lz32 + " = trunc i64 " + lz64 + " to i32");
        return lz32;
    }

    /**
     * Bit-exact pure-LLVM-IR IEEE 754 binary128 -> binary64/32/16/bfloat16 conversion (returns raw bits in i64)
     * without external {@code __trunctf*} builtins.
     */
    private void emitF128ToIeeeBitsHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + F128_TO_IEEE_BITS_FN + "(fp128 %x, i32 %expBits, i32 %fracBits)"
        );
        // FRAC128_MASK = (1 << 112) - 1 = 5192296858534827628530496329220095
        // IMPLICIT_1   = 1 << 112       = 5192296858534827628530496329220096
        String fracMask = "5192296858534827628530496329220095";
        String impOne = "5192296858534827628530496329220096";

        String bits = fn.nextTemp("b");
        String signSh = fn.nextTemp("ssh");
        String sign64 = fn.nextTemp("s64");
        String expSh = fn.nextTemp("esh");
        String expAnd = fn.nextTemp("eand");
        String exp128 = fn.nextTemp("e128");
        String frac128 = fn.nextTemp("f128");
        String em1 = fn.nextTemp("em1");
        String biasSh = fn.nextTemp("bsh");
        String bias = fn.nextTemp("bias");
        String minExp = fn.nextTemp("minexp");
        String infSh = fn.nextTemp("ish");
        String infExp32 = fn.nextTemp("ie32");
        String infExp64 = fn.nextTemp("ie64");
        String tot32 = fn.nextTemp("t32");
        String tot64 = fn.nextTemp("t64");
        String frac64 = fn.nextTemp("f64");
        String signPos = fn.nextTemp("spos");

        fn.emit(bits + " = bitcast fp128 %x to i128");
        fn.emit(signSh + " = lshr i128 " + bits + ", 127");
        fn.emit(sign64 + " = trunc i128 " + signSh + " to i64");
        fn.emit(expSh + " = lshr i128 " + bits + ", 112");
        fn.emit(expAnd + " = and i128 " + expSh + ", 32767");
        fn.emit(exp128 + " = trunc i128 " + expAnd + " to i32");
        fn.emit(frac128 + " = and i128 " + bits + ", " + fracMask);
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(biasSh + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + biasSh + ", 1");
        fn.emit(minExp + " = sub i32 1, " + bias);
        fn.emit(infSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infSh + ", 1");
        fn.emit(infExp64 + " = zext i32 " + infExp32 + " to i64");
        fn.emit(tot32 + " = add i32 %expBits, %fracBits");
        fn.emit(tot64 + " = zext i32 " + tot32 + " to i64");
        fn.emit(frac64 + " = zext i32 %fracBits to i64");
        fn.emit(signPos + " = shl i64 " + sign64 + ", " + tot64);

        String specLbl = fn.nextLabel("ft.spec");
        String retInfLbl = fn.nextLabel("ft.inf");
        String retNanLbl = fn.nextLabel("ft.nan");
        String finLbl = fn.nextLabel("ft.fin");
        String retZeroLbl = fn.nextLabel("ft.zero");
        String rangeLbl = fn.nextLabel("ft.rng");
        String undChkLbl = fn.nextLabel("ft.und");
        String convLbl = fn.nextLabel("ft.conv");
        String shGe113Lbl = fn.nextLabel("ft.s113");
        String shLt113Lbl = fn.nextLabel("ft.slt");
        String rndLbl = fn.nextLabel("ft.rnd");
        String packSubLbl = fn.nextLabel("ft.psub");
        String packNormLbl = fn.nextLabel("ft.pnorm");
        String packDoneLbl = fn.nextLabel("ft.pdone");

        String isMax = fn.nextTemp("ismax");
        fn.emit(isMax + " = icmp eq i32 " + exp128 + ", 32767");
        fn.emitTerminator("br i1 " + isMax + ", label %" + specLbl + ", label %" + finLbl);

        fn.startBlock(specLbl);
        String fz = fn.nextTemp("fz");
        fn.emit(fz + " = icmp eq i128 " + frac128 + ", 0");
        fn.emitTerminator("br i1 " + fz + ", label %" + retInfLbl + ", label %" + retNanLbl);

        fn.startBlock(retInfLbl);
        String infPos = fn.nextTemp("ipos");
        String infRes = fn.nextTemp("ires");
        fn.emit(infPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(infRes + " = or i64 " + signPos + ", " + infPos);
        fn.emitTerminator("ret i64 " + infRes);

        fn.startBlock(retNanLbl);
        String nanPos = fn.nextTemp("npos");
        String fm1 = fn.nextTemp("fm1");
        String qbit = fn.nextTemp("qbit");
        String n1 = fn.nextTemp("n1");
        String n2 = fn.nextTemp("n2");
        fn.emit(nanPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(fm1 + " = sub i64 " + frac64 + ", 1");
        fn.emit(qbit + " = shl i64 1, " + fm1);
        fn.emit(n1 + " = or i64 " + signPos + ", " + nanPos);
        fn.emit(n2 + " = or i64 " + n1 + ", " + qbit);
        fn.emitTerminator("ret i64 " + n2);

        fn.startBlock(finLbl);
        String isZeroExp = fn.nextTemp("iz");
        fn.emit(isZeroExp + " = icmp eq i32 " + exp128 + ", 0");
        fn.emitTerminator("br i1 " + isZeroExp + ", label %" + retZeroLbl + ", label %" + rangeLbl);

        fn.startBlock(retZeroLbl);
        fn.emitTerminator("ret i64 " + signPos);

        fn.startBlock(rangeLbl);
        String unbExp = fn.nextTemp("uexp");
        String gtBias = fn.nextTemp("gtb");
        fn.emit(unbExp + " = sub i32 " + exp128 + ", 16383");
        fn.emit(gtBias + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtBias + ", label %" + retInfLbl + ", label %" + undChkLbl);

        fn.startBlock(undChkLbl);
        String minSub = fn.nextTemp("msub");
        String minSubM1 = fn.nextTemp("msubm1");
        String ltUnd = fn.nextTemp("ltund");
        fn.emit(minSub + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minSubM1 + " = sub i32 " + minSub + ", 1");
        fn.emit(ltUnd + " = icmp slt i32 " + unbExp + ", " + minSubM1);
        fn.emitTerminator("br i1 " + ltUnd + ", label %" + retZeroLbl + ", label %" + convLbl);

        fn.startBlock(convLbl);
        String sig = fn.nextTemp("sig");
        String isNorm = fn.nextTemp("isnorm");
        String nShift = fn.nextTemp("nsh");
        String sDiff = fn.nextTemp("sdiff");
        String sShift = fn.nextTemp("ssh");
        String shift32 = fn.nextTemp("sh32");
        String stExp = fn.nextTemp("stexp");
        String tgtExp = fn.nextTemp("texp");
        String ge113 = fn.nextTemp("ge113");
        fn.emit(sig + " = or i128 " + frac128 + ", " + impOne);
        fn.emit(isNorm + " = icmp sge i32 " + unbExp + ", " + minExp);
        fn.emit(nShift + " = sub i32 112, %fracBits");
        fn.emit(sDiff + " = sub i32 " + unbExp + ", " + minSub);
        fn.emit(sShift + " = sub i32 112, " + sDiff);
        fn.emit(shift32 + " = select i1 " + isNorm + ", i32 " + nShift + ", i32 " + sShift);
        fn.emit(stExp + " = sub i32 " + minExp + ", 1");
        fn.emit(tgtExp + " = select i1 " + isNorm + ", i32 " + unbExp + ", i32 " + stExp);
        fn.emit(ge113 + " = icmp sge i32 " + shift32 + ", 113");
        fn.emitTerminator("br i1 " + ge113 + ", label %" + shGe113Lbl + ", label %" + shLt113Lbl);

        fn.startBlock(shGe113Lbl);
        String rs113 = fn.nextTemp("rs113");
        fn.emit(rs113 + " = icmp ne i128 " + frac128 + ", 0");
        fn.emitTerminator("br label %" + rndLbl);

        fn.startBlock(shLt113Lbl);
        String sh128 = fn.nextTemp("sh128");
        String q128 = fn.nextTemp("q128");
        String qLt = fn.nextTemp("qlt");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hbLt = fn.nextTemp("hblt");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rsLt = fn.nextTemp("rslt");
        fn.emit(sh128 + " = zext i32 " + shift32 + " to i128");
        fn.emit(q128 + " = lshr i128 " + sig + ", " + sh128);
        fn.emit(qLt + " = trunc i128 " + q128 + " to i64");
        fn.emit(sm1 + " = sub i128 " + sh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + sig + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hbLt + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + sig + ", " + rm);
        fn.emit(rsLt + " = icmp ne i128 " + rAnd + ", 0");
        fn.emitTerminator("br label %" + rndLbl);

        fn.startBlock(rndLbl);
        String qPhi = fn.nextTemp("qphi");
        String hbPhi = fn.nextTemp("hbphi");
        String rsPhi = fn.nextTemp("rsphi");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qRnd = fn.nextTemp("qrnd");
        String isSubF = fn.nextTemp("issubf");
        fn.emit(qPhi + " = phi i64 [ 0, %" + shGe113Lbl + " ], [ " + qLt + ", %" + shLt113Lbl + " ]");
        fn.emit(hbPhi + " = phi i1 [ true, %" + shGe113Lbl + " ], [ " + hbLt + ", %" + shLt113Lbl + " ]");
        fn.emit(rsPhi + " = phi i1 [ " + rs113 + ", %" + shGe113Lbl + " ], [ " + rsLt + ", %" + shLt113Lbl + " ]");
        fn.emit(qLsb + " = and i64 " + qPhi + ", 1");
        fn.emit(qOdd + " = icmp ne i64 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rsPhi + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hbPhi + ", " + tos);
        fn.emit(qp1 + " = add i64 " + qPhi + ", 1");
        fn.emit(qRnd + " = select i1 " + rndUp + ", i64 " + qp1 + ", i64 " + qPhi);
        fn.emit(isSubF + " = icmp slt i32 " + tgtExp + ", " + minExp);
        fn.emitTerminator("br i1 " + isSubF + ", label %" + packSubLbl + ", label %" + packNormLbl);

        fn.startBlock(packSubLbl);
        String oshf = fn.nextTemp("oshf");
        String sCar = fn.nextTemp("scar");
        String sBe = fn.nextTemp("sbe");
        String sFr = fn.nextTemp("sfr");
        fn.emit(oshf + " = shl i64 1, " + frac64);
        fn.emit(sCar + " = icmp uge i64 " + qRnd + ", " + oshf);
        fn.emit(sBe + " = select i1 " + sCar + ", i64 1, i64 0");
        fn.emit(sFr + " = select i1 " + sCar + ", i64 0, i64 " + qRnd);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packNormLbl);
        String fp1 = fn.nextTemp("fp1");
        String oshfp1 = fn.nextTemp("oshfp1");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String teP1 = fn.nextTemp("tep1");
        String teFin = fn.nextTemp("tefin");
        String nOvf = fn.nextTemp("novf");
        String be32 = fn.nextTemp("be32");
        String be64 = fn.nextTemp("be64");
        String fm0 = fn.nextTemp("fm0");
        String fm = fn.nextTemp("fm");
        String nFrRaw = fn.nextTemp("nfrr");
        String nBe = fn.nextTemp("nbe");
        String nFr = fn.nextTemp("nfr");
        fn.emit(fp1 + " = add i64 " + frac64 + ", 1");
        fn.emit(oshfp1 + " = shl i64 1, " + fp1);
        fn.emit(nCar + " = icmp uge i64 " + qRnd + ", " + oshfp1);
        fn.emit(qHalf + " = lshr i64 " + qRnd + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i64 " + qHalf + ", i64 " + qRnd);
        fn.emit(teP1 + " = add i32 " + tgtExp + ", 1");
        fn.emit(teFin + " = select i1 " + nCar + ", i32 " + teP1 + ", i32 " + tgtExp);
        fn.emit(nOvf + " = icmp sgt i32 " + teFin + ", " + bias);
        fn.emit(be32 + " = add i32 " + teFin + ", " + bias);
        fn.emit(be64 + " = zext i32 " + be32 + " to i64");
        fn.emit(fm0 + " = shl i64 1, " + frac64);
        fn.emit(fm + " = sub i64 " + fm0 + ", 1");
        fn.emit(nFrRaw + " = and i64 " + qNorm + ", " + fm);
        fn.emit(nBe + " = select i1 " + nOvf + ", i64 " + infExp64 + ", i64 " + be64);
        fn.emit(nFr + " = select i1 " + nOvf + ", i64 0, i64 " + nFrRaw);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packDoneLbl);
        String fBe = fn.nextTemp("fbe");
        String fFr = fn.nextTemp("ffr");
        String ePos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String res = fn.nextTemp("res");
        fn.emit(fBe + " = phi i64 [ " + sBe + ", %" + packSubLbl + " ], [ " + nBe + ", %" + packNormLbl + " ]");
        fn.emit(fFr + " = phi i64 [ " + sFr + ", %" + packSubLbl + " ], [ " + nFr + ", %" + packNormLbl + " ]");
        fn.emit(ePos + " = shl i64 " + fBe + ", " + frac64);
        fn.emit(se + " = or i64 " + signPos + ", " + ePos);
        fn.emit(res + " = or i64 " + se + ", " + fFr);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary64 -> binary128 widening without {@code __extenddftf2}.
     */
    private void emitF64ToF128Helper() {
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F64_TO_F128_FN + "(double %x)"
        );
        String bits = fn.nextTemp("b");
        String sign = fn.nextTemp("sgn");
        String sign128 = fn.nextTemp("s128");
        String signPos = fn.nextTemp("spos");
        String expSh = fn.nextTemp("esh");
        String exp64 = fn.nextTemp("e64");
        String frac64 = fn.nextTemp("f64");
        fn.emit(bits + " = bitcast double %x to i64");
        fn.emit(sign + " = lshr i64 " + bits + ", 63");
        fn.emit(sign128 + " = zext i64 " + sign + " to i128");
        fn.emit(signPos + " = shl i128 " + sign128 + ", 127");
        fn.emit(expSh + " = lshr i64 " + bits + ", 52");
        fn.emit(exp64 + " = and i64 " + expSh + ", 2047");
        fn.emit(frac64 + " = and i64 " + bits + ", 4503599627370495");

        String specLbl = fn.nextLabel("d2q.spec");
        String finLbl = fn.nextLabel("d2q.fin");
        String subOrZLbl = fn.nextLabel("d2q.subz");
        String zeroLbl = fn.nextLabel("d2q.zero");
        String subLbl = fn.nextLabel("d2q.sub");
        String normLbl = fn.nextLabel("d2q.norm");

        String isMax = fn.nextTemp("ismax");
        fn.emit(isMax + " = icmp eq i64 " + exp64 + ", 2047");
        fn.emitTerminator("br i1 " + isMax + ", label %" + specLbl + ", label %" + finLbl);

        fn.startBlock(specLbl);
        String isInf = fn.nextTemp("isinf");
        String f128 = fn.nextTemp("f128");
        String fSh = fn.nextTemp("fsh");
        String qNan = fn.nextTemp("qnan");
        String spFr = fn.nextTemp("spfr");
        String infE = fn.nextTemp("infe");
        String sp1 = fn.nextTemp("sp1");
        String sp2 = fn.nextTemp("sp2");
        String spRes = fn.nextTemp("spres");
        fn.emit(isInf + " = icmp eq i64 " + frac64 + ", 0");
        fn.emit(f128 + " = zext i64 " + frac64 + " to i128");
        fn.emit(fSh + " = shl i128 " + f128 + ", 60");
        // 1 << 111 = 2596148429267413814265248164610048
        fn.emit(qNan + " = or i128 " + fSh + ", 2596148429267413814265248164610048");
        fn.emit(spFr + " = select i1 " + isInf + ", i128 0, i128 " + qNan);
        // 0x7FFF << 112 = 170135991163610696904058773219554885632
        fn.emit(infE + " = or i128 " + signPos + ", 170135991163610696904058773219554885632");
        fn.emit(sp1 + " = or i128 " + infE + ", " + spFr);
        fn.emit(spRes + " = bitcast i128 " + sp1 + " to fp128");
        fn.emitTerminator("ret fp128 " + spRes);

        fn.startBlock(finLbl);
        String isE0 = fn.nextTemp("ise0");
        fn.emit(isE0 + " = icmp eq i64 " + exp64 + ", 0");
        fn.emitTerminator("br i1 " + isE0 + ", label %" + subOrZLbl + ", label %" + normLbl);

        fn.startBlock(subOrZLbl);
        String isZ = fn.nextTemp("isz");
        fn.emit(isZ + " = icmp eq i64 " + frac64 + ", 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + subLbl);

        fn.startBlock(zeroLbl);
        String zRes = fn.nextTemp("zres");
        fn.emit(zRes + " = bitcast i128 " + signPos + " to fp128");
        fn.emitTerminator("ret fp128 " + zRes);

        fn.startBlock(subLbl);
        String lz = fn.nextTemp("lz");
        String sh = fn.nextTemp("sh");
        String nfSh = fn.nextTemp("nfsh");
        String nf = fn.nextTemp("nf");
        String nf128 = fn.nextTemp("nf128");
        String nfPos = fn.nextTemp("nfpos");
        String se128 = fn.nextTemp("se128");
        String se128z = fn.nextTemp("se128z");
        String sePos = fn.nextTemp("sepos");
        String s1 = fn.nextTemp("s1");
        String s2 = fn.nextTemp("s2");
        String sRes = fn.nextTemp("sres");
        fn.emit(lz + " = call i64 @llvm.ctlz.i64(i64 " + frac64 + ", i1 true)");
        fn.emit(sh + " = sub i64 " + lz + ", 11");
        fn.emit(nfSh + " = shl i64 " + frac64 + ", " + sh);
        fn.emit(nf + " = and i64 " + nfSh + ", 4503599627370495");
        fn.emit(nf128 + " = zext i64 " + nf + " to i128");
        fn.emit(nfPos + " = shl i128 " + nf128 + ", 60");
        // -1022 - sh + 16383 = 15361 - sh
        fn.emit(se128 + " = sub i64 15361, " + sh);
        fn.emit(se128z + " = zext i64 " + se128 + " to i128");
        fn.emit(sePos + " = shl i128 " + se128z + ", 112");
        fn.emit(s1 + " = or i128 " + signPos + ", " + sePos);
        fn.emit(s2 + " = or i128 " + s1 + ", " + nfPos);
        fn.emit(sRes + " = bitcast i128 " + s2 + " to fp128");
        fn.emitTerminator("ret fp128 " + sRes);

        fn.startBlock(normLbl);
        // exp128 = exp64 + 15360
        String ne64 = fn.nextTemp("ne64");
        String ne128 = fn.nextTemp("ne128");
        String nePos = fn.nextTemp("nepos");
        String nfr128 = fn.nextTemp("nfr128");
        String nfrPos = fn.nextTemp("nfrpos");
        String n1 = fn.nextTemp("n1");
        String n2 = fn.nextTemp("n2");
        String nRes = fn.nextTemp("nres");
        fn.emit(ne64 + " = add i64 " + exp64 + ", 15360");
        fn.emit(ne128 + " = zext i64 " + ne64 + " to i128");
        fn.emit(nePos + " = shl i128 " + ne128 + ", 112");
        fn.emit(nfr128 + " = zext i64 " + frac64 + " to i128");
        fn.emit(nfrPos + " = shl i128 " + nfr128 + ", 60");
        fn.emit(n1 + " = or i128 " + signPos + ", " + nePos);
        fn.emit(n2 + " = or i128 " + n1 + ", " + nfrPos);
        fn.emit(nRes + " = bitcast i128 " + n2 + " to fp128");
        fn.emitTerminator("ret fp128 " + nRes);
        module.addFunction(fn);
    }

    /**
     * Pure-LLVM-IR IEEE 754 binary128 -> i128 truncation without {@code __fixtf*} builtins.
     */
    private void emitF128ToI128Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i128 @" + F128_TO_I128_FN + "(fp128 %x, i1 %signed)"
        );
        String fracMask = "5192296858534827628530496329220095";
        String impOne = "5192296858534827628530496329220096";

        String bits = fn.nextTemp("b");
        String isNeg = fn.nextTemp("neg");
        String expSh = fn.nextTemp("esh");
        String expAnd = fn.nextTemp("eand");
        String exp128 = fn.nextTemp("e128");
        String frac128 = fn.nextTemp("f128");
        String ltBias = fn.nextTemp("ltb");
        String isSpec = fn.nextTemp("issp");
        String badExp = fn.nextTemp("bad");

        String retZeroLbl = fn.nextLabel("q2i.zero");
        String okLbl = fn.nextLabel("q2i.ok");
        String shlLbl = fn.nextLabel("q2i.shl");
        String shrLbl = fn.nextLabel("q2i.shr");
        String doneLbl = fn.nextLabel("q2i.done");

        fn.emit(bits + " = bitcast fp128 %x to i128");
        fn.emit(isNeg + " = icmp slt i128 " + bits + ", 0");
        fn.emit(expSh + " = lshr i128 " + bits + ", 112");
        fn.emit(expAnd + " = and i128 " + expSh + ", 32767");
        fn.emit(exp128 + " = trunc i128 " + expAnd + " to i32");
        fn.emit(frac128 + " = and i128 " + bits + ", " + fracMask);
        fn.emit(ltBias + " = icmp slt i32 " + exp128 + ", 16383");
        fn.emit(isSpec + " = icmp sge i32 " + exp128 + ", 16511");
        fn.emit(badExp + " = or i1 " + ltBias + ", " + isSpec);
        fn.emitTerminator("br i1 " + badExp + ", label %" + retZeroLbl + ", label %" + okLbl);

        fn.startBlock(retZeroLbl);
        fn.emitTerminator("ret i128 0");

        fn.startBlock(okLbl);
        String unbExp = fn.nextTemp("uexp");
        String sig = fn.nextTemp("sig");
        String ge112 = fn.nextTemp("ge112");
        fn.emit(unbExp + " = sub i32 " + exp128 + ", 16383");
        fn.emit(sig + " = or i128 " + frac128 + ", " + impOne);
        fn.emit(ge112 + " = icmp sge i32 " + unbExp + ", 112");
        fn.emitTerminator("br i1 " + ge112 + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh128 = fn.nextTemp("lsh128");
        String magL = fn.nextTemp("magl");
        fn.emit(lsh32 + " = sub i32 " + unbExp + ", 112");
        fn.emit(lsh128 + " = zext i32 " + lsh32 + " to i128");
        fn.emit(magL + " = shl i128 " + sig + ", " + lsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String magR = fn.nextTemp("magr");
        fn.emit(rsh32 + " = sub i32 112, " + unbExp);
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(magR + " = lshr i128 " + sig + ", " + rsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String mag = fn.nextTemp("mag");
        String negMag = fn.nextTemp("nmag");
        String doNeg = fn.nextTemp("dneg");
        String res = fn.nextTemp("res");
        fn.emit(mag + " = phi i128 [ " + magL + ", %" + shlLbl + " ], [ " + magR + ", %" + shrLbl + " ]");
        fn.emit(negMag + " = sub i128 0, " + mag);
        fn.emit(doNeg + " = and i1 %signed, " + isNeg);
        fn.emit(res + " = select i1 " + doNeg + ", i128 " + negMag + ", i128 " + mag);
        fn.emitTerminator("ret i128 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR i128/u128 -> IEEE 754 binary64/32/16/bfloat16 conversion (returns raw bits in i64)
     * without {@code __floatti*} / {@code __floatunti*} builtins.
     */
    private void emitI128ToIeeeBitsHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + I128_TO_IEEE_BITS_FN + "(i128 %v, i1 %signed, i32 %expBits, i32 %fracBits)"
        );
        String isZ = fn.nextTemp("isz");
        String zeroLbl = fn.nextLabel("i2f.zero");
        String nzLbl = fn.nextLabel("i2f.nz");
        String retInfLbl = fn.nextLabel("i2f.inf");
        String packLbl = fn.nextLabel("i2f.pack");
        String shlLbl = fn.nextLabel("i2f.shl");
        String shrLbl = fn.nextLabel("i2f.shr");
        String finishLbl = fn.nextLabel("i2f.fin");

        fn.emit(isZ + " = icmp eq i128 %v, 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret i64 0");

        fn.startBlock(nzLbl);
        String vNeg = fn.nextTemp("vneg");
        String sign = fn.nextTemp("sgn");
        String negV = fn.nextTemp("negv");
        String mag = fn.nextTemp("mag");
        fn.emit(vNeg + " = icmp slt i128 %v, 0");
        fn.emit(sign + " = and i1 %signed, " + vNeg);
        fn.emit(negV + " = sub i128 0, %v");
        fn.emit(mag + " = select i1 " + sign + ", i128 " + negV + ", i128 %v");
        String lz = emitCtlz128Via64(fn, mag);
        String unbExp = fn.nextTemp("uexp");
        String em1 = fn.nextTemp("em1");
        String biasSh = fn.nextTemp("bsh");
        String bias = fn.nextTemp("bias");
        String infSh = fn.nextTemp("ish");
        String infExp32 = fn.nextTemp("ie32");
        String infExp64 = fn.nextTemp("ie64");
        String tot32 = fn.nextTemp("t32");
        String tot64 = fn.nextTemp("t64");
        String frac64 = fn.nextTemp("f64");
        String sign64 = fn.nextTemp("s64");
        String signPos = fn.nextTemp("spos");
        String gtBias = fn.nextTemp("gtb");
        fn.emit(unbExp + " = sub i32 127, " + lz);
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(biasSh + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + biasSh + ", 1");
        fn.emit(infSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infSh + ", 1");
        fn.emit(infExp64 + " = zext i32 " + infExp32 + " to i64");
        fn.emit(tot32 + " = add i32 %expBits, %fracBits");
        fn.emit(tot64 + " = zext i32 " + tot32 + " to i64");
        fn.emit(frac64 + " = zext i32 %fracBits to i64");
        fn.emit(sign64 + " = zext i1 " + sign + " to i64");
        fn.emit(signPos + " = shl i64 " + sign64 + ", " + tot64);
        fn.emit(gtBias + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtBias + ", label %" + retInfLbl + ", label %" + packLbl);

        fn.startBlock(retInfLbl);
        String infPos = fn.nextTemp("ipos");
        String infRes = fn.nextTemp("ires");
        fn.emit(infPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(infRes + " = or i64 " + signPos + ", " + infPos);
        fn.emitTerminator("ret i64 " + infRes);

        fn.startBlock(packLbl);
        String leFrac = fn.nextTemp("lefr");
        fn.emit(leFrac + " = icmp sle i32 " + unbExp + ", %fracBits");
        fn.emitTerminator("br i1 " + leFrac + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh64 = fn.nextTemp("lsh64");
        String mag64 = fn.nextTemp("m64");
        String qL = fn.nextTemp("ql");
        fn.emit(lsh32 + " = sub i32 %fracBits, " + unbExp);
        fn.emit(lsh64 + " = zext i32 " + lsh32 + " to i64");
        fn.emit(mag64 + " = trunc i128 " + mag + " to i64");
        fn.emit(qL + " = shl i64 " + mag64 + ", " + lsh64);
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String q128 = fn.nextTemp("q128");
        String qRaw = fn.nextTemp("qraw");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hb = fn.nextTemp("hb");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rs = fn.nextTemp("rs");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qR = fn.nextTemp("qr");
        fn.emit(rsh32 + " = sub i32 " + unbExp + ", %fracBits");
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(q128 + " = lshr i128 " + mag + ", " + rsh128);
        fn.emit(qRaw + " = trunc i128 " + q128 + " to i64");
        fn.emit(sm1 + " = sub i128 " + rsh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + mag + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hb + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + mag + ", " + rm);
        fn.emit(rs + " = icmp ne i128 " + rAnd + ", 0");
        fn.emit(qLsb + " = and i64 " + qRaw + ", 1");
        fn.emit(qOdd + " = icmp ne i64 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rs + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hb + ", " + tos);
        fn.emit(qp1 + " = add i64 " + qRaw + ", 1");
        fn.emit(qR + " = select i1 " + rndUp + ", i64 " + qp1 + ", i64 " + qRaw);
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(finishLbl);
        String qPhi = fn.nextTemp("qphi");
        String fp1 = fn.nextTemp("fp1");
        String oshfp1 = fn.nextTemp("oshfp1");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String ueP1 = fn.nextTemp("uep1");
        String ueFin = fn.nextTemp("uefin");
        String nOvf = fn.nextTemp("novf");
        String be32 = fn.nextTemp("be32");
        String be64 = fn.nextTemp("be64");
        String fm0 = fn.nextTemp("fm0");
        String fm = fn.nextTemp("fm");
        String frRaw = fn.nextTemp("frr");
        String fBe = fn.nextTemp("fbe");
        String fFr = fn.nextTemp("ffr");
        String ePos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String res = fn.nextTemp("res");
        fn.emit(qPhi + " = phi i64 [ " + qL + ", %" + shlLbl + " ], [ " + qR + ", %" + shrLbl + " ]");
        fn.emit(fp1 + " = add i64 " + frac64 + ", 1");
        fn.emit(oshfp1 + " = shl i64 1, " + fp1);
        fn.emit(nCar + " = icmp uge i64 " + qPhi + ", " + oshfp1);
        fn.emit(qHalf + " = lshr i64 " + qPhi + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i64 " + qHalf + ", i64 " + qPhi);
        fn.emit(ueP1 + " = add i32 " + unbExp + ", 1");
        fn.emit(ueFin + " = select i1 " + nCar + ", i32 " + ueP1 + ", i32 " + unbExp);
        fn.emit(nOvf + " = icmp sgt i32 " + ueFin + ", " + bias);
        fn.emit(be32 + " = add i32 " + ueFin + ", " + bias);
        fn.emit(be64 + " = zext i32 " + be32 + " to i64");
        fn.emit(fm0 + " = shl i64 1, " + frac64);
        fn.emit(fm + " = sub i64 " + fm0 + ", 1");
        fn.emit(frRaw + " = and i64 " + qNorm + ", " + fm);
        fn.emit(fBe + " = select i1 " + nOvf + ", i64 " + infExp64 + ", i64 " + be64);
        fn.emit(fFr + " = select i1 " + nOvf + ", i64 0, i64 " + frRaw);
        fn.emit(ePos + " = shl i64 " + fBe + ", " + frac64);
        fn.emit(se + " = or i64 " + signPos + ", " + ePos);
        fn.emit(res + " = or i64 " + se + ", " + fFr);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR i128/u128 -> IEEE 754 binary128 conversion without {@code __float*tf} builtins.
     */
    private void emitI128ToF128Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + I128_TO_F128_FN + "(i128 %v, i1 %signed)"
        );
        // FRAC128_MASK = (1 << 112) - 1 = 5192296858534827628530496329220095
        // CARRY_BIT    = 1 << 113       = 10384593717069655257060992658440192
        String fracMask = "5192296858534827628530496329220095";
        String carryBit = "10384593717069655257060992658440192";

        String isZ = fn.nextTemp("isz");
        String zeroLbl = fn.nextLabel("i2q.zero");
        String nzLbl = fn.nextLabel("i2q.nz");
        String shlLbl = fn.nextLabel("i2q.shl");
        String shrLbl = fn.nextLabel("i2q.shr");
        String doneLbl = fn.nextLabel("i2q.done");

        fn.emit(isZ + " = icmp eq i128 %v, 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret fp128 0xL00000000000000000000000000000000");

        fn.startBlock(nzLbl);
        String vNeg = fn.nextTemp("vneg");
        String sign = fn.nextTemp("sgn");
        String negV = fn.nextTemp("negv");
        String mag = fn.nextTemp("mag");
        fn.emit(vNeg + " = icmp slt i128 %v, 0");
        fn.emit(sign + " = and i1 %signed, " + vNeg);
        fn.emit(negV + " = sub i128 0, %v");
        fn.emit(mag + " = select i1 " + sign + ", i128 " + negV + ", i128 %v");
        String lz = emitCtlz128Via64(fn, mag);
        String unbExp = fn.nextTemp("uexp");
        String le112 = fn.nextTemp("le112");
        fn.emit(unbExp + " = sub i32 127, " + lz);
        fn.emit(le112 + " = icmp sle i32 " + unbExp + ", 112");
        fn.emitTerminator("br i1 " + le112 + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh128 = fn.nextTemp("lsh128");
        String qL = fn.nextTemp("ql");
        fn.emit(lsh32 + " = sub i32 112, " + unbExp);
        fn.emit(lsh128 + " = zext i32 " + lsh32 + " to i128");
        fn.emit(qL + " = shl i128 " + mag + ", " + lsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String qRaw = fn.nextTemp("qraw");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hb = fn.nextTemp("hb");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rs = fn.nextTemp("rs");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qR = fn.nextTemp("qr");
        fn.emit(rsh32 + " = sub i32 " + unbExp + ", 112");
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(qRaw + " = lshr i128 " + mag + ", " + rsh128);
        fn.emit(sm1 + " = sub i128 " + rsh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + mag + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hb + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + mag + ", " + rm);
        fn.emit(rs + " = icmp ne i128 " + rAnd + ", 0");
        fn.emit(qLsb + " = and i128 " + qRaw + ", 1");
        fn.emit(qOdd + " = icmp ne i128 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rs + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hb + ", " + tos);
        fn.emit(qp1 + " = add i128 " + qRaw + ", 1");
        fn.emit(qR + " = select i1 " + rndUp + ", i128 " + qp1 + ", i128 " + qRaw);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String qPhi = fn.nextTemp("qphi");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String ueP1 = fn.nextTemp("uep1");
        String ueFin = fn.nextTemp("uefin");
        String be32 = fn.nextTemp("be32");
        String be128 = fn.nextTemp("be128");
        String ePos = fn.nextTemp("epos");
        String fr = fn.nextTemp("fr");
        String s128 = fn.nextTemp("s128");
        String sPos = fn.nextTemp("spos");
        String se = fn.nextTemp("se");
        String bits = fn.nextTemp("bits");
        String res = fn.nextTemp("res");
        fn.emit(qPhi + " = phi i128 [ " + qL + ", %" + shlLbl + " ], [ " + qR + ", %" + shrLbl + " ]");
        fn.emit(nCar + " = icmp uge i128 " + qPhi + ", " + carryBit);
        fn.emit(qHalf + " = lshr i128 " + qPhi + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i128 " + qHalf + ", i128 " + qPhi);
        fn.emit(ueP1 + " = add i32 " + unbExp + ", 1");
        fn.emit(ueFin + " = select i1 " + nCar + ", i32 " + ueP1 + ", i32 " + unbExp);
        fn.emit(be32 + " = add i32 " + ueFin + ", 16383");
        fn.emit(be128 + " = zext i32 " + be32 + " to i128");
        fn.emit(ePos + " = shl i128 " + be128 + ", 112");
        fn.emit(fr + " = and i128 " + qNorm + ", " + fracMask);
        fn.emit(s128 + " = zext i1 " + sign + " to i128");
        fn.emit(sPos + " = shl i128 " + s128 + ", 127");
        fn.emit(se + " = or i128 " + sPos + ", " + ePos);
        fn.emit(bits + " = or i128 " + se + ", " + fr);
        fn.emit(res + " = bitcast i128 " + bits + " to fp128");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }

    private void emitF128ToStringHelper() {
        declareMalloc();
        StringGlobal nanStr = module.internString("NaN");
        StringGlobal infStr = module.internString("Infinity");
        StringGlobal negInfStr = module.internString("-Infinity");
        StringGlobal zeroStr = module.internString("0");
        StringGlobal negZeroStr = module.internString("-0");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F128_TO_STR_FN + "(fp128 %val)"
        );

        // Stack slots (all in entry block)
        String bArr = fn.emitEntryAlloca("[4 x i64]", "b");
        String chunksArr = fn.emitEntryAlloca("[4 x i64]", "chunks");
        String limbsArr = fn.emitEntryAlloca("[9 x i64]", "limbs");
        String digsArr = fn.emitEntryAlloca("[64 x i8]", "digs");
        String t0Arr = fn.emitEntryAlloca("[12 x i8]", "t0");
        String ebufArr = fn.emitEntryAlloca("[8 x i8]", "ebuf");
        String mAddr = fn.emitEntryAlloca("i128", "m");
        String e2Addr = fn.emitEntryAlloca("i32", "e2");
        String scaleAddr = fn.emitEntryAlloca("i32", "scale");
        String lAddr = fn.emitEntryAlloca("i64", "lcnt");
        String ciAddr = fn.emitEntryAlloca("i64", "ci");
        String jAddr = fn.emitEntryAlloca("i64", "j");
        String kAddr = fn.emitEntryAlloca("i64", "k");
        String carryAddr = fn.emitEntryAlloca("i64", "carry");
        String curAddr = fn.emitEntryAlloca("i64", "cur");
        String d0LenAddr = fn.emitEntryAlloca("i64", "d0len");
        String digPosAddr = fn.emitEntryAlloca("i64", "dpos");
        String exp10Addr = fn.emitEntryAlloca("i32", "exp10");
        String sigLenAddr = fn.emitEntryAlloca("i64", "siglen");
        String outPosAddr = fn.emitEntryAlloca("i64", "opos");
        String eLenAddr = fn.emitEntryAlloca("i64", "elen");

        // Unpack fp128 bits
        String bits = fn.nextTemp("bits");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        String lo = fn.nextTemp("lo");
        String sign = fn.nextTemp("sign");
        String expSh = fn.nextTemp("expsh");
        String exp64 = fn.nextTemp("exp64");
        String exp = fn.nextTemp("exp");
        String fracHi = fn.nextTemp("frachi");
        String fhZero = fn.nextTemp("fhz");
        String loZero = fn.nextTemp("loz");
        String fracZero = fn.nextTemp("fracz");

        fn.emit(bits + " = bitcast fp128 %val to i128");
        fn.emit(hi128 + " = lshr i128 " + bits + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(lo + " = trunc i128 " + bits + " to i64");
        fn.emit(sign + " = icmp slt i64 " + hi + ", 0");
        fn.emit(expSh + " = lshr i64 " + hi + ", 48");
        fn.emit(exp64 + " = and i64 " + expSh + ", 32767");
        fn.emit(exp + " = trunc i64 " + exp64 + " to i32");
        fn.emit(fracHi + " = and i64 " + hi + ", 281474976710655");
        fn.emit(fhZero + " = icmp eq i64 " + fracHi + ", 0");
        fn.emit(loZero + " = icmp eq i64 " + lo + ", 0");
        fn.emit(fracZero + " = and i1 " + fhZero + ", " + loZero);

        String specLbl = fn.nextLabel("q.spec");
        String finiteLbl = fn.nextLabel("q.finite");
        String nanLbl = fn.nextLabel("q.nan");
        String infLbl = fn.nextLabel("q.inf");
        String zeroLbl = fn.nextLabel("q.zero");
        String nzLbl = fn.nextLabel("q.nz");
        String subLbl = fn.nextLabel("q.sub");
        String normLbl = fn.nextLabel("q.norm");
        String unpackLbl = fn.nextLabel("q.unpack");

        String isMaxExp = fn.nextTemp("ismaxe");
        fn.emit(isMaxExp + " = icmp eq i32 " + exp + ", 32767");
        fn.emitTerminator("br i1 " + isMaxExp + ", label %" + specLbl + ", label %" + finiteLbl);

        fn.startBlock(specLbl);
        fn.emitTerminator("br i1 " + fracZero + ", label %" + infLbl + ", label %" + nanLbl);

        fn.startBlock(nanLbl);
        LlvmValue nanVal = buildConstantStringValue(nanStr, fn);
        fn.emitTerminator("ret " + nanVal.typed());

        fn.startBlock(infLbl);
        LlvmValue infVal = buildConstantStringValue(infStr, fn);
        LlvmValue negInfVal = buildConstantStringValue(negInfStr, fn);
        String infRes = fn.nextTemp("infres");
        fn.emit(infRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + negInfVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infRes);

        fn.startBlock(finiteLbl);
        String isExpZero = fn.nextTemp("ise0");
        String isZeroVal = fn.nextTemp("isz");
        fn.emit(isExpZero + " = icmp eq i32 " + exp + ", 0");
        fn.emit(isZeroVal + " = and i1 " + isExpZero + ", " + fracZero);
        fn.emitTerminator("br i1 " + isZeroVal + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        LlvmValue zVal = buildConstantStringValue(zeroStr, fn);
        LlvmValue nzVal = buildConstantStringValue(negZeroStr, fn);
        String zRes = fn.nextTemp("zres");
        fn.emit(zRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nzVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zRes);

        fn.startBlock(nzLbl);
        fn.emitTerminator("br i1 " + isExpZero + ", label %" + subLbl + ", label %" + normLbl);

        fn.startBlock(subLbl);
        String sfh128 = fn.nextTemp("sfh128");
        String sfhSh = fn.nextTemp("sfhsh");
        String slo128 = fn.nextTemp("slo128");
        String sm = fn.nextTemp("sm");
        fn.emit(sfh128 + " = zext i64 " + fracHi + " to i128");
        fn.emit(sfhSh + " = shl i128 " + sfh128 + ", 64");
        fn.emit(slo128 + " = zext i64 " + lo + " to i128");
        fn.emit(sm + " = or i128 " + sfhSh + ", " + slo128);
        fn.emit("store i128 " + sm + ", ptr " + mAddr);
        fn.emit("store i32 -16494, ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        fn.startBlock(normLbl);
        String nfh = fn.nextTemp("nfh");
        String nfh128 = fn.nextTemp("nfh128");
        String nfhSh = fn.nextTemp("nfhsh");
        String nlo128 = fn.nextTemp("nlo128");
        String nm = fn.nextTemp("nm");
        String ne2 = fn.nextTemp("ne2");
        fn.emit(nfh + " = or i64 " + fracHi + ", 281474976710656");
        fn.emit(nfh128 + " = zext i64 " + nfh + " to i128");
        fn.emit(nfhSh + " = shl i128 " + nfh128 + ", 64");
        fn.emit(nlo128 + " = zext i64 " + lo + " to i128");
        fn.emit(nm + " = or i128 " + nfhSh + ", " + nlo128);
        fn.emit(ne2 + " = sub i32 " + exp + ", 16495");
        fn.emit("store i128 " + nm + ", ptr " + mAddr);
        fn.emit("store i32 " + ne2 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        // Unpack 113-bit m into 4 chunks of 29 bits and convert to base-10^9 limbs
        fn.startBlock(unpackLbl);
        String mv = fn.nextTemp("mv");
        fn.emit(mv + " = load i128, ptr " + mAddr);
        String m87 = fn.nextTemp("m87");
        String c3 = fn.nextTemp("c3");
        String m58 = fn.nextTemp("m58");
        String c2r = fn.nextTemp("c2r");
        String c2 = fn.nextTemp("c2");
        String m29 = fn.nextTemp("m29");
        String c1r = fn.nextTemp("c1r");
        String c1 = fn.nextTemp("c1");
        String c0r = fn.nextTemp("c0r");
        String c0 = fn.nextTemp("c0");
        fn.emit(m87 + " = lshr i128 " + mv + ", 87");
        fn.emit(c3 + " = trunc i128 " + m87 + " to i64");
        fn.emit(m58 + " = lshr i128 " + mv + ", 58");
        fn.emit(c2r + " = trunc i128 " + m58 + " to i64");
        fn.emit(c2 + " = and i64 " + c2r + ", 536870911");
        fn.emit(m29 + " = lshr i128 " + mv + ", 29");
        fn.emit(c1r + " = trunc i128 " + m29 + " to i64");
        fn.emit(c1 + " = and i64 " + c1r + ", 536870911");
        fn.emit(c0r + " = trunc i128 " + mv + " to i64");
        fn.emit(c0 + " = and i64 " + c0r + ", 536870911");

        String[] chunkVals = {c3, c2, c1, c0};
        for (int idx = 0; idx < 4; idx++) {
            String cp = fn.nextTemp("chp");
            String bp = fn.nextTemp("bp");
            fn.emit(cp + " = getelementptr i64, ptr " + chunksArr + ", i64 " + idx);
            fn.emit("store i64 " + chunkVals[idx] + ", ptr " + cp);
            fn.emit(bp + " = getelementptr i64, ptr " + bArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + bp);
        }
        for (int idx = 0; idx < 9; idx++) {
            String lp = fn.nextTemp("lp");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + lp);
        }
        fn.emit("store i64 0, ptr " + ciAddr);

        String chCond = fn.nextLabel("q.ch.cond");
        String chBody = fn.nextLabel("q.ch.body");
        String bCond = fn.nextLabel("q.b.cond");
        String bBody = fn.nextLabel("q.b.body");
        String chStep = fn.nextLabel("q.ch.step");
        String chDone = fn.nextLabel("q.ch.done");
        fn.emitTerminator("br label %" + chCond);

        fn.startBlock(chCond);
        String civ = fn.nextTemp("ci");
        String ciLt = fn.nextTemp("cilt");
        fn.emit(civ + " = load i64, ptr " + ciAddr);
        fn.emit(ciLt + " = icmp ult i64 " + civ + ", 4");
        fn.emitTerminator("br i1 " + ciLt + ", label %" + chBody + ", label %" + chDone);

        fn.startBlock(chBody);
        String chPtr = fn.nextTemp("chp");
        String chVal = fn.nextTemp("chv");
        fn.emit(chPtr + " = getelementptr i64, ptr " + chunksArr + ", i64 " + civ);
        fn.emit(chVal + " = load i64, ptr " + chPtr);
        fn.emit("store i64 " + chVal + ", ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(bCond);
        String bjv = fn.nextTemp("bj");
        String bjLt = fn.nextTemp("bjlt");
        fn.emit(bjv + " = load i64, ptr " + jAddr);
        fn.emit(bjLt + " = icmp ult i64 " + bjv + ", 4");
        fn.emitTerminator("br i1 " + bjLt + ", label %" + bBody + ", label %" + chStep);

        fn.startBlock(bBody);
        String bPtr = fn.nextTemp("bp");
        String bCur = fn.nextTemp("bcur");
        String bSh = fn.nextTemp("bsh");
        String cCur = fn.nextTemp("ccur");
        String bSum = fn.nextTemp("bsum");
        String bRem = fn.nextTemp("brem");
        String bDiv = fn.nextTemp("bdiv");
        String bNextJ = fn.nextTemp("bnj");
        fn.emit(bPtr + " = getelementptr i64, ptr " + bArr + ", i64 " + bjv);
        fn.emit(bCur + " = load i64, ptr " + bPtr);
        fn.emit(bSh + " = shl i64 " + bCur + ", 29");
        fn.emit(cCur + " = load i64, ptr " + carryAddr);
        fn.emit(bSum + " = add i64 " + bSh + ", " + cCur);
        fn.emit(bRem + " = urem i64 " + bSum + ", 1000000000");
        fn.emit(bDiv + " = udiv i64 " + bSum + ", 1000000000");
        fn.emit("store i64 " + bRem + ", ptr " + bPtr);
        fn.emit("store i64 " + bDiv + ", ptr " + carryAddr);
        fn.emit(bNextJ + " = add i64 " + bjv + ", 1");
        fn.emit("store i64 " + bNextJ + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(chStep);
        String nci = fn.nextTemp("nci");
        fn.emit(nci + " = add i64 " + civ + ", 1");
        fn.emit("store i64 " + nci + ", ptr " + ciAddr);
        fn.emitTerminator("br label %" + chCond);

        // Find highest non-zero limb L in b[0..3] and copy reversed into limbs[0..L-1]
        fn.startBlock(chDone);
        fn.emit("store i64 4, ptr " + lAddr);
        String trimCond = fn.nextLabel("q.trim.cond");
        String trimChk = fn.nextLabel("q.trim.chk");
        String trimDec = fn.nextLabel("q.trim.dec");
        String copyInit = fn.nextLabel("q.cp.init");
        String copyCond = fn.nextLabel("q.cp.cond");
        String copyBody = fn.nextLabel("q.cp.body");
        String scaleBranch = fn.nextLabel("q.sc.br");
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(trimCond);
        String lv = fn.nextTemp("lv");
        String lGt1 = fn.nextTemp("lgt1");
        fn.emit(lv + " = load i64, ptr " + lAddr);
        fn.emit(lGt1 + " = icmp ugt i64 " + lv + ", 1");
        fn.emitTerminator("br i1 " + lGt1 + ", label %" + trimChk + ", label %" + copyInit);

        fn.startBlock(trimChk);
        String lm1 = fn.nextTemp("lm1");
        String blp = fn.nextTemp("blp");
        String blv = fn.nextTemp("blv");
        String blz = fn.nextTemp("blz");
        fn.emit(lm1 + " = sub i64 " + lv + ", 1");
        fn.emit(blp + " = getelementptr i64, ptr " + bArr + ", i64 " + lm1);
        fn.emit(blv + " = load i64, ptr " + blp);
        fn.emit(blz + " = icmp eq i64 " + blv + ", 0");
        fn.emitTerminator("br i1 " + blz + ", label %" + trimDec + ", label %" + copyInit);

        fn.startBlock(trimDec);
        fn.emit("store i64 " + lm1 + ", ptr " + lAddr);
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(copyInit);
        String lFinal = fn.nextTemp("lfin");
        String l32 = fn.nextTemp("l32");
        String initSc = fn.nextTemp("initsc");
        fn.emit(lFinal + " = load i64, ptr " + lAddr);
        fn.emit(l32 + " = trunc i64 " + lFinal + " to i32");
        fn.emit(initSc + " = sub i32 " + l32 + ", 9");
        fn.emit("store i32 " + initSc + ", ptr " + scaleAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        fn.startBlock(copyCond);
        String cjv = fn.nextTemp("cj");
        String cjLt = fn.nextTemp("cjlt");
        fn.emit(cjv + " = load i64, ptr " + jAddr);
        fn.emit(cjLt + " = icmp ult i64 " + cjv + ", " + lFinal);
        fn.emitTerminator("br i1 " + cjLt + ", label %" + copyBody + ", label %" + scaleBranch);

        fn.startBlock(copyBody);
        String revIdx0 = fn.nextTemp("ri0");
        String revIdx = fn.nextTemp("ri");
        String srcBp = fn.nextTemp("sbp");
        String srcBv = fn.nextTemp("sbv");
        String dstLp = fn.nextTemp("dlp");
        String ncj = fn.nextTemp("ncj");
        fn.emit(revIdx0 + " = sub i64 " + lFinal + ", 1");
        fn.emit(revIdx + " = sub i64 " + revIdx0 + ", " + cjv);
        fn.emit(srcBp + " = getelementptr i64, ptr " + bArr + ", i64 " + revIdx);
        fn.emit(srcBv + " = load i64, ptr " + srcBp);
        fn.emit(dstLp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + cjv);
        fn.emit("store i64 " + srcBv + ", ptr " + dstLp);
        fn.emit(ncj + " = add i64 " + cjv + ", 1");
        fn.emit("store i64 " + ncj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        // Apply binary exponent e2 (> 0 multiply by 2^s; < 0 divide by 2^s)
        fn.startBlock(scaleBranch);
        String e2v = fn.nextTemp("e2v");
        String e2Pos = fn.nextTemp("e2pos");
        String posCond = fn.nextLabel("q.pos.cond");
        String chkNeg = fn.nextLabel("q.chkneg");
        String negInit = fn.nextLabel("q.neg.init");
        String extractDigs = fn.nextLabel("q.digs");
        fn.emit(e2v + " = load i32, ptr " + e2Addr);
        fn.emit(e2Pos + " = icmp sgt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Pos + ", label %" + posCond + ", label %" + chkNeg);

        // Positive e2 loop
        String posBody = fn.nextLabel("q.pos.body");
        String posInCond = fn.nextLabel("q.pos.icond");
        String posInBody = fn.nextLabel("q.pos.ibody");
        String posCarryChk = fn.nextLabel("q.pos.cchk");
        String posShift = fn.nextLabel("q.pos.sh");
        String posStep = fn.nextLabel("q.pos.step");

        fn.startBlock(posCond);
        String pe = fn.nextTemp("pe");
        String peGt0 = fn.nextTemp("pegt0");
        fn.emit(pe + " = load i32, ptr " + e2Addr);
        fn.emit(peGt0 + " = icmp sgt i32 " + pe + ", 0");
        fn.emitTerminator("br i1 " + peGt0 + ", label %" + posBody + ", label %" + extractDigs);

        fn.startBlock(posBody);
        String peGt29 = fn.nextTemp("pgt29");
        String ps32 = fn.nextTemp("ps32");
        String ps64 = fn.nextTemp("ps64");
        fn.emit(peGt29 + " = icmp sgt i32 " + pe + ", 29");
        fn.emit(ps32 + " = select i1 " + peGt29 + ", i32 29, i32 " + pe);
        fn.emit(ps64 + " = zext i32 " + ps32 + " to i64");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 8, ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posInCond);
        String pjv = fn.nextTemp("pj");
        String pjGe0 = fn.nextTemp("pjge0");
        fn.emit(pjv + " = load i64, ptr " + jAddr);
        fn.emit(pjGe0 + " = icmp sge i64 " + pjv + ", 0");
        fn.emitTerminator("br i1 " + pjGe0 + ", label %" + posInBody + ", label %" + posCarryChk);

        fn.startBlock(posInBody);
        String plp = fn.nextTemp("plp");
        String plv = fn.nextTemp("plv");
        String psh = fn.nextTemp("psh");
        String pcr = fn.nextTemp("pcr");
        String psum = fn.nextTemp("psum");
        String prem = fn.nextTemp("prem");
        String pdiv = fn.nextTemp("pdiv");
        String npj = fn.nextTemp("npj");
        fn.emit(plp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + pjv);
        fn.emit(plv + " = load i64, ptr " + plp);
        fn.emit(psh + " = shl i64 " + plv + ", " + ps64);
        fn.emit(pcr + " = load i64, ptr " + carryAddr);
        fn.emit(psum + " = add i64 " + psh + ", " + pcr);
        fn.emit(prem + " = urem i64 " + psum + ", 1000000000");
        fn.emit(pdiv + " = udiv i64 " + psum + ", 1000000000");
        fn.emit("store i64 " + prem + ", ptr " + plp);
        fn.emit("store i64 " + pdiv + ", ptr " + carryAddr);
        fn.emit(npj + " = sub i64 " + pjv + ", 1");
        fn.emit("store i64 " + npj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posCarryChk);
        String finCr = fn.nextTemp("fcr");
        String hasCr = fn.nextTemp("hascr");
        fn.emit(finCr + " = load i64, ptr " + carryAddr);
        fn.emit(hasCr + " = icmp ne i64 " + finCr + ", 0");
        fn.emitTerminator("br i1 " + hasCr + ", label %" + posShift + ", label %" + posStep);

        fn.startBlock(posShift);
        for (int idx = 8; idx >= 1; idx--) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        fn.emit("store i64 " + finCr + ", ptr " + limbsArr);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = add i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
        fn.emitTerminator("br label %" + posStep);

        fn.startBlock(posStep);
        String npe = fn.nextTemp("npe");
        fn.emit(npe + " = sub i32 " + pe + ", " + ps32);
        fn.emit("store i32 " + npe + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + posCond);

        // Negative e2 loop
        fn.startBlock(chkNeg);
        String e2Neg = fn.nextTemp("e2neg");
        fn.emit(e2Neg + " = icmp slt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Neg + ", label %" + negInit + ", label %" + extractDigs);

        fn.startBlock(negInit);
        String remE0 = fn.nextTemp("reme0");
        fn.emit(remE0 + " = sub i32 0, " + e2v);
        fn.emit("store i32 " + remE0 + ", ptr " + e2Addr);
        String negCond = fn.nextLabel("q.neg.cond");
        String negChkLead = fn.nextLabel("q.neg.lead");
        String negLeadShift = fn.nextLabel("q.neg.lsh");
        String negDivInit = fn.nextLabel("q.neg.dinit");
        String negInCond = fn.nextLabel("q.neg.icond");
        String negInBody = fn.nextLabel("q.neg.ibody");
        String negPostChk = fn.nextLabel("q.neg.pchk");
        String negPostShift = fn.nextLabel("q.neg.psh");
        String negStep = fn.nextLabel("q.neg.step");
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negCond);
        String ne = fn.nextTemp("ne");
        String neGt0 = fn.nextTemp("negt0");
        fn.emit(ne + " = load i32, ptr " + e2Addr);
        fn.emit(neGt0 + " = icmp sgt i32 " + ne + ", 0");
        fn.emitTerminator("br i1 " + neGt0 + ", label %" + negChkLead + ", label %" + extractDigs);

        fn.startBlock(negChkLead);
        String l0v = fn.nextTemp("l0v");
        String l0z = fn.nextTemp("l0z");
        fn.emit(l0v + " = load i64, ptr " + limbsArr);
        fn.emit(l0z + " = icmp eq i64 " + l0v + ", 0");
        fn.emitTerminator("br i1 " + l0z + ", label %" + negLeadShift + ", label %" + negDivInit);

        fn.startBlock(negLeadShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negDivInit);
        String neGt29 = fn.nextTemp("ngt29");
        String ns32 = fn.nextTemp("ns32");
        String ns64 = fn.nextTemp("ns64");
        String oneSh = fn.nextTemp("onesh");
        String nmask = fn.nextTemp("nmask");
        fn.emit(neGt29 + " = icmp sgt i32 " + ne + ", 29");
        fn.emit(ns32 + " = select i1 " + neGt29 + ", i32 29, i32 " + ne);
        fn.emit(ns64 + " = zext i32 " + ns32 + " to i64");
        fn.emit(oneSh + " = shl i64 1, " + ns64);
        fn.emit(nmask + " = sub i64 " + oneSh + ", 1");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negInCond);
        String njv = fn.nextTemp("nj");
        String njLt9 = fn.nextTemp("njlt9");
        fn.emit(njv + " = load i64, ptr " + jAddr);
        fn.emit(njLt9 + " = icmp ult i64 " + njv + ", 9");
        fn.emitTerminator("br i1 " + njLt9 + ", label %" + negInBody + ", label %" + negPostChk);

        fn.startBlock(negInBody);
        String nlp = fn.nextTemp("nlp");
        String nlv = fn.nextTemp("nlv");
        String nrm = fn.nextTemp("nrm");
        String nmul = fn.nextTemp("nmul");
        String nsum = fn.nextTemp("nsum");
        String nq = fn.nextTemp("nq");
        String nrem = fn.nextTemp("nrem");
        String nnj = fn.nextTemp("nnj");
        fn.emit(nlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + njv);
        fn.emit(nlv + " = load i64, ptr " + nlp);
        fn.emit(nrm + " = load i64, ptr " + carryAddr);
        fn.emit(nmul + " = mul i64 " + nrm + ", 1000000000");
        fn.emit(nsum + " = add i64 " + nmul + ", " + nlv);
        fn.emit(nq + " = lshr i64 " + nsum + ", " + ns64);
        fn.emit(nrem + " = and i64 " + nsum + ", " + nmask);
        fn.emit("store i64 " + nq + ", ptr " + nlp);
        fn.emit("store i64 " + nrem + ", ptr " + carryAddr);
        fn.emit(nnj + " = add i64 " + njv + ", 1");
        fn.emit("store i64 " + nnj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negPostChk);
        String pl0v = fn.nextTemp("pl0v");
        String pl0z = fn.nextTemp("pl0z");
        fn.emit(pl0v + " = load i64, ptr " + limbsArr);
        fn.emit(pl0z + " = icmp eq i64 " + pl0v + ", 0");
        fn.emitTerminator("br i1 " + pl0z + ", label %" + negPostShift + ", label %" + negStep);

        fn.startBlock(negPostShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negStep);

        fn.startBlock(negStep);
        String nne = fn.nextTemp("nne");
        fn.emit(nne + " = sub i32 " + ne + ", " + ns32);
        fn.emit("store i32 " + nne + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + negCond);

        // Extract digits from limbs[0..5] into digs[0..54]
        fn.startBlock(extractDigs);
        String firstLimb = fn.nextTemp("flimb");
        fn.emit(firstLimb + " = load i64, ptr " + limbsArr);
        fn.emit("store i64 " + firstLimb + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + d0LenAddr);

        String d0Loop = fn.nextLabel("q.d0.loop");
        String d0RevInit = fn.nextLabel("q.d0.rinit");
        String d0RevCond = fn.nextLabel("q.d0.rcond");
        String d0RevBody = fn.nextLabel("q.d0.rbody");
        String restInit = fn.nextLabel("q.rest.init");
        String restCond = fn.nextLabel("q.rest.cond");
        String restBody = fn.nextLabel("q.rest.body");
        String restInCond = fn.nextLabel("q.rest.icond");
        String restInBody = fn.nextLabel("q.rest.ibody");
        String restStep = fn.nextLabel("q.rest.step");
        String roundLbl = fn.nextLabel("q.round");
        fn.emitTerminator("br label %" + d0Loop);

        fn.startBlock(d0Loop);
        String d0c = fn.nextTemp("d0c");
        String d0q = fn.nextTemp("d0q");
        String d0r = fn.nextTemp("d0r");
        String d0r8 = fn.nextTemp("d0r8");
        String d0l = fn.nextTemp("d0l");
        String t0p = fn.nextTemp("t0p");
        String d0nl = fn.nextTemp("d0nl");
        String d0more = fn.nextTemp("d0more");
        fn.emit(d0c + " = load i64, ptr " + curAddr);
        fn.emit(d0q + " = udiv i64 " + d0c + ", 10");
        fn.emit(d0r + " = urem i64 " + d0c + ", 10");
        fn.emit(d0r8 + " = trunc i64 " + d0r + " to i8");
        fn.emit(d0l + " = load i64, ptr " + d0LenAddr);
        fn.emit(t0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + d0l);
        fn.emit("store i8 " + d0r8 + ", ptr " + t0p);
        fn.emit(d0nl + " = add i64 " + d0l + ", 1");
        fn.emit("store i64 " + d0nl + ", ptr " + d0LenAddr);
        fn.emit("store i64 " + d0q + ", ptr " + curAddr);
        fn.emit(d0more + " = icmp ne i64 " + d0q + ", 0");
        fn.emitTerminator("br i1 " + d0more + ", label %" + d0Loop + ", label %" + d0RevInit);

        fn.startBlock(d0RevInit);
        String d0Final = fn.nextTemp("d0fin");
        String scFin = fn.nextTemp("scfin");
        String scP8 = fn.nextTemp("scp8");
        String scM9 = fn.nextTemp("scm9");
        String d0f32 = fn.nextTemp("d0f32");
        String e10a = fn.nextTemp("e10a");
        String e10 = fn.nextTemp("e10");
        fn.emit(d0Final + " = load i64, ptr " + d0LenAddr);
        fn.emit(scFin + " = load i32, ptr " + scaleAddr);
        fn.emit(scP8 + " = add i32 " + scFin + ", 8");
        fn.emit(scM9 + " = mul i32 " + scP8 + ", 9");
        fn.emit(d0f32 + " = trunc i64 " + d0Final + " to i32");
        fn.emit(e10a + " = add i32 " + scM9 + ", " + d0f32);
        fn.emit(e10 + " = sub i32 " + e10a + ", 1");
        fn.emit("store i32 " + e10 + ", ptr " + exp10Addr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        fn.startBlock(d0RevCond);
        String dj = fn.nextTemp("dj");
        String djLt = fn.nextTemp("djlt");
        fn.emit(dj + " = load i64, ptr " + jAddr);
        fn.emit(djLt + " = icmp ult i64 " + dj + ", " + d0Final);
        fn.emitTerminator("br i1 " + djLt + ", label %" + d0RevBody + ", label %" + restInit);

        fn.startBlock(d0RevBody);
        String d0m1 = fn.nextTemp("d0m1");
        String srcI = fn.nextTemp("srci");
        String st0p = fn.nextTemp("st0p");
        String st0v = fn.nextTemp("st0v");
        String dgp = fn.nextTemp("dgp");
        String ndj = fn.nextTemp("ndj");
        fn.emit(d0m1 + " = sub i64 " + d0Final + ", 1");
        fn.emit(srcI + " = sub i64 " + d0m1 + ", " + dj);
        fn.emit(st0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + srcI);
        fn.emit(st0v + " = load i8, ptr " + st0p);
        fn.emit(dgp + " = getelementptr i8, ptr " + digsArr + ", i64 " + dj);
        fn.emit("store i8 " + st0v + ", ptr " + dgp);
        fn.emit(ndj + " = add i64 " + dj + ", 1");
        fn.emit("store i64 " + ndj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        // Limbs 1..5 -> 9 digits each
        fn.startBlock(restInit);
        fn.emit("store i64 " + d0Final + ", ptr " + digPosAddr);
        fn.emit("store i64 1, ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        fn.startBlock(restCond);
        String rj = fn.nextTemp("rj");
        String rjLt = fn.nextTemp("rjlt");
        fn.emit(rj + " = load i64, ptr " + jAddr);
        fn.emit(rjLt + " = icmp ult i64 " + rj + ", 6");
        fn.emitTerminator("br i1 " + rjLt + ", label %" + restBody + ", label %" + roundLbl);

        fn.startBlock(restBody);
        String rlp = fn.nextTemp("rlp");
        String rlv = fn.nextTemp("rlv");
        fn.emit(rlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + rj);
        fn.emit(rlv + " = load i64, ptr " + rlp);
        fn.emit("store i64 " + rlv + ", ptr " + curAddr);
        fn.emit("store i64 8, ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restInCond);
        String rk = fn.nextTemp("rk");
        String rkGe0 = fn.nextTemp("rkge0");
        fn.emit(rk + " = load i64, ptr " + kAddr);
        fn.emit(rkGe0 + " = icmp sge i64 " + rk + ", 0");
        fn.emitTerminator("br i1 " + rkGe0 + ", label %" + restInBody + ", label %" + restStep);

        fn.startBlock(restInBody);
        String rc = fn.nextTemp("rc");
        String rq = fn.nextTemp("rq");
        String rr = fn.nextTemp("rr");
        String rr8 = fn.nextTemp("rr8");
        String rdp = fn.nextTemp("rdp");
        String rIdx = fn.nextTemp("ridx");
        String rDst = fn.nextTemp("rdst");
        String nrk = fn.nextTemp("nrk");
        fn.emit(rc + " = load i64, ptr " + curAddr);
        fn.emit(rq + " = udiv i64 " + rc + ", 10");
        fn.emit(rr + " = urem i64 " + rc + ", 10");
        fn.emit(rr8 + " = trunc i64 " + rr + " to i8");
        fn.emit(rdp + " = load i64, ptr " + digPosAddr);
        fn.emit(rIdx + " = add i64 " + rdp + ", " + rk);
        fn.emit(rDst + " = getelementptr i8, ptr " + digsArr + ", i64 " + rIdx);
        fn.emit("store i8 " + rr8 + ", ptr " + rDst);
        fn.emit("store i64 " + rq + ", ptr " + curAddr);
        fn.emit(nrk + " = sub i64 " + rk + ", 1");
        fn.emit("store i64 " + nrk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restStep);
        String cdp = fn.nextTemp("cdp");
        String ndp = fn.nextTemp("ndp");
        String nrj = fn.nextTemp("nrj");
        fn.emit(cdp + " = load i64, ptr " + digPosAddr);
        fn.emit(ndp + " = add i64 " + cdp + ", 9");
        fn.emit("store i64 " + ndp + ", ptr " + digPosAddr);
        fn.emit(nrj + " = add i64 " + rj + ", 1");
        fn.emit("store i64 " + nrj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        // Round digs[0..33] using digs[34] >= 5
        fn.startBlock(roundLbl);
        String d34p = fn.nextTemp("d34p");
        String d34 = fn.nextTemp("d34");
        String needRnd = fn.nextTemp("nrnd");
        String rndInit = fn.nextLabel("q.rnd.init");
        String rndCond = fn.nextLabel("q.rnd.cond");
        String rndBody = fn.nextLabel("q.rnd.body");
        String rndWrap = fn.nextLabel("q.rnd.wrap");
        String rndStop = fn.nextLabel("q.rnd.stop");
        String rndCarryOut = fn.nextLabel("q.rnd.cout");
        String rndOverflow = fn.nextLabel("q.rnd.ovf");
        String stripInit = fn.nextLabel("q.strip.init");

        fn.emit(d34p + " = getelementptr i8, ptr " + digsArr + ", i64 34");
        fn.emit(d34 + " = load i8, ptr " + d34p);
        fn.emit(needRnd + " = icmp uge i8 " + d34 + ", 5");
        fn.emitTerminator("br i1 " + needRnd + ", label %" + rndInit + ", label %" + stripInit);

        fn.startBlock(rndInit);
        fn.emit("store i64 33, ptr " + kAddr);
        fn.emit("store i64 1, ptr " + carryAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndCond);
        String rdk = fn.nextTemp("rdk");
        String rdkGe0 = fn.nextTemp("rdkge0");
        fn.emit(rdk + " = load i64, ptr " + kAddr);
        fn.emit(rdkGe0 + " = icmp sge i64 " + rdk + ", 0");
        fn.emitTerminator("br i1 " + rdkGe0 + ", label %" + rndBody + ", label %" + rndCarryOut);

        fn.startBlock(rndBody);
        String rkp = fn.nextTemp("rkp");
        String rkv = fn.nextTemp("rkv");
        String rkInc = fn.nextTemp("rkinc");
        String isTen = fn.nextTemp("isten");
        fn.emit(rkp + " = getelementptr i8, ptr " + digsArr + ", i64 " + rdk);
        fn.emit(rkv + " = load i8, ptr " + rkp);
        fn.emit(rkInc + " = add i8 " + rkv + ", 1");
        fn.emit(isTen + " = icmp eq i8 " + rkInc + ", 10");
        fn.emitTerminator("br i1 " + isTen + ", label %" + rndWrap + ", label %" + rndStop);

        fn.startBlock(rndWrap);
        String nrdk = fn.nextTemp("nrdk");
        fn.emit("store i8 0, ptr " + rkp);
        fn.emit(nrdk + " = sub i64 " + rdk + ", 1");
        fn.emit("store i64 " + nrdk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndStop);
        fn.emit("store i8 " + rkInc + ", ptr " + rkp);
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emitTerminator("br label %" + stripInit);

        fn.startBlock(rndCarryOut);
        String rcOut = fn.nextTemp("rcout");
        String hasCO = fn.nextTemp("hasco");
        fn.emit(rcOut + " = load i64, ptr " + carryAddr);
        fn.emit(hasCO + " = icmp ne i64 " + rcOut + ", 0");
        fn.emitTerminator("br i1 " + hasCO + ", label %" + rndOverflow + ", label %" + stripInit);

        fn.startBlock(rndOverflow);
        // All 34 digits wrapped to 0 -> set digs[0] = 1 and exp10 += 1
        fn.emit("store i8 1, ptr " + digsArr);
        String oe10 = fn.nextTemp("oe10");
        String ne10 = fn.nextTemp("ne10");
        fn.emit(oe10 + " = load i32, ptr " + exp10Addr);
        fn.emit(ne10 + " = add i32 " + oe10 + ", 1");
        fn.emit("store i32 " + ne10 + ", ptr " + exp10Addr);
        fn.emitTerminator("br label %" + stripInit);

        // Strip trailing zeros from digs[0..33]
        fn.startBlock(stripInit);
        fn.emit("store i64 34, ptr " + sigLenAddr);
        String stripCond = fn.nextLabel("q.strip.cond");
        String stripChk = fn.nextLabel("q.strip.chk");
        String stripDec = fn.nextLabel("q.strip.dec");
        String fmtInit = fn.nextLabel("q.fmt.init");
        fn.emitTerminator("br label %" + stripCond);

        fn.startBlock(stripCond);
        String slv = fn.nextTemp("slv");
        String slGt1 = fn.nextTemp("slgt1");
        fn.emit(slv + " = load i64, ptr " + sigLenAddr);
        fn.emit(slGt1 + " = icmp ugt i64 " + slv + ", 1");
        fn.emitTerminator("br i1 " + slGt1 + ", label %" + stripChk + ", label %" + fmtInit);

        fn.startBlock(stripChk);
        String slm1 = fn.nextTemp("slm1");
        String slp = fn.nextTemp("slp");
        String sld = fn.nextTemp("sld");
        String sldz = fn.nextTemp("sldz");
        fn.emit(slm1 + " = sub i64 " + slv + ", 1");
        fn.emit(slp + " = getelementptr i8, ptr " + digsArr + ", i64 " + slm1);
        fn.emit(sld + " = load i8, ptr " + slp);
        fn.emit(sldz + " = icmp eq i8 " + sld + ", 0");
        fn.emitTerminator("br i1 " + sldz + ", label %" + stripDec + ", label %" + fmtInit);

        fn.startBlock(stripDec);
        fn.emit("store i64 " + slm1 + ", ptr " + sigLenAddr);
        fn.emitTerminator("br label %" + stripCond);

        // Format into heap buffer (96 bytes)
        fn.startBlock(fmtInit);
        String buf = fn.nextTemp("buf");
        String sigLen = fn.nextTemp("siglen");
        String e10Fin = fn.nextTemp("e10f");
        fn.emit(buf + " = call ptr @malloc(i64 96)");
        fn.emit("store i64 0, ptr " + outPosAddr);
        fn.emit(sigLen + " = load i64, ptr " + sigLenAddr);
        fn.emit(e10Fin + " = load i32, ptr " + exp10Addr);

        String signWriteLbl = fn.nextLabel("q.fmt.sign");
        String modeDecideLbl = fn.nextLabel("q.fmt.mode");
        fn.emitTerminator("br i1 " + sign + ", label %" + signWriteLbl + ", label %" + modeDecideLbl);

        fn.startBlock(signWriteLbl);
        emitAppendByte(fn, buf, outPosAddr, "45");
        fn.emitTerminator("br label %" + modeDecideLbl);

        fn.startBlock(modeDecideLbl);
        String geM4 = fn.nextTemp("gem4");
        String lt34 = fn.nextTemp("lt34");
        String useFixed = fn.nextTemp("usefix");
        String fixedLbl = fn.nextLabel("q.fmt.fix");
        String sciLbl = fn.nextLabel("q.fmt.sci");
        String doneLbl = fn.nextLabel("q.fmt.done");
        fn.emit(geM4 + " = icmp sge i32 " + e10Fin + ", -4");
        fn.emit(lt34 + " = icmp slt i32 " + e10Fin + ", 34");
        fn.emit(useFixed + " = and i1 " + geM4 + ", " + lt34);
        fn.emitTerminator("br i1 " + useFixed + ", label %" + fixedLbl + ", label %" + sciLbl);

        // Fixed notation
        fn.startBlock(fixedLbl);
        String e10Lt0 = fn.nextTemp("e10lt0");
        String fixSmallLbl = fn.nextLabel("q.fix.small");
        String fixGe0Lbl = fn.nextLabel("q.fix.ge0");
        String fixIntLbl = fn.nextLabel("q.fix.int");
        String fixFracLbl = fn.nextLabel("q.fix.frac");
        fn.emit(e10Lt0 + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Lt0 + ", label %" + fixSmallLbl + ", label %" + fixGe0Lbl);

        // 0.000...<digs>
        fn.startBlock(fixSmallLbl);
        emitAppendByte(fn, buf, outPosAddr, "48"); // '0'
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        String negE10 = fn.nextTemp("ne10");
        String leadZ32 = fn.nextTemp("lz32");
        String leadZ64 = fn.nextTemp("lz64");
        fn.emit(negE10 + " = sub i32 0, " + e10Fin);
        fn.emit(leadZ32 + " = sub i32 " + negE10 + ", 1");
        fn.emit(leadZ64 + " = zext i32 " + leadZ32 + " to i64");
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", leadZ64, jAddr);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(fixGe0Lbl);
        String e10Ext = fn.nextTemp("e10ext");
        String sigM1 = fn.nextTemp("sigm1");
        String isIntFmt = fn.nextTemp("isint");
        fn.emit(e10Ext + " = sext i32 " + e10Fin + " to i64");
        fn.emit(sigM1 + " = sub i64 " + sigLen + ", 1");
        fn.emit(isIntFmt + " = icmp sge i64 " + e10Ext + ", " + sigM1);
        fn.emitTerminator("br i1 " + isIntFmt + ", label %" + fixIntLbl + ", label %" + fixFracLbl);

        // <digs>000...
        fn.startBlock(fixIntLbl);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        String trailZ = fn.nextTemp("tz");
        fn.emit(trailZ + " = sub i64 " + e10Ext + ", " + sigM1);
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", trailZ, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // <digs[0..dotPos)>.<digs[dotPos..sigLen)>
        fn.startBlock(fixFracLbl);
        String dotPos = fn.nextTemp("dotpos");
        fn.emit(dotPos + " = add i64 " + e10Ext + ", 1");
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", dotPos, jAddr);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, dotPos, sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // Scientific notation: d[.ddd...]e[+/-]ee...
        fn.startBlock(sciLbl);
        String d0b = fn.nextTemp("d0b");
        String d0ch = fn.nextTemp("d0ch");
        String hasMoreDigs = fn.nextTemp("hmd");
        String sciFracLbl = fn.nextLabel("q.sci.frac");
        String sciExpLbl = fn.nextLabel("q.sci.exp");
        fn.emit(d0b + " = load i8, ptr " + digsArr);
        fn.emit(d0ch + " = add i8 " + d0b + ", 48");
        emitAppendByte(fn, buf, outPosAddr, d0ch);
        fn.emit(hasMoreDigs + " = icmp ugt i64 " + sigLen + ", 1");
        fn.emitTerminator("br i1 " + hasMoreDigs + ", label %" + sciFracLbl + ", label %" + sciExpLbl);

        fn.startBlock(sciFracLbl);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "1", sigLen, jAddr);
        fn.emitTerminator("br label %" + sciExpLbl);

        fn.startBlock(sciExpLbl);
        emitAppendByte(fn, buf, outPosAddr, "101"); // 'e'
        String eNeg = fn.nextTemp("eneg");
        String eSignCh = fn.nextTemp("esch");
        String eNegVal = fn.nextTemp("env");
        String eAbs32 = fn.nextTemp("ea32");
        String eAbs64 = fn.nextTemp("ea64");
        fn.emit(eNeg + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emit(eSignCh + " = select i1 " + eNeg + ", i8 45, i8 43"); // '-' : '+'
        emitAppendByte(fn, buf, outPosAddr, eSignCh);
        fn.emit(eNegVal + " = sub i32 0, " + e10Fin);
        fn.emit(eAbs32 + " = select i1 " + eNeg + ", i32 " + eNegVal + ", i32 " + e10Fin);
        fn.emit(eAbs64 + " = zext i32 " + eAbs32 + " to i64");
        fn.emit("store i64 " + eAbs64 + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + eLenAddr);

        String eLoop = fn.nextLabel("q.exp.loop");
        String ePadChk = fn.nextLabel("q.exp.pchk");
        String ePadZero = fn.nextLabel("q.exp.p0");
        String eEmitInit = fn.nextLabel("q.exp.einit");
        String eEmitCond = fn.nextLabel("q.exp.econd");
        String eEmitBody = fn.nextLabel("q.exp.ebody");
        fn.emitTerminator("br label %" + eLoop);

        fn.startBlock(eLoop);
        String ec = fn.nextTemp("ec");
        String eq = fn.nextTemp("eq");
        String er = fn.nextTemp("er");
        String er8 = fn.nextTemp("er8");
        String erch = fn.nextTemp("erch");
        String el = fn.nextTemp("el");
        String ep = fn.nextTemp("ep");
        String enl = fn.nextTemp("enl");
        String emore = fn.nextTemp("emore");
        fn.emit(ec + " = load i64, ptr " + curAddr);
        fn.emit(eq + " = udiv i64 " + ec + ", 10");
        fn.emit(er + " = urem i64 " + ec + ", 10");
        fn.emit(er8 + " = trunc i64 " + er + " to i8");
        fn.emit(erch + " = add i8 " + er8 + ", 48");
        fn.emit(el + " = load i64, ptr " + eLenAddr);
        fn.emit(ep + " = getelementptr i8, ptr " + ebufArr + ", i64 " + el);
        fn.emit("store i8 " + erch + ", ptr " + ep);
        fn.emit(enl + " = add i64 " + el + ", 1");
        fn.emit("store i64 " + enl + ", ptr " + eLenAddr);
        fn.emit("store i64 " + eq + ", ptr " + curAddr);
        fn.emit(emore + " = icmp ne i64 " + eq + ", 0");
        fn.emitTerminator("br i1 " + emore + ", label %" + eLoop + ", label %" + ePadChk);

        fn.startBlock(ePadChk);
        String elFin = fn.nextTemp("elfin");
        String needPad = fn.nextTemp("npad");
        fn.emit(elFin + " = load i64, ptr " + eLenAddr);
        fn.emit(needPad + " = icmp ult i64 " + elFin + ", 2");
        fn.emitTerminator("br i1 " + needPad + ", label %" + ePadZero + ", label %" + eEmitInit);

        fn.startBlock(ePadZero);
        emitAppendByte(fn, buf, outPosAddr, "48");
        fn.emitTerminator("br label %" + eEmitInit);

        fn.startBlock(eEmitInit);
        String elM1 = fn.nextTemp("elm1");
        fn.emit(elM1 + " = sub i64 " + elFin + ", 1");
        fn.emit("store i64 " + elM1 + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        fn.startBlock(eEmitCond);
        String ej = fn.nextTemp("ej");
        String ejGe0 = fn.nextTemp("ejge0");
        fn.emit(ej + " = load i64, ptr " + jAddr);
        fn.emit(ejGe0 + " = icmp sge i64 " + ej + ", 0");
        fn.emitTerminator("br i1 " + ejGe0 + ", label %" + eEmitBody + ", label %" + doneLbl);

        fn.startBlock(eEmitBody);
        String ebp = fn.nextTemp("ebp");
        String ebch = fn.nextTemp("ebch");
        String nej = fn.nextTemp("nej");
        fn.emit(ebp + " = getelementptr i8, ptr " + ebufArr + ", i64 " + ej);
        fn.emit(ebch + " = load i8, ptr " + ebp);
        emitAppendByte(fn, buf, outPosAddr, ebch);
        fn.emit(nej + " = sub i64 " + ej + ", 1");
        fn.emit("store i64 " + nej + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        // Null-terminate and return { ptr, i64 }
        fn.startBlock(doneLbl);
        String finalLen = fn.nextTemp("flen");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(finalLen + " = load i64, ptr " + outPosAddr);
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, finalLen, "qs");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }

    private void emitShiftLimbsLeft(FunctionBuilder fn, String limbsArr, String scaleAddr) {
        for (int idx = 0; idx < 8; idx++) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx + 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        String lastP = fn.nextTemp("lp8");
        fn.emit(lastP + " = getelementptr i64, ptr " + limbsArr + ", i64 8");
        fn.emit("store i64 0, ptr " + lastP);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = sub i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
    }

    private void emitAppendByte(FunctionBuilder fn, String buf, String outPosAddr, String byteOperand) {
        String p = fn.nextTemp("op");
        String dst = fn.nextTemp("od");
        String np = fn.nextTemp("nop");
        fn.emit(p + " = load i64, ptr " + outPosAddr);
        fn.emit(dst + " = getelementptr i8, ptr " + buf + ", i64 " + p);
        fn.emit("store i8 " + byteOperand + ", ptr " + dst);
        fn.emit(np + " = add i64 " + p + ", 1");
        fn.emit("store i64 " + np + ", ptr " + outPosAddr);
    }

    private void emitAppendRepeatedByte(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String byteOperand,
            String countOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.rep.cond");
        String bodyLbl = fn.nextLabel("q.rep.body");
        String endLbl = fn.nextLabel("q.rep.end");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("ri");
        String cmp = fn.nextTemp("rcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + countOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        emitAppendByte(fn, buf, outPosAddr, byteOperand);
        String ni = fn.nextTemp("rni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }

    private void emitAppendDigitsRange(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String digsArr,
            String startOperand,
            String endOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.dr.cond");
        String bodyLbl = fn.nextLabel("q.dr.body");
        String endLbl = fn.nextLabel("q.dr.end");
        fn.emit("store i64 " + startOperand + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("di");
        String cmp = fn.nextTemp("dcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + endOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        String dp = fn.nextTemp("ddp");
        String dv = fn.nextTemp("ddv");
        String ch = fn.nextTemp("dch");
        String ni = fn.nextTemp("dni");
        fn.emit(dp + " = getelementptr i8, ptr " + digsArr + ", i64 " + i);
        fn.emit(dv + " = load i8, ptr " + dp);
        fn.emit(ch + " = add i8 " + dv + ", 48");
        emitAppendByte(fn, buf, outPosAddr, ch);
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }


    private void emitParseIntHelper(String fnName, boolean signed) {
        declareAbort();
        String sig = signed
                ? "define internal i128 @" + fnName + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i128 %minVal, i128 %maxVal)"
                : "define internal i128 @" + fnName + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i128 %maxVal)";
        FunctionBuilder fn = new FunctionBuilder(sig);

        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String accAddr = fn.emitEntryAlloca("i128", "acc");
        String negAddr = fn.emitEntryAlloca("i1", "isneg");
        String limAddr = fn.emitEntryAlloca("i128", "lim");

        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isEmpty = fn.nextTemp("empty");
        String failLbl = fn.nextLabel("pi.fail");
        String startLbl = fn.nextLabel("pi.start");
        String chkSignLbl = fn.nextLabel("pi.chksign");
        String setNegLbl = fn.nextLabel("pi.setneg");
        String chkPlusLbl = fn.nextLabel("pi.chkplus");
        String setPlusLbl = fn.nextLabel("pi.setplus");
        String chkDigitsLbl = fn.nextLabel("pi.chkdig");
        String loopLbl = fn.nextLabel("pi.loop");
        String digOkLbl = fn.nextLabel("pi.digok");
        String ovfOkLbl = fn.nextLabel("pi.ovfok");
        String doneLbl = fn.nextLabel("pi.done");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isEmpty + " = icmp eq i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + failLbl + ", label %" + startLbl);

        fn.startBlock(startLbl);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i128 0, ptr " + accAddr);
        fn.emit("store i1 false, ptr " + negAddr);
        fn.emit("store i128 %maxVal, ptr " + limAddr);
        fn.emitTerminator("br label %" + chkSignLbl);

        fn.startBlock(chkSignLbl);
        String c0 = fn.nextTemp("c0");
        fn.emit(c0 + " = load i8, ptr " + ptr);
        if (signed) {
            String isMinus = fn.nextTemp("ismin");
            fn.emit(isMinus + " = icmp eq i8 " + c0 + ", 45");
            fn.emitTerminator("br i1 " + isMinus + ", label %" + setNegLbl + ", label %" + chkPlusLbl);

            fn.startBlock(setNegLbl);
            String negLim = fn.nextTemp("neglim");
            fn.emit(negLim + " = sub i128 0, %minVal");
            fn.emit("store i1 true, ptr " + negAddr);
            fn.emit("store i128 " + negLim + ", ptr " + limAddr);
            fn.emit("store i64 1, ptr " + idxAddr);
            fn.emitTerminator("br label %" + chkDigitsLbl);
        } else {
            fn.emitTerminator("br label %" + chkPlusLbl);
        }

        fn.startBlock(chkPlusLbl);
        String isPlus = fn.nextTemp("isplus");
        fn.emit(isPlus + " = icmp eq i8 " + c0 + ", 43");
        fn.emitTerminator("br i1 " + isPlus + ", label %" + setPlusLbl + ", label %" + chkDigitsLbl);

        fn.startBlock(setPlusLbl);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + chkDigitsLbl);

        fn.startBlock(chkDigitsLbl);
        String startIdx = fn.nextTemp("sidx");
        String hasDig = fn.nextTemp("hasdig");
        fn.emit(startIdx + " = load i64, ptr " + idxAddr);
        fn.emit(hasDig + " = icmp ult i64 " + startIdx + ", " + len);
        fn.emitTerminator("br i1 " + hasDig + ", label %" + loopLbl + ", label %" + failLbl);

        fn.startBlock(loopLbl);
        String i = fn.nextTemp("i");
        String more = fn.nextTemp("more");
        String bodyLbl = fn.nextLabel("pi.body");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(more + " = icmp ult i64 " + i + ", " + len);
        fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

        fn.startBlock(bodyLbl);
        String cp = fn.nextTemp("cp");
        String ch = fn.nextTemp("ch");
        String ge0 = fn.nextTemp("ge0");
        String le9 = fn.nextTemp("le9");
        String isDig = fn.nextTemp("isdig");
        fn.emit(cp + " = getelementptr i8, ptr " + ptr + ", i64 " + i);
        fn.emit(ch + " = load i8, ptr " + cp);
        fn.emit(ge0 + " = icmp uge i8 " + ch + ", 48");
        fn.emit(le9 + " = icmp ule i8 " + ch + ", 57");
        fn.emit(isDig + " = and i1 " + ge0 + ", " + le9);
        fn.emitTerminator("br i1 " + isDig + ", label %" + digOkLbl + ", label %" + failLbl);

        fn.startBlock(digOkLbl);
        String d8 = fn.nextTemp("d8");
        String d128 = fn.nextTemp("d128");
        String lim = fn.nextTemp("lv");
        String dGtLim = fn.nextTemp("dgtl");
        String limMd = fn.nextTemp("lmd");
        String limDiv10 = fn.nextTemp("ld10");
        String acc = fn.nextTemp("acc");
        String accGt = fn.nextTemp("agt");
        String ovf = fn.nextTemp("ovf");
        fn.emit(d8 + " = sub i8 " + ch + ", 48");
        fn.emit(d128 + " = zext i8 " + d8 + " to i128");
        fn.emit(lim + " = load i128, ptr " + limAddr);
        fn.emit(dGtLim + " = icmp ugt i128 " + d128 + ", " + lim);
        fn.emit(limMd + " = sub i128 " + lim + ", " + d128);
        fn.emit(limDiv10 + " = udiv i128 " + limMd + ", 10");
        fn.emit(acc + " = load i128, ptr " + accAddr);
        fn.emit(accGt + " = icmp ugt i128 " + acc + ", " + limDiv10);
        fn.emit(ovf + " = or i1 " + dGtLim + ", " + accGt);
        fn.emitTerminator("br i1 " + ovf + ", label %" + failLbl + ", label %" + ovfOkLbl);

        fn.startBlock(ovfOkLbl);
        String acc10 = fn.nextTemp("a10");
        String nacc = fn.nextTemp("nacc");
        String ni = fn.nextTemp("ni");
        fn.emit(acc10 + " = mul i128 " + acc + ", 10");
        fn.emit(nacc + " = add i128 " + acc10 + ", " + d128);
        fn.emit("store i128 " + nacc + ", ptr " + accAddr);
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(doneLbl);
        String finAcc = fn.nextTemp("facc");
        fn.emit(finAcc + " = load i128, ptr " + accAddr);
        if (signed) {
            String isN = fn.nextTemp("isn");
            String negAcc = fn.nextTemp("negacc");
            String res = fn.nextTemp("res");
            fn.emit(isN + " = load i1, ptr " + negAddr);
            fn.emit(negAcc + " = sub i128 0, " + finAcc);
            fn.emit(res + " = select i1 " + isN + ", i128 " + negAcc + ", i128 " + finAcc);
            fn.emitTerminator("ret i128 " + res);
        } else {
            fn.emitTerminator("ret i128 " + finAcc);
        }

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 decimal-to-binary parser returning raw bit pattern in {@code i128}.
     * Supports {@code half} (5, 10), {@code bhalf} (8, 7), {@code float} (8, 23),
     * {@code double} (11, 52), and {@code decimal}/{@code fp128} (15, 112) with 448-bit internal
     * precision (exact up to 130+ significant decimal digits + sticky bit, exact ties-to-even,
     * full binary128 exponent range 1e-4966..1.1897e+4932, plus NaN/Infinity/-Infinity/-0).
     */
    private void emitParseIeeeBitsHelper() {
        declareAbort();
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        StringGlobal nanStr = module.internString("NaN");
        StringGlobal infStr = module.internString("Infinity");
        module.addGlobalDefinition(
                "@__mar_pow5_tbl = internal constant [14 x i64] [ "
                        + "i64 1, i64 5, i64 25, i64 125, i64 625, i64 3125, i64 15625, "
                        + "i64 78125, i64 390625, i64 1953125, i64 9765625, i64 48828125, "
                        + "i64 244140625, i64 1220703125 ]"
        );

        FunctionBuilder fn = new FunctionBuilder(
                "define internal i128 @" + PARSE_IEEE_BITS_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i32 %expBits, i32 %fracBits)"
        );

        String limbsArr = fn.emitEntryAlloca("[7 x i64]", "limbs");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String signAddr = fn.emitEntryAlloca("i1", "sign");
        String sigDigAddr = fn.emitEntryAlloca("i32", "sigdig");
        String totDigAddr = fn.emitEntryAlloca("i32", "totdig");
        String inFracAddr = fn.emitEntryAlloca("i1", "infrac");
        String e10Addr = fn.emitEntryAlloca("i32", "e10");
        String stickyAddr = fn.emitEntryAlloca("i1", "sticky");
        String expNegAddr = fn.emitEntryAlloca("i1", "expneg");
        String expValAddr = fn.emitEntryAlloca("i32", "expval");
        String expDigAddr = fn.emitEntryAlloca("i32", "expdig");
        String e2Addr = fn.emitEntryAlloca("i32", "e2");
        String rem5Addr = fn.emitEntryAlloca("i32", "rem5");
        String carryAddr = fn.emitEntryAlloca("i128", "carry");
        String kAddr = fn.emitEntryAlloca("i64", "k");

        // Precompute format parameters
        String em1 = fn.nextTemp("em1");
        String shBias = fn.nextTemp("shbias");
        String bias = fn.nextTemp("bias");
        String minExp = fn.nextTemp("minexp");
        String infExpSh = fn.nextTemp("infsh");
        String infExp32 = fn.nextTemp("infexp32");
        String infExp128 = fn.nextTemp("infexp128");
        String totBits32 = fn.nextTemp("tbits32");
        String totBits128 = fn.nextTemp("tbits128");
        String fracBits128 = fn.nextTemp("fbits128");
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(shBias + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + shBias + ", 1");
        fn.emit(minExp + " = sub i32 1, " + bias);
        fn.emit(infExpSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infExpSh + ", 1");
        fn.emit(infExp128 + " = zext i32 " + infExp32 + " to i128");
        fn.emit(totBits32 + " = add i32 %expBits, %fracBits");
        fn.emit(totBits128 + " = zext i32 " + totBits32 + " to i128");
        fn.emit(fracBits128 + " = zext i32 %fracBits to i128");

        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isEmpty = fn.nextTemp("empty");
        String failLbl = fn.nextLabel("pf.fail");
        String startLbl = fn.nextLabel("pf.start");
        String signDoneLbl = fn.nextLabel("pf.signdone");
        String chkNanLbl = fn.nextLabel("pf.chknan");
        String retNanLbl = fn.nextLabel("pf.retnan");
        String chkInfLbl = fn.nextLabel("pf.chkinf");
        String retInfLbl = fn.nextLabel("pf.retinf");
        String retZeroLbl = fn.nextLabel("pf.retzero");
        String parseInitLbl = fn.nextLabel("pf.pinit");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isEmpty + " = icmp eq i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + failLbl + ", label %" + startLbl);

        fn.startBlock(startLbl);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i1 false, ptr " + signAddr);
        String c0 = fn.nextTemp("c0");
        String isMin = fn.nextTemp("ismin");
        String setMinLbl = fn.nextLabel("pf.setmin");
        String chkPlusLbl = fn.nextLabel("pf.chkplus");
        String setPlusLbl = fn.nextLabel("pf.setplus");
        fn.emit(c0 + " = load i8, ptr " + ptr);
        fn.emit(isMin + " = icmp eq i8 " + c0 + ", 45");
        fn.emitTerminator("br i1 " + isMin + ", label %" + setMinLbl + ", label %" + chkPlusLbl);

        fn.startBlock(setMinLbl);
        fn.emit("store i1 true, ptr " + signAddr);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + signDoneLbl);

        fn.startBlock(chkPlusLbl);
        String isPl = fn.nextTemp("ispl");
        fn.emit(isPl + " = icmp eq i8 " + c0 + ", 43");
        fn.emitTerminator("br i1 " + isPl + ", label %" + setPlusLbl + ", label %" + signDoneLbl);

        fn.startBlock(setPlusLbl);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + signDoneLbl);

        // Check NaN / Infinity
        fn.startBlock(signDoneLbl);
        String sIdx = fn.nextTemp("sidx");
        String remPtr = fn.nextTemp("remp");
        String remLen = fn.nextTemp("reml");
        fn.emit(sIdx + " = load i64, ptr " + idxAddr);
        fn.emit(remPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + sIdx);
        fn.emit(remLen + " = sub i64 " + len + ", " + sIdx);
        String remSlice = packSlice(fn, remPtr, remLen, "rems");
        fn.emitTerminator("br label %" + chkNanLbl);

        fn.startBlock(chkNanLbl);
        LlvmValue nanV = buildConstantStringValue(nanStr, fn);
        String isNanStr = fn.nextTemp("isns");
        fn.emit(isNanStr + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + remSlice + ", " + nanV.typed() + ")");
        fn.emitTerminator("br i1 " + isNanStr + ", label %" + retNanLbl + ", label %" + chkInfLbl);

        fn.startBlock(retNanLbl);
        String nanExpP = fn.nextTemp("nanep");
        String fbm1 = fn.nextTemp("fbm1");
        String qbit = fn.nextTemp("qbit");
        String nanBits = fn.nextTemp("nanb");
        fn.emit(nanExpP + " = shl i128 " + infExp128 + ", " + fracBits128);
        fn.emit(fbm1 + " = sub i128 " + fracBits128 + ", 1");
        fn.emit(qbit + " = shl i128 1, " + fbm1);
        fn.emit(nanBits + " = or i128 " + nanExpP + ", " + qbit);
        fn.emitTerminator("ret i128 " + nanBits);

        fn.startBlock(chkInfLbl);
        LlvmValue infV = buildConstantStringValue(infStr, fn);
        String isInfStr = fn.nextTemp("isis");
        fn.emit(isInfStr + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + remSlice + ", " + infV.typed() + ")");
        fn.emitTerminator("br i1 " + isInfStr + ", label %" + retInfLbl + ", label %" + parseInitLbl);

        // Parse mantissa digits
        fn.startBlock(parseInitLbl);
        for (int idx = 0; idx < 7; idx++) {
            String lp = fn.nextTemp("lp");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + lp);
        }
        fn.emit("store i32 0, ptr " + sigDigAddr);
        fn.emit("store i32 0, ptr " + totDigAddr);
        fn.emit("store i1 false, ptr " + inFracAddr);
        fn.emit("store i32 0, ptr " + e10Addr);
        fn.emit("store i1 false, ptr " + stickyAddr);

        String mLoop = fn.nextLabel("pf.mloop");
        String mBody = fn.nextLabel("pf.mbody");
        String mDig = fn.nextLabel("pf.mdig");
        String mLeadZ = fn.nextLabel("pf.mlz");
        String mAccum = fn.nextLabel("pf.macc");
        String mMulLoop = fn.nextLabel("pf.mmul");
        String mMulBody = fn.nextLabel("pf.mmulb");
        String mMulDone = fn.nextLabel("pf.mmuld");
        String mExcess = fn.nextLabel("pf.mexc");
        String mStep = fn.nextLabel("pf.mstep");
        String mChkDot = fn.nextLabel("pf.mdot");
        String mAfter = fn.nextLabel("pf.mafter");
        fn.emitTerminator("br label %" + mLoop);

        fn.startBlock(mLoop);
        String mi = fn.nextTemp("mi");
        String mMore = fn.nextTemp("mmore");
        fn.emit(mi + " = load i64, ptr " + idxAddr);
        fn.emit(mMore + " = icmp ult i64 " + mi + ", " + len);
        fn.emitTerminator("br i1 " + mMore + ", label %" + mBody + ", label %" + mAfter);

        fn.startBlock(mBody);
        String mcp = fn.nextTemp("mcp");
        String mch = fn.nextTemp("mch");
        String mge0 = fn.nextTemp("mge0");
        String mle9 = fn.nextTemp("mle9");
        String misd = fn.nextTemp("misd");
        fn.emit(mcp + " = getelementptr i8, ptr " + ptr + ", i64 " + mi);
        fn.emit(mch + " = load i8, ptr " + mcp);
        fn.emit(mge0 + " = icmp uge i8 " + mch + ", 48");
        fn.emit(mle9 + " = icmp ule i8 " + mch + ", 57");
        fn.emit(misd + " = and i1 " + mge0 + ", " + mle9);
        fn.emitTerminator("br i1 " + misd + ", label %" + mDig + ", label %" + mChkDot);

        fn.startBlock(mDig);
        String md8 = fn.nextTemp("md8");
        String md128 = fn.nextTemp("md128");
        String td0 = fn.nextTemp("td0");
        String td1 = fn.nextTemp("td1");
        String sd0 = fn.nextTemp("sd0");
        String sdZero = fn.nextTemp("sdz");
        String dZero = fn.nextTemp("dz");
        String isLeadZero = fn.nextTemp("ilz");
        String chkLim = fn.nextLabel("pf.chklim");
        fn.emit(md8 + " = sub i8 " + mch + ", 48");
        fn.emit(md128 + " = zext i8 " + md8 + " to i128");
        fn.emit(td0 + " = load i32, ptr " + totDigAddr);
        fn.emit(td1 + " = add i32 " + td0 + ", 1");
        fn.emit("store i32 " + td1 + ", ptr " + totDigAddr);
        fn.emit(sd0 + " = load i32, ptr " + sigDigAddr);
        fn.emit(sdZero + " = icmp eq i32 " + sd0 + ", 0");
        fn.emit(dZero + " = icmp eq i8 " + md8 + ", 0");
        fn.emit(isLeadZero + " = and i1 " + sdZero + ", " + dZero);
        fn.emitTerminator("br i1 " + isLeadZero + ", label %" + mLeadZ + ", label %" + chkLim);

        fn.startBlock(mLeadZ);
        String inf0 = fn.nextTemp("inf0");
        String e0 = fn.nextTemp("e0");
        String em1v = fn.nextTemp("em1v");
        String e0n = fn.nextTemp("e0n");
        fn.emit(inf0 + " = load i1, ptr " + inFracAddr);
        fn.emit(e0 + " = load i32, ptr " + e10Addr);
        fn.emit(em1v + " = sub i32 " + e0 + ", 1");
        fn.emit(e0n + " = select i1 " + inf0 + ", i32 " + em1v + ", i32 " + e0);
        fn.emit("store i32 " + e0n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(chkLim);
        String lt130 = fn.nextTemp("lt130");
        fn.emit(lt130 + " = icmp slt i32 " + sd0 + ", 130");
        fn.emitTerminator("br i1 " + lt130 + ", label %" + mAccum + ", label %" + mExcess);

        fn.startBlock(mAccum);
        fn.emit("store i128 " + md128 + ", ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + kAddr);
        fn.emitTerminator("br label %" + mMulLoop);

        fn.startBlock(mMulLoop);
        String mk = fn.nextTemp("mk");
        String mkLt = fn.nextTemp("mklt");
        fn.emit(mk + " = load i64, ptr " + kAddr);
        fn.emit(mkLt + " = icmp ult i64 " + mk + ", 7");
        fn.emitTerminator("br i1 " + mkLt + ", label %" + mMulBody + ", label %" + mMulDone);

        fn.startBlock(mMulBody);
        String mlp = fn.nextTemp("mlp");
        String mlv = fn.nextTemp("mlv");
        String ml128 = fn.nextTemp("ml128");
        String ml10 = fn.nextTemp("ml10");
        String mcr = fn.nextTemp("mcr");
        String msum = fn.nextTemp("msum");
        String mlo = fn.nextTemp("mlo");
        String mhi = fn.nextTemp("mhi");
        String nmk = fn.nextTemp("nmk");
        fn.emit(mlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + mk);
        fn.emit(mlv + " = load i64, ptr " + mlp);
        fn.emit(ml128 + " = zext i64 " + mlv + " to i128");
        fn.emit(ml10 + " = mul i128 " + ml128 + ", 10");
        fn.emit(mcr + " = load i128, ptr " + carryAddr);
        fn.emit(msum + " = add i128 " + ml10 + ", " + mcr);
        fn.emit(mlo + " = trunc i128 " + msum + " to i64");
        fn.emit(mhi + " = lshr i128 " + msum + ", 64");
        fn.emit("store i64 " + mlo + ", ptr " + mlp);
        fn.emit("store i128 " + mhi + ", ptr " + carryAddr);
        fn.emit(nmk + " = add i64 " + mk + ", 1");
        fn.emit("store i64 " + nmk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + mMulLoop);

        fn.startBlock(mMulDone);
        String sd1 = fn.nextTemp("sd1");
        String inf1 = fn.nextTemp("inf1");
        String e1 = fn.nextTemp("e1");
        String e1m = fn.nextTemp("e1m");
        String e1n = fn.nextTemp("e1n");
        fn.emit(sd1 + " = add i32 " + sd0 + ", 1");
        fn.emit("store i32 " + sd1 + ", ptr " + sigDigAddr);
        fn.emit(inf1 + " = load i1, ptr " + inFracAddr);
        fn.emit(e1 + " = load i32, ptr " + e10Addr);
        fn.emit(e1m + " = sub i32 " + e1 + ", 1");
        fn.emit(e1n + " = select i1 " + inf1 + ", i32 " + e1m + ", i32 " + e1);
        fn.emit("store i32 " + e1n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mExcess);
        String dNz = fn.nextTemp("dnz");
        String ost = fn.nextTemp("ost");
        String nst = fn.nextTemp("nst");
        String inf2 = fn.nextTemp("inf2");
        String e2v0 = fn.nextTemp("e2v0");
        String e2p = fn.nextTemp("e2p");
        String e2n = fn.nextTemp("e2n");
        fn.emit(dNz + " = icmp ne i8 " + md8 + ", 0");
        fn.emit(ost + " = load i1, ptr " + stickyAddr);
        fn.emit(nst + " = or i1 " + ost + ", " + dNz);
        fn.emit("store i1 " + nst + ", ptr " + stickyAddr);
        fn.emit(inf2 + " = load i1, ptr " + inFracAddr);
        fn.emit(e2v0 + " = load i32, ptr " + e10Addr);
        fn.emit(e2p + " = add i32 " + e2v0 + ", 1");
        fn.emit(e2n + " = select i1 " + inf2 + ", i32 " + e2v0 + ", i32 " + e2p);
        fn.emit("store i32 " + e2n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mChkDot);
        String isDot = fn.nextTemp("isdot");
        String alreadyF = fn.nextTemp("alrf");
        String notF = fn.nextTemp("notf");
        String takeDot = fn.nextTemp("tkdot");
        String setDotLbl = fn.nextLabel("pf.setdot");
        fn.emit(isDot + " = icmp eq i8 " + mch + ", 46");
        fn.emit(alreadyF + " = load i1, ptr " + inFracAddr);
        fn.emit(notF + " = xor i1 " + alreadyF + ", true");
        fn.emit(takeDot + " = and i1 " + isDot + ", " + notF);
        fn.emitTerminator("br i1 " + takeDot + ", label %" + setDotLbl + ", label %" + mAfter);

        fn.startBlock(setDotLbl);
        fn.emit("store i1 true, ptr " + inFracAddr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mStep);
        String nmi = fn.nextTemp("nmi");
        fn.emit(nmi + " = add i64 " + mi + ", 1");
        fn.emit("store i64 " + nmi + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + mLoop);

        // After mantissa: require totDigits > 0, parse optional exponent
        fn.startBlock(mAfter);
        String finTd = fn.nextTemp("fintd");
        String hasAnyDig = fn.nextTemp("hadig");
        String chkExpLbl = fn.nextLabel("pf.chkexp");
        String expStartLbl = fn.nextLabel("pf.expst");
        String expDoneLbl = fn.nextLabel("pf.expdn");
        fn.emit(finTd + " = load i32, ptr " + totDigAddr);
        fn.emit(hasAnyDig + " = icmp sgt i32 " + finTd + ", 0");
        fn.emitTerminator("br i1 " + hasAnyDig + ", label %" + chkExpLbl + ", label %" + failLbl);

        fn.startBlock(chkExpLbl);
        String ei0 = fn.nextTemp("ei0");
        String hasRem = fn.nextTemp("hrem");
        String chkEChar = fn.nextLabel("pf.chke");
        fn.emit(ei0 + " = load i64, ptr " + idxAddr);
        fn.emit(hasRem + " = icmp ult i64 " + ei0 + ", " + len);
        fn.emitTerminator("br i1 " + hasRem + ", label %" + chkEChar + ", label %" + expDoneLbl);

        fn.startBlock(chkEChar);
        String ecp = fn.nextTemp("ecp");
        String ech = fn.nextTemp("ech");
        String isLoE = fn.nextTemp("isloe");
        String isHiE = fn.nextTemp("ishie");
        String isE = fn.nextTemp("ise");
        fn.emit(ecp + " = getelementptr i8, ptr " + ptr + ", i64 " + ei0);
        fn.emit(ech + " = load i8, ptr " + ecp);
        fn.emit(isLoE + " = icmp eq i8 " + ech + ", 101");
        fn.emit(isHiE + " = icmp eq i8 " + ech + ", 69");
        fn.emit(isE + " = or i1 " + isLoE + ", " + isHiE);
        fn.emitTerminator("br i1 " + isE + ", label %" + expStartLbl + ", label %" + failLbl);

        fn.startBlock(expStartLbl);
        String ei1 = fn.nextTemp("ei1");
        String expHasMore = fn.nextTemp("ehm");
        String expSignChk = fn.nextLabel("pf.esgn");
        String expLoop = fn.nextLabel("pf.eloop");
        String expBody = fn.nextLabel("pf.ebody");
        String expApply = fn.nextLabel("pf.eapp");
        fn.emit(ei1 + " = add i64 " + ei0 + ", 1");
        fn.emit("store i64 " + ei1 + ", ptr " + idxAddr);
        fn.emit("store i1 false, ptr " + expNegAddr);
        fn.emit("store i32 0, ptr " + expValAddr);
        fn.emit("store i32 0, ptr " + expDigAddr);
        fn.emit(expHasMore + " = icmp ult i64 " + ei1 + ", " + len);
        fn.emitTerminator("br i1 " + expHasMore + ", label %" + expSignChk + ", label %" + failLbl);

        fn.startBlock(expSignChk);
        String escp = fn.nextTemp("escp");
        String esch = fn.nextTemp("esch");
        String esMin = fn.nextTemp("esmin");
        String esPl = fn.nextTemp("espl");
        String esAny = fn.nextTemp("esany");
        String ei2 = fn.nextTemp("ei2");
        String eiNext = fn.nextTemp("ein");
        fn.emit(escp + " = getelementptr i8, ptr " + ptr + ", i64 " + ei1);
        fn.emit(esch + " = load i8, ptr " + escp);
        fn.emit(esMin + " = icmp eq i8 " + esch + ", 45");
        fn.emit(esPl + " = icmp eq i8 " + esch + ", 43");
        fn.emit(esAny + " = or i1 " + esMin + ", " + esPl);
        fn.emit("store i1 " + esMin + ", ptr " + expNegAddr);
        fn.emit(ei2 + " = add i64 " + ei1 + ", 1");
        fn.emit(eiNext + " = select i1 " + esAny + ", i64 " + ei2 + ", i64 " + ei1);
        fn.emit("store i64 " + eiNext + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + expLoop);

        fn.startBlock(expLoop);
        String eli = fn.nextTemp("eli");
        String elMore = fn.nextTemp("elmore");
        fn.emit(eli + " = load i64, ptr " + idxAddr);
        fn.emit(elMore + " = icmp ult i64 " + eli + ", " + len);
        fn.emitTerminator("br i1 " + elMore + ", label %" + expBody + ", label %" + expApply);

        fn.startBlock(expBody);
        String edcp = fn.nextTemp("edcp");
        String edch = fn.nextTemp("edch");
        String edge0 = fn.nextTemp("edge0");
        String edle9 = fn.nextTemp("edle9");
        String edisd = fn.nextTemp("edisd");
        String expDigOk = fn.nextLabel("pf.edok");
        fn.emit(edcp + " = getelementptr i8, ptr " + ptr + ", i64 " + eli);
        fn.emit(edch + " = load i8, ptr " + edcp);
        fn.emit(edge0 + " = icmp uge i8 " + edch + ", 48");
        fn.emit(edle9 + " = icmp ule i8 " + edch + ", 57");
        fn.emit(edisd + " = and i1 " + edge0 + ", " + edle9);
        fn.emitTerminator("br i1 " + edisd + ", label %" + expDigOk + ", label %" + failLbl);

        fn.startBlock(expDigOk);
        String edg0 = fn.nextTemp("edg0");
        String edg1 = fn.nextTemp("edg1");
        String ev0 = fn.nextTemp("ev0");
        String evLt = fn.nextTemp("evlt");
        String ed8 = fn.nextTemp("ed8");
        String ed32 = fn.nextTemp("ed32");
        String ev10 = fn.nextTemp("ev10");
        String evAdd = fn.nextTemp("evadd");
        String ev1 = fn.nextTemp("ev1");
        String neli = fn.nextTemp("neli");
        fn.emit(edg0 + " = load i32, ptr " + expDigAddr);
        fn.emit(edg1 + " = add i32 " + edg0 + ", 1");
        fn.emit("store i32 " + edg1 + ", ptr " + expDigAddr);
        fn.emit(ev0 + " = load i32, ptr " + expValAddr);
        fn.emit(evLt + " = icmp slt i32 " + ev0 + ", 1000000");
        fn.emit(ed8 + " = sub i8 " + edch + ", 48");
        fn.emit(ed32 + " = zext i8 " + ed8 + " to i32");
        fn.emit(ev10 + " = mul i32 " + ev0 + ", 10");
        fn.emit(evAdd + " = add i32 " + ev10 + ", " + ed32);
        fn.emit(ev1 + " = select i1 " + evLt + ", i32 " + evAdd + ", i32 " + ev0);
        fn.emit("store i32 " + ev1 + ", ptr " + expValAddr);
        fn.emit(neli + " = add i64 " + eli + ", 1");
        fn.emit("store i64 " + neli + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + expLoop);

        fn.startBlock(expApply);
        String finEd = fn.nextTemp("fined");
        String hasEd = fn.nextTemp("hased");
        String expApplyOk = fn.nextLabel("pf.eappok");
        fn.emit(finEd + " = load i32, ptr " + expDigAddr);
        fn.emit(hasEd + " = icmp sgt i32 " + finEd + ", 0");
        fn.emitTerminator("br i1 " + hasEd + ", label %" + expApplyOk + ", label %" + failLbl);

        fn.startBlock(expApplyOk);
        String fev = fn.nextTemp("fev");
        String fen = fn.nextTemp("fen");
        String feNeg = fn.nextTemp("feneg");
        String feSigned = fn.nextTemp("fesig");
        String curE10 = fn.nextTemp("ce10");
        String totE10 = fn.nextTemp("te10");
        fn.emit(fev + " = load i32, ptr " + expValAddr);
        fn.emit(fen + " = load i1, ptr " + expNegAddr);
        fn.emit(feNeg + " = sub i32 0, " + fev);
        fn.emit(feSigned + " = select i1 " + fen + ", i32 " + feNeg + ", i32 " + fev);
        fn.emit(curE10 + " = load i32, ptr " + e10Addr);
        fn.emit(totE10 + " = add i32 " + curE10 + ", " + feSigned);
        fn.emit("store i32 " + totE10 + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + expDoneLbl);

        // Syntax valid! Check zero & quick range bounds
        fn.startBlock(expDoneLbl);
        String finIdx = fn.nextTemp("finidx");
        String atEnd = fn.nextTemp("atend");
        String chkZeroLbl = fn.nextLabel("pf.chkz");
        fn.emit(finIdx + " = load i64, ptr " + idxAddr);
        fn.emit(atEnd + " = icmp eq i64 " + finIdx + ", " + len);
        fn.emitTerminator("br i1 " + atEnd + ", label %" + chkZeroLbl + ", label %" + failLbl);

        fn.startBlock(chkZeroLbl);
        String finSd = fn.nextTemp("finsd");
        String sdIsZero = fn.nextTemp("sdiz");
        String rngChkLbl = fn.nextLabel("pf.rng");
        fn.emit(finSd + " = load i32, ptr " + sigDigAddr);
        fn.emit(sdIsZero + " = icmp eq i32 " + finSd + ", 0");
        fn.emitTerminator("br i1 " + sdIsZero + ", label %" + retZeroLbl + ", label %" + rngChkLbl);

        fn.startBlock(rngChkLbl);
        String e10Fin = fn.nextTemp("e10f");
        String e10PlusSd = fn.nextTemp("e10ps");
        String e10Mul = fn.nextTemp("e10m");
        String approxE2 = fn.nextTemp("ae2");
        String maxLim = fn.nextTemp("maxl");
        String minLim0 = fn.nextTemp("minl0");
        String minLim = fn.nextTemp("minl");
        String fastOvf = fn.nextTemp("fovf");
        String chkFastUnd = fn.nextLabel("pf.fund");
        String scaleDecLbl = fn.nextLabel("pf.sdec");
        fn.emit(e10Fin + " = load i32, ptr " + e10Addr);
        fn.emit(e10PlusSd + " = add i32 " + e10Fin + ", " + finSd);
        fn.emit(e10Mul + " = mul i32 " + e10PlusSd + ", 3322");
        fn.emit(approxE2 + " = sdiv i32 " + e10Mul + ", 1000");
        fn.emit(maxLim + " = add i32 " + bias + ", 16");
        fn.emit(fastOvf + " = icmp sgt i32 " + approxE2 + ", " + maxLim);
        fn.emitTerminator("br i1 " + fastOvf + ", label %" + retInfLbl + ", label %" + chkFastUnd);

        fn.startBlock(chkFastUnd);
        String fastUnd = fn.nextTemp("fund");
        fn.emit(minLim0 + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minLim + " = sub i32 " + minLim0 + ", 16");
        fn.emit(fastUnd + " = icmp slt i32 " + approxE2 + ", " + minLim);
        fn.emitTerminator("br i1 " + fastUnd + ", label %" + retZeroLbl + ", label %" + scaleDecLbl);

        // Scale limbs by 5^e10
        fn.startBlock(scaleDecLbl);
        fn.emit("store i32 " + e10Fin + ", ptr " + e2Addr);
        String e10Pos = fn.nextTemp("e10pos");
        String posInit = fn.nextLabel("pf.posinit");
        String chkNeg5 = fn.nextLabel("pf.chkneg5");
        String negInit = fn.nextLabel("pf.neginit");
        String finalNormLbl = fn.nextLabel("pf.fnorm");
        fn.emit(e10Pos + " = icmp sgt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Pos + ", label %" + posInit + ", label %" + chkNeg5);

        // Positive e10: multiply limbs by 5^step
        fn.startBlock(posInit);
        fn.emit("store i32 " + e10Fin + ", ptr " + rem5Addr);
        String p5Cond = fn.nextLabel("pf.p5c");
        String p5Body = fn.nextLabel("pf.p5b");
        String p5MulC = fn.nextLabel("pf.p5mc");
        String p5MulB = fn.nextLabel("pf.p5mb");
        String p5CrChk = fn.nextLabel("pf.p5cr");
        String p5Shift = fn.nextLabel("pf.p5sh");
        String p5Step = fn.nextLabel("pf.p5st");
        fn.emitTerminator("br label %" + p5Cond);

        fn.startBlock(p5Cond);
        String pr5 = fn.nextTemp("pr5");
        String pr5Gt = fn.nextTemp("pr5gt");
        fn.emit(pr5 + " = load i32, ptr " + rem5Addr);
        fn.emit(pr5Gt + " = icmp sgt i32 " + pr5 + ", 0");
        fn.emitTerminator("br i1 " + pr5Gt + ", label %" + p5Body + ", label %" + finalNormLbl);

        fn.startBlock(p5Body);
        String pGt13 = fn.nextTemp("pgt13");
        String pStep = fn.nextTemp("pstep");
        String pStep64 = fn.nextTemp("pst64");
        String pFacPtr = fn.nextTemp("pfp");
        String pFac64 = fn.nextTemp("pf64");
        String pFac128 = fn.nextTemp("pf128");
        fn.emit(pGt13 + " = icmp sgt i32 " + pr5 + ", 13");
        fn.emit(pStep + " = select i1 " + pGt13 + ", i32 13, i32 " + pr5);
        fn.emit(pStep64 + " = zext i32 " + pStep + " to i64");
        fn.emit(pFacPtr + " = getelementptr [14 x i64], ptr @__mar_pow5_tbl, i64 0, i64 " + pStep64);
        fn.emit(pFac64 + " = load i64, ptr " + pFacPtr);
        fn.emit(pFac128 + " = zext i64 " + pFac64 + " to i128");
        fn.emit("store i128 0, ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + kAddr);
        fn.emitTerminator("br label %" + p5MulC);

        fn.startBlock(p5MulC);
        String pk = fn.nextTemp("pk");
        String pkLt = fn.nextTemp("pklt");
        fn.emit(pk + " = load i64, ptr " + kAddr);
        fn.emit(pkLt + " = icmp ult i64 " + pk + ", 7");
        fn.emitTerminator("br i1 " + pkLt + ", label %" + p5MulB + ", label %" + p5CrChk);

        fn.startBlock(p5MulB);
        String plp = fn.nextTemp("plp");
        String plv = fn.nextTemp("plv");
        String pl128 = fn.nextTemp("pl128");
        String pmul = fn.nextTemp("pmul");
        String pcr = fn.nextTemp("pcr");
        String psum = fn.nextTemp("psum");
        String plo = fn.nextTemp("plo");
        String phi = fn.nextTemp("phi");
        String npk = fn.nextTemp("npk");
        fn.emit(plp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + pk);
        fn.emit(plv + " = load i64, ptr " + plp);
        fn.emit(pl128 + " = zext i64 " + plv + " to i128");
        fn.emit(pmul + " = mul i128 " + pl128 + ", " + pFac128);
        fn.emit(pcr + " = load i128, ptr " + carryAddr);
        fn.emit(psum + " = add i128 " + pmul + ", " + pcr);
        fn.emit(plo + " = trunc i128 " + psum + " to i64");
        fn.emit(phi + " = lshr i128 " + psum + ", 64");
        fn.emit("store i64 " + plo + ", ptr " + plp);
        fn.emit("store i128 " + phi + ", ptr " + carryAddr);
        fn.emit(npk + " = add i64 " + pk + ", 1");
        fn.emit("store i64 " + npk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + p5MulC);

        fn.startBlock(p5CrChk);
        String pFinCr128 = fn.nextTemp("pfcr128");
        String pFinCr = fn.nextTemp("pfcr");
        String pHasCr = fn.nextTemp("phascr");
        fn.emit(pFinCr128 + " = load i128, ptr " + carryAddr);
        fn.emit(pFinCr + " = trunc i128 " + pFinCr128 + " to i64");
        fn.emit(pHasCr + " = icmp ne i64 " + pFinCr + ", 0");
        fn.emitTerminator("br i1 " + pHasCr + ", label %" + p5Shift + ", label %" + p5Step);

        fn.startBlock(p5Shift);
        String crLz = fn.nextTemp("crlz");
        String sh64 = fn.nextTemp("sh64");
        String invSh = fn.nextTemp("invsh");
        String shMask0 = fn.nextTemp("shm0");
        String shMask = fn.nextTemp("shm");
        String l0Cur = fn.nextTemp("l0c");
        String lost = fn.nextTemp("lost");
        String lostNz = fn.nextTemp("lostnz");
        String pst0 = fn.nextTemp("pst0");
        String pst1 = fn.nextTemp("pst1");
        fn.emit(crLz + " = call i64 @llvm.ctlz.i64(i64 " + pFinCr + ", i1 true)");
        fn.emit(sh64 + " = sub i64 64, " + crLz);
        fn.emit(invSh + " = sub i64 64, " + sh64);
        fn.emit(shMask0 + " = shl i64 1, " + sh64);
        fn.emit(shMask + " = sub i64 " + shMask0 + ", 1");
        fn.emit(l0Cur + " = load i64, ptr " + limbsArr);
        fn.emit(lost + " = and i64 " + l0Cur + ", " + shMask);
        fn.emit(lostNz + " = icmp ne i64 " + lost + ", 0");
        fn.emit(pst0 + " = load i1, ptr " + stickyAddr);
        fn.emit(pst1 + " = or i1 " + pst0 + ", " + lostNz);
        fn.emit("store i1 " + pst1 + ", ptr " + stickyAddr);
        for (int idx = 0; idx < 6; idx++) {
            String cp = fn.nextTemp("cp");
            String np = fn.nextTemp("np");
            String cv = fn.nextTemp("cv");
            String nv = fn.nextTemp("nv");
            String sr = fn.nextTemp("sr");
            String sl = fn.nextTemp("sl");
            String comb = fn.nextTemp("cb");
            fn.emit(cp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(np + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx + 1));
            fn.emit(cv + " = load i64, ptr " + cp);
            fn.emit(nv + " = load i64, ptr " + np);
            fn.emit(sr + " = lshr i64 " + cv + ", " + sh64);
            fn.emit(sl + " = shl i64 " + nv + ", " + invSh);
            fn.emit(comb + " = or i64 " + sr + ", " + sl);
            fn.emit("store i64 " + comb + ", ptr " + cp);
        }
        String l6p = fn.nextTemp("l6p");
        String l6v = fn.nextTemp("l6v");
        String l6sr = fn.nextTemp("l6sr");
        String crSl = fn.nextTemp("crsl");
        String l6New = fn.nextTemp("l6n");
        String pe2o = fn.nextTemp("pe2o");
        String sh32 = fn.nextTemp("sh32");
        String pe2n = fn.nextTemp("pe2n");
        fn.emit(l6p + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(l6v + " = load i64, ptr " + l6p);
        fn.emit(l6sr + " = lshr i64 " + l6v + ", " + sh64);
        fn.emit(crSl + " = shl i64 " + pFinCr + ", " + invSh);
        fn.emit(l6New + " = or i64 " + l6sr + ", " + crSl);
        fn.emit("store i64 " + l6New + ", ptr " + l6p);
        fn.emit(pe2o + " = load i32, ptr " + e2Addr);
        fn.emit(sh32 + " = trunc i64 " + sh64 + " to i32");
        fn.emit(pe2n + " = add i32 " + pe2o + ", " + sh32);
        fn.emit("store i32 " + pe2n + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + p5Step);

        fn.startBlock(p5Step);
        String npr5 = fn.nextTemp("npr5");
        fn.emit(npr5 + " = sub i32 " + pr5 + ", " + pStep);
        fn.emit("store i32 " + npr5 + ", ptr " + rem5Addr);
        fn.emitTerminator("br label %" + p5Cond);

        // Negative e10: normalize left then divide by 5^step
        fn.startBlock(chkNeg5);
        String e10Neg = fn.nextTemp("e10neg");
        fn.emit(e10Neg + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Neg + ", label %" + negInit + ", label %" + finalNormLbl);

        fn.startBlock(negInit);
        String negR5 = fn.nextTemp("negr5");
        fn.emit(negR5 + " = sub i32 0, " + e10Fin);
        fn.emit("store i32 " + negR5 + ", ptr " + rem5Addr);
        String n5Cond = fn.nextLabel("pf.n5c");
        String n5Body = fn.nextLabel("pf.n5b");
        String n5DivC = fn.nextLabel("pf.n5dc");
        String n5DivB = fn.nextLabel("pf.n5db");
        String n5Step = fn.nextLabel("pf.n5st");
        fn.emitTerminator("br label %" + n5Cond);

        fn.startBlock(n5Cond);
        String nr5 = fn.nextTemp("nr5");
        String nr5Gt = fn.nextTemp("nr5gt");
        fn.emit(nr5 + " = load i32, ptr " + rem5Addr);
        fn.emit(nr5Gt + " = icmp sgt i32 " + nr5 + ", 0");
        fn.emitTerminator("br i1 " + nr5Gt + ", label %" + n5Body + ", label %" + finalNormLbl);

        fn.startBlock(n5Body);
        emitNormalizeLimbs7Left(fn, limbsArr, e2Addr);
        String nGt13 = fn.nextTemp("ngt13");
        String nStep = fn.nextTemp("nstep");
        String nStep64 = fn.nextTemp("nst64");
        String nDivPtr = fn.nextTemp("ndp");
        String nDiv64 = fn.nextTemp("nd64");
        fn.emit(nGt13 + " = icmp sgt i32 " + nr5 + ", 13");
        fn.emit(nStep + " = select i1 " + nGt13 + ", i32 13, i32 " + nr5);
        fn.emit(nStep64 + " = zext i32 " + nStep + " to i64");
        fn.emit(nDivPtr + " = getelementptr [14 x i64], ptr @__mar_pow5_tbl, i64 0, i64 " + nStep64);
        fn.emit(nDiv64 + " = load i64, ptr " + nDivPtr);
        fn.emit("store i128 0, ptr " + carryAddr);
        fn.emit("store i64 6, ptr " + kAddr);
        fn.emitTerminator("br label %" + n5DivC);

        fn.startBlock(n5DivC);
        String nk = fn.nextTemp("nk");
        String nkGe = fn.nextTemp("nkge");
        fn.emit(nk + " = load i64, ptr " + kAddr);
        fn.emit(nkGe + " = icmp sge i64 " + nk + ", 0");
        fn.emitTerminator("br i1 " + nkGe + ", label %" + n5DivB + ", label %" + n5Step);

        // Split 64-bit limb into two 32-bit halves so division uses native udiv/urem i64 (no __udivti3!).
        fn.startBlock(n5DivB);
        String nlp = fn.nextTemp("nlp");
        String nlv = fn.nextTemp("nlv");
        String nrem128 = fn.nextTemp("nrem128");
        String nrem64 = fn.nextTemp("nrem64");
        String lHi32 = fn.nextTemp("lhi");
        String lLo32 = fn.nextTemp("llo");
        String rSh32 = fn.nextTemp("rsh");
        String curHi = fn.nextTemp("chi");
        String qHi = fn.nextTemp("qhi");
        String rem1 = fn.nextTemp("rem1");
        String r1Sh32 = fn.nextTemp("r1sh");
        String curLo = fn.nextTemp("clo");
        String qLo = fn.nextTemp("qlo");
        String rem2 = fn.nextTemp("rem2");
        String qHiSh = fn.nextTemp("qhish");
        String nq64 = fn.nextTemp("nq64");
        String rem2_128 = fn.nextTemp("r2_128");
        String nnk = fn.nextTemp("nnk");
        fn.emit(nlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + nk);
        fn.emit(nlv + " = load i64, ptr " + nlp);
        fn.emit(nrem128 + " = load i128, ptr " + carryAddr);
        fn.emit(nrem64 + " = trunc i128 " + nrem128 + " to i64");
        fn.emit(lHi32 + " = lshr i64 " + nlv + ", 32");
        fn.emit(lLo32 + " = and i64 " + nlv + ", 4294967295");
        fn.emit(rSh32 + " = shl i64 " + nrem64 + ", 32");
        fn.emit(curHi + " = or i64 " + rSh32 + ", " + lHi32);
        fn.emit(qHi + " = udiv i64 " + curHi + ", " + nDiv64);
        fn.emit(rem1 + " = urem i64 " + curHi + ", " + nDiv64);
        fn.emit(r1Sh32 + " = shl i64 " + rem1 + ", 32");
        fn.emit(curLo + " = or i64 " + r1Sh32 + ", " + lLo32);
        fn.emit(qLo + " = udiv i64 " + curLo + ", " + nDiv64);
        fn.emit(rem2 + " = urem i64 " + curLo + ", " + nDiv64);
        fn.emit(qHiSh + " = shl i64 " + qHi + ", 32");
        fn.emit(nq64 + " = or i64 " + qHiSh + ", " + qLo);
        fn.emit("store i64 " + nq64 + ", ptr " + nlp);
        fn.emit(rem2_128 + " = zext i64 " + rem2 + " to i128");
        fn.emit("store i128 " + rem2_128 + ", ptr " + carryAddr);
        fn.emit(nnk + " = sub i64 " + nk + ", 1");
        fn.emit("store i64 " + nnk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + n5DivC);

        fn.startBlock(n5Step);
        String finRem = fn.nextTemp("frem");
        String remNz = fn.nextTemp("remnz");
        String nst0 = fn.nextTemp("nst0");
        String nst1 = fn.nextTemp("nst1");
        String nnr5 = fn.nextTemp("nnr5");
        fn.emit(finRem + " = load i128, ptr " + carryAddr);
        fn.emit(remNz + " = icmp ne i128 " + finRem + ", 0");
        fn.emit(nst0 + " = load i1, ptr " + stickyAddr);
        fn.emit(nst1 + " = or i1 " + nst0 + ", " + remNz);
        fn.emit("store i1 " + nst1 + ", ptr " + stickyAddr);
        fn.emit(nnr5 + " = sub i32 " + nr5 + ", " + nStep);
        fn.emit("store i32 " + nnr5 + ", ptr " + rem5Addr);
        fn.emitTerminator("br label %" + n5Cond);

        // Final normalization & IEEE 754 round-to-nearest-even packing
        fn.startBlock(finalNormLbl);
        emitNormalizeLimbs7Left(fn, limbsArr, e2Addr);
        String finE2 = fn.nextTemp("fe2");
        String unbExp = fn.nextTemp("uexp");
        String gtMax = fn.nextTemp("gtmax");
        String chkDeepUnd = fn.nextLabel("pf.dund");
        String extractLbl = fn.nextLabel("pf.extr");
        fn.emit(finE2 + " = load i32, ptr " + e2Addr);
        fn.emit(unbExp + " = add i32 " + finE2 + ", 447");
        fn.emit(gtMax + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtMax + ", label %" + retInfLbl + ", label %" + chkDeepUnd);

        fn.startBlock(chkDeepUnd);
        String minSub0 = fn.nextTemp("msub0");
        String minSubM1 = fn.nextTemp("msubm1");
        String ltMinSub = fn.nextTemp("ltms");
        fn.emit(minSub0 + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minSubM1 + " = sub i32 " + minSub0 + ", 1");
        fn.emit(ltMinSub + " = icmp slt i32 " + unbExp + ", " + minSubM1);
        fn.emitTerminator("br i1 " + ltMinSub + ", label %" + retZeroLbl + ", label %" + extractLbl);

        fn.startBlock(extractLbl);
        String isNorm = fn.nextTemp("isnorm");
        String normKeep = fn.nextTemp("nk");
        String subKeep0 = fn.nextTemp("sk0");
        String subKeep = fn.nextTemp("sk");
        String keepBits = fn.nextTemp("kbits");
        String subTgtExp = fn.nextTemp("stexp");
        String tgtExp = fn.nextTemp("texp");
        String shRight32 = fn.nextTemp("shr32");
        String sShift32 = fn.nextTemp("ssh32");
        String sShift128 = fn.nextTemp("ssh128");
        fn.emit(isNorm + " = icmp sge i32 " + unbExp + ", " + minExp);
        fn.emit(normKeep + " = add i32 %fracBits, 1");
        fn.emit(subKeep0 + " = sub i32 " + unbExp + ", " + minSub0);
        fn.emit(subKeep + " = add i32 " + subKeep0 + ", 1");
        fn.emit(keepBits + " = select i1 " + isNorm + ", i32 " + normKeep + ", i32 " + subKeep);
        fn.emit(subTgtExp + " = sub i32 " + minExp + ", 1");
        fn.emit(tgtExp + " = select i1 " + isNorm + ", i32 " + unbExp + ", i32 " + subTgtExp);
        fn.emit(shRight32 + " = sub i32 448, " + keepBits);
        fn.emit(sShift32 + " = sub i32 " + shRight32 + ", 320");
        fn.emit(sShift128 + " = zext i32 " + sShift32 + " to i128");

        // lowSticky = (limbs[0] | limbs[1] | limbs[2] | limbs[3] | limbs[4]) != 0
        String lowOr = "0";
        for (int idx = 0; idx < 5; idx++) {
            String lp = fn.nextTemp("lp");
            String lv = fn.nextTemp("lv");
            String nlo = fn.nextTemp("lor");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(lv + " = load i64, ptr " + lp);
            fn.emit(nlo + " = or i64 " + lowOr + ", " + lv);
            lowOr = nlo;
        }
        String lowSticky = fn.nextTemp("lstk");
        fn.emit(lowSticky + " = icmp ne i64 " + lowOr + ", 0");

        String p5 = fn.nextTemp("p5");
        String p6 = fn.nextTemp("p6");
        String v5 = fn.nextTemp("v5");
        String v6 = fn.nextTemp("v6");
        String v5_128 = fn.nextTemp("v5_128");
        String v6_128 = fn.nextTemp("v6_128");
        String v6_sh = fn.nextTemp("v6_sh");
        String top128 = fn.nextTemp("top128");
        fn.emit(p5 + " = getelementptr i64, ptr " + limbsArr + ", i64 5");
        fn.emit(p6 + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(v5 + " = load i64, ptr " + p5);
        fn.emit(v6 + " = load i64, ptr " + p6);
        fn.emit(v5_128 + " = zext i64 " + v5 + " to i128");
        fn.emit(v6_128 + " = zext i64 " + v6 + " to i128");
        fn.emit(v6_sh + " = shl i128 " + v6_128 + ", 64");
        fn.emit(top128 + " = or i128 " + v6_sh + ", " + v5_128);

        String isS128 = fn.nextTemp("iss128");
        String s128Lbl = fn.nextLabel("pf.s128");
        String sLt128Lbl = fn.nextLabel("pf.slt128");
        String roundLbl = fn.nextLabel("pf.rnd");
        fn.emit(isS128 + " = icmp eq i32 " + sShift32 + ", 128");
        fn.emitTerminator("br i1 " + isS128 + ", label %" + s128Lbl + ", label %" + sLt128Lbl);

        fn.startBlock(s128Lbl);
        String hb128a = fn.nextTemp("hb128a");
        String hb128 = fn.nextTemp("hb128");
        String mask127a = fn.nextTemp("m127a");
        String mask127 = fn.nextTemp("m127");
        String rem128 = fn.nextTemp("rem128");
        String rs128 = fn.nextTemp("rs128");
        fn.emit(hb128a + " = lshr i128 " + top128 + ", 127");
        fn.emit(hb128 + " = icmp ne i128 " + hb128a + ", 0");
        fn.emit(mask127a + " = shl i128 1, 127");
        fn.emit(mask127 + " = sub i128 " + mask127a + ", 1");
        fn.emit(rem128 + " = and i128 " + top128 + ", " + mask127);
        fn.emit(rs128 + " = icmp ne i128 " + rem128 + ", 0");
        fn.emitTerminator("br label %" + roundLbl);

        fn.startBlock(sLt128Lbl);
        String qLt = fn.nextTemp("qlt");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hbLt = fn.nextTemp("hblt");
        String rMask0 = fn.nextTemp("rm0");
        String rMask = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rsLt = fn.nextTemp("rslt");
        fn.emit(qLt + " = lshr i128 " + top128 + ", " + sShift128);
        fn.emit(sm1 + " = sub i128 " + sShift128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + top128 + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hbLt + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rMask0 + " = shl i128 1, " + sm1);
        fn.emit(rMask + " = sub i128 " + rMask0 + ", 1");
        fn.emit(rAnd + " = and i128 " + top128 + ", " + rMask);
        fn.emit(rsLt + " = icmp ne i128 " + rAnd + ", 0");
        fn.emitTerminator("br label %" + roundLbl);

        fn.startBlock(roundLbl);
        String qPhi = fn.nextTemp("qphi");
        String hbPhi = fn.nextTemp("hbphi");
        String rsPhi = fn.nextTemp("rsphi");
        String baseStk = fn.nextTemp("bstk");
        String stk1 = fn.nextTemp("stk1");
        String finStk = fn.nextTemp("fstk");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tieOrStk = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rndup");
        String qPlus1 = fn.nextTemp("qp1");
        String qRnd = fn.nextTemp("qrnd");
        fn.emit(qPhi + " = phi i128 [ 0, %" + s128Lbl + " ], [ " + qLt + ", %" + sLt128Lbl + " ]");
        fn.emit(hbPhi + " = phi i1 [ " + hb128 + ", %" + s128Lbl + " ], [ " + hbLt + ", %" + sLt128Lbl + " ]");
        fn.emit(rsPhi + " = phi i1 [ " + rs128 + ", %" + s128Lbl + " ], [ " + rsLt + ", %" + sLt128Lbl + " ]");
        fn.emit(baseStk + " = load i1, ptr " + stickyAddr);
        fn.emit(stk1 + " = or i1 " + baseStk + ", " + lowSticky);
        fn.emit(finStk + " = or i1 " + stk1 + ", " + rsPhi);
        fn.emit(qLsb + " = and i128 " + qPhi + ", 1");
        fn.emit(qOdd + " = icmp ne i128 " + qLsb + ", 0");
        fn.emit(tieOrStk + " = or i1 " + finStk + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hbPhi + ", " + tieOrStk);
        fn.emit(qPlus1 + " = add i128 " + qPhi + ", 1");
        fn.emit(qRnd + " = select i1 " + rndUp + ", i128 " + qPlus1 + ", i128 " + qPhi);

        String packSubLbl = fn.nextLabel("pf.psub");
        String packNormLbl = fn.nextLabel("pf.pnorm");
        String packDoneLbl = fn.nextLabel("pf.pdone");
        String isSubFin = fn.nextTemp("issubf");
        fn.emit(isSubFin + " = icmp slt i32 " + tgtExp + ", " + minExp);
        fn.emitTerminator("br i1 " + isSubFin + ", label %" + packSubLbl + ", label %" + packNormLbl);

        fn.startBlock(packSubLbl);
        String oneShF = fn.nextTemp("oshf");
        String subCarry = fn.nextTemp("scar");
        String subBe = fn.nextTemp("sbe");
        String subFr = fn.nextTemp("sfr");
        fn.emit(oneShF + " = shl i128 1, " + fracBits128);
        fn.emit(subCarry + " = icmp uge i128 " + qRnd + ", " + oneShF);
        fn.emit(subBe + " = select i1 " + subCarry + ", i128 1, i128 0");
        fn.emit(subFr + " = select i1 " + subCarry + ", i128 0, i128 " + qRnd);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packNormLbl);
        String fbp1 = fn.nextTemp("fbp1");
        String oneShFp1 = fn.nextTemp("oshfp1");
        String normCarry = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String tePlus1 = fn.nextTemp("tep1");
        String teFin = fn.nextTemp("tefin");
        String normOvf = fn.nextTemp("novf");
        String beNorm32 = fn.nextTemp("ben32");
        String beNorm128 = fn.nextTemp("ben128");
        String fMask0 = fn.nextTemp("fm0");
        String fMask = fn.nextTemp("fm");
        String normFr = fn.nextTemp("nfr");
        String nBe = fn.nextTemp("nbe");
        String nFr = fn.nextTemp("nfrf");
        fn.emit(fbp1 + " = add i128 " + fracBits128 + ", 1");
        fn.emit(oneShFp1 + " = shl i128 1, " + fbp1);
        fn.emit(normCarry + " = icmp uge i128 " + qRnd + ", " + oneShFp1);
        fn.emit(qHalf + " = lshr i128 " + qRnd + ", 1");
        fn.emit(qNorm + " = select i1 " + normCarry + ", i128 " + qHalf + ", i128 " + qRnd);
        fn.emit(tePlus1 + " = add i32 " + tgtExp + ", 1");
        fn.emit(teFin + " = select i1 " + normCarry + ", i32 " + tePlus1 + ", i32 " + tgtExp);
        fn.emit(normOvf + " = icmp sgt i32 " + teFin + ", " + bias);
        fn.emit(beNorm32 + " = add i32 " + teFin + ", " + bias);
        fn.emit(beNorm128 + " = zext i32 " + beNorm32 + " to i128");
        fn.emit(fMask0 + " = shl i128 1, " + fracBits128);
        fn.emit(fMask + " = sub i128 " + fMask0 + ", 1");
        fn.emit(normFr + " = and i128 " + qNorm + ", " + fMask);
        fn.emit(nBe + " = select i1 " + normOvf + ", i128 " + infExp128 + ", i128 " + beNorm128);
        fn.emit(nFr + " = select i1 " + normOvf + ", i128 0, i128 " + normFr);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packDoneLbl);
        String finBe = fn.nextTemp("fbe");
        String finFr = fn.nextTemp("ffr");
        String finSign = fn.nextTemp("fsgn");
        String sign128 = fn.nextTemp("s128");
        String signPos = fn.nextTemp("spos");
        String expPos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String resBits = fn.nextTemp("resb");
        fn.emit(finBe + " = phi i128 [ " + subBe + ", %" + packSubLbl + " ], [ " + nBe + ", %" + packNormLbl + " ]");
        fn.emit(finFr + " = phi i128 [ " + subFr + ", %" + packSubLbl + " ], [ " + nFr + ", %" + packNormLbl + " ]");
        fn.emit(finSign + " = load i1, ptr " + signAddr);
        fn.emit(sign128 + " = zext i1 " + finSign + " to i128");
        fn.emit(signPos + " = shl i128 " + sign128 + ", " + totBits128);
        fn.emit(expPos + " = shl i128 " + finBe + ", " + fracBits128);
        fn.emit(se + " = or i128 " + signPos + ", " + expPos);
        fn.emit(resBits + " = or i128 " + se + ", " + finFr);
        fn.emitTerminator("ret i128 " + resBits);

        fn.startBlock(retInfLbl);
        String isgn = fn.nextTemp("isgn");
        String is128 = fn.nextTemp("is128");
        String ispos = fn.nextTemp("ispos");
        String iepos = fn.nextTemp("iepos");
        String ires = fn.nextTemp("ires");
        fn.emit(isgn + " = load i1, ptr " + signAddr);
        fn.emit(is128 + " = zext i1 " + isgn + " to i128");
        fn.emit(ispos + " = shl i128 " + is128 + ", " + totBits128);
        fn.emit(iepos + " = shl i128 " + infExp128 + ", " + fracBits128);
        fn.emit(ires + " = or i128 " + ispos + ", " + iepos);
        fn.emitTerminator("ret i128 " + ires);

        fn.startBlock(retZeroLbl);
        String zsgn = fn.nextTemp("zsgn");
        String zs128 = fn.nextTemp("zs128");
        String zres = fn.nextTemp("zres");
        fn.emit(zsgn + " = load i1, ptr " + signAddr);
        fn.emit(zs128 + " = zext i1 " + zsgn + " to i128");
        fn.emit(zres + " = shl i128 " + zs128 + ", " + totBits128);
        fn.emitTerminator("ret i128 " + zres);

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitNormalizeLimbs7Left(FunctionBuilder fn, String limbsArr, String e2Addr) {
        String wordCond = fn.nextLabel("nl.wc");
        String wordBody = fn.nextLabel("nl.wb");
        String bitChk = fn.nextLabel("nl.bc");
        String bitBody = fn.nextLabel("nl.bb");
        String doneLbl = fn.nextLabel("nl.done");
        fn.emitTerminator("br label %" + wordCond);

        fn.startBlock(wordCond);
        String p6 = fn.nextTemp("p6");
        String v6 = fn.nextTemp("v6");
        String isZ = fn.nextTemp("isz");
        fn.emit(p6 + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(v6 + " = load i64, ptr " + p6);
        fn.emit(isZ + " = icmp eq i64 " + v6 + ", 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + wordBody + ", label %" + bitChk);

        fn.startBlock(wordBody);
        for (int idx = 6; idx >= 1; idx--) {
            String sp = fn.nextTemp("sp");
            String dp = fn.nextTemp("dp");
            String sv = fn.nextTemp("sv");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        fn.emit("store i64 0, ptr " + limbsArr);
        String e0 = fn.nextTemp("e0");
        String e1 = fn.nextTemp("e1");
        fn.emit(e0 + " = load i32, ptr " + e2Addr);
        fn.emit(e1 + " = sub i32 " + e0 + ", 64");
        fn.emit("store i32 " + e1 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + wordCond);

        fn.startBlock(bitChk);
        String lz = fn.nextTemp("lz");
        String hasLz = fn.nextTemp("hlz");
        fn.emit(lz + " = call i64 @llvm.ctlz.i64(i64 " + v6 + ", i1 true)");
        fn.emit(hasLz + " = icmp ne i64 " + lz + ", 0");
        fn.emitTerminator("br i1 " + hasLz + ", label %" + bitBody + ", label %" + doneLbl);

        fn.startBlock(bitBody);
        String invLz = fn.nextTemp("ilz");
        fn.emit(invLz + " = sub i64 64, " + lz);
        for (int idx = 6; idx >= 1; idx--) {
            String cp = fn.nextTemp("cp");
            String pp = fn.nextTemp("pp");
            String cv = fn.nextTemp("cv");
            String pv = fn.nextTemp("pv");
            String sl = fn.nextTemp("sl");
            String sr = fn.nextTemp("sr");
            String cb = fn.nextTemp("cb");
            fn.emit(cp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(pp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(cv + " = load i64, ptr " + cp);
            fn.emit(pv + " = load i64, ptr " + pp);
            fn.emit(sl + " = shl i64 " + cv + ", " + lz);
            fn.emit(sr + " = lshr i64 " + pv + ", " + invLz);
            fn.emit(cb + " = or i64 " + sl + ", " + sr);
            fn.emit("store i64 " + cb + ", ptr " + cp);
        }
        String l0 = fn.nextTemp("l0");
        String l0s = fn.nextTemp("l0s");
        String be0 = fn.nextTemp("be0");
        String lz32 = fn.nextTemp("lz32");
        String be1 = fn.nextTemp("be1");
        fn.emit(l0 + " = load i64, ptr " + limbsArr);
        fn.emit(l0s + " = shl i64 " + l0 + ", " + lz);
        fn.emit("store i64 " + l0s + ", ptr " + limbsArr);
        fn.emit(be0 + " = load i32, ptr " + e2Addr);
        fn.emit(lz32 + " = trunc i64 " + lz + " to i32");
        fn.emit(be1 + " = sub i32 " + be0 + ", " + lz32);
        fn.emit("store i32 " + be1 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
    }

    // ==================== Dynamic & Static Dummy Runtime Helpers ====================

    private void emitDynamicDummyHelpers() {
        declareCalloc();
        declareMalloc();
        declareMemcpy();
        declareStrlen();
        StringGlobal nullTypeName = module.internString("null");

        // 1. __mar_dummy_new() -> ptr
        {
            FunctionBuilder fn = new FunctionBuilder("define internal ptr @" + DUMMY_NEW_FN + "()");
            String d = fn.nextTemp("d");
            fn.emit(d + " = call ptr @calloc(i64 1, i64 24)");
            fn.emitTerminator("ret ptr " + d);
            module.addFunction(fn);
        }

        // 2. __mar_dummy_set(ptr %d, string %name, %__mar_dyn_val %val) -> void
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal void @" + DUMMY_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String retLbl = fn.nextLabel("ds.ret");
            String bodyInit = fn.nextLabel("ds.init");
            String loopCond = fn.nextLabel("ds.cond");
            String loopBody = fn.nextLabel("ds.body");
            String hitLbl = fn.nextLabel("ds.hit");
            String stepLbl = fn.nextLabel("ds.step");
            String appendLbl = fn.nextLabel("ds.app");
            String growLbl = fn.nextLabel("ds.grow");
            String storeNewLbl = fn.nextLabel("ds.snew");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + retLbl + ", label %" + bodyInit);

            fn.startBlock(bodyInit);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String capP = fn.nextTemp("cp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(capP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 2");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(loopCond);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + loopBody + ", label %" + appendLbl);

            fn.startBlock(loopBody);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + vp);
            fn.emitTerminator("ret void");

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + loopCond);

            fn.startBlock(appendLbl);
            String cap = fn.nextTemp("cap");
            String needGrow = fn.nextTemp("ng");
            fn.emit(cap + " = load i64, ptr " + capP);
            fn.emit(needGrow + " = icmp uge i64 " + len + ", " + cap);
            fn.emitTerminator("br i1 " + needGrow + ", label %" + growLbl + ", label %" + storeNewLbl);

            fn.startBlock(growLbl);
            String isZeroCap = fn.nextTemp("izc");
            String dblCap = fn.nextTemp("dcap");
            String newCap = fn.nextTemp("ncap");
            String newBuf = fn.nextTemp("nbuf");
            String copyBytes = fn.nextTemp("cby");
            String hasOld = fn.nextTemp("hold");
            String doCopyLbl = fn.nextLabel("ds.cp");
            String doneGrowLbl = fn.nextLabel("ds.dg");
            fn.emit(isZeroCap + " = icmp eq i64 " + cap + ", 0");
            fn.emit(dblCap + " = mul i64 " + cap + ", 2");
            fn.emit(newCap + " = select i1 " + isZeroCap + ", i64 8, i64 " + dblCap);
            fn.emit(newBuf + " = call ptr @calloc(i64 " + newCap + ", i64 48)");
            fn.emit(hasOld + " = icmp ne i64 " + len + ", 0");
            fn.emitTerminator("br i1 " + hasOld + ", label %" + doCopyLbl + ", label %" + doneGrowLbl);

            fn.startBlock(doCopyLbl);
            fn.emit(copyBytes + " = mul i64 " + len + ", 48");
            fn.emit("call ptr @memcpy(ptr " + newBuf + ", ptr " + entP + ", i64 " + copyBytes + ")");
            fn.emitTerminator("br label %" + doneGrowLbl);

            fn.startBlock(doneGrowLbl);
            fn.emit("store ptr " + newBuf + ", ptr " + entPP);
            fn.emit("store i64 " + newCap + ", ptr " + capP);
            fn.emitTerminator("br label %" + storeNewLbl);

            fn.startBlock(storeNewLbl);
            String curEnts = fn.nextTemp("cents");
            String slot = fn.nextTemp("slot");
            String skp = fn.nextTemp("skp");
            String svp = fn.nextTemp("svp");
            String nlen = fn.nextTemp("nlen");
            fn.emit(curEnts + " = load ptr, ptr " + entPP);
            fn.emit(slot + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + curEnts + ", i64 " + len);
            fn.emit(skp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 0");
            fn.emit(svp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + slot + ", i32 0, i32 1");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, ptr " + skp);
            fn.emit("store " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val, ptr " + svp);
            fn.emit(nlen + " = add i64 " + len + ", 1");
            fn.emit("store i64 " + nlen + ", ptr " + lenP);
            fn.emitTerminator("ret void");

            fn.startBlock(retLbl);
            fn.emitTerminator("ret void");
            module.addFunction(fn);
        }

        // 3. __mar_dummy_has(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String falseLbl = fn.nextLabel("dh.false");
            String initLbl = fn.nextLabel("dh.init");
            String condLbl = fn.nextLabel("dh.cond");
            String bodyLbl = fn.nextLabel("dh.body");
            String trueLbl = fn.nextLabel("dh.true");
            String stepLbl = fn.nextLabel("dh.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + trueLbl + ", label %" + stepLbl);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(trueLbl);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(falseLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 4. __mar_dummy_set_if_absent
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_SET_IF_ABSENT_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE
                            + " %name, " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)"
            );
            String has = fn.nextTemp("has");
            String existsLbl = fn.nextLabel("dsa.ex");
            String setLbl = fn.nextLabel("dsa.set");
            fn.emit(has + " = call i1 @" + DUMMY_HAS_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + has + ", label %" + existsLbl + ", label %" + setLbl);
            fn.startBlock(existsLbl);
            fn.emitTerminator("ret i1 false");
            fn.startBlock(setLbl);
            fn.emit("call void @" + DUMMY_SET_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, "
                    + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %val)");
            fn.emitTerminator("ret i1 true");
            module.addFunction(fn);
        }

        // 5. __mar_dummy_get(ptr %d, string %name) -> %__mar_dyn_val
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isnull");
            String missLbl = fn.nextLabel("dg.miss");
            String initLbl = fn.nextLabel("dg.init");
            String condLbl = fn.nextLabel("dg.cond");
            String bodyLbl = fn.nextLabel("dg.body");
            String hitLbl = fn.nextLabel("dg.hit");
            String stepLbl = fn.nextLabel("dg.step");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + missLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            String val = fn.nextTemp("val");
            fn.emit(vp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 1");
            fn.emit(val + " = load " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + ", ptr " + vp);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            String m0 = fn.nextTemp("m0");
            String m1 = fn.nextTemp("m1");
            fn.emit(m0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " zeroinitializer, i32 0, 0");
            fn.emit(m1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + m0 + ", ptr " + nullTypeName.globalName() + ", 1");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + m1);
            module.addFunction(fn);
        }

        // 6. __mar_dummy_remove(ptr %d, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + DUMMY_REMOVE_FN + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String jAddr = fn.emitEntryAlloca("i64", "j");
            String isNull = fn.nextTemp("isnull");
            String falseLbl = fn.nextLabel("dr.false");
            String initLbl = fn.nextLabel("dr.init");
            String condLbl = fn.nextLabel("dr.cond");
            String bodyLbl = fn.nextLabel("dr.body");
            String hitLbl = fn.nextLabel("dr.hit");
            String shiftCond = fn.nextLabel("dr.sc");
            String shiftBody = fn.nextLabel("dr.sb");
            String doneRem = fn.nextLabel("dr.done");
            String stepLbl = fn.nextLabel("dr.step");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + falseLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String eq = fn.nextTemp("eq");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String lm1 = fn.nextTemp("lm1");
            fn.emit(lm1 + " = sub i64 " + len + ", 1");
            fn.emit("store i64 " + i + ", ptr " + jAddr);
            fn.emitTerminator("br label %" + shiftCond);

            fn.startBlock(shiftCond);
            String j = fn.nextTemp("j");
            String jLt = fn.nextTemp("jlt");
            fn.emit(j + " = load i64, ptr " + jAddr);
            fn.emit(jLt + " = icmp ult i64 " + j + ", " + lm1);
            fn.emitTerminator("br i1 " + jLt + ", label %" + shiftBody + ", label %" + doneRem);

            fn.startBlock(shiftBody);
            String jp1 = fn.nextTemp("jp1");
            String dstE = fn.nextTemp("de");
            String srcE = fn.nextTemp("se");
            String ev = fn.nextTemp("ev");
            fn.emit(jp1 + " = add i64 " + j + ", 1");
            fn.emit(dstE + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + j);
            fn.emit(srcE + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + jp1);
            fn.emit(ev + " = load " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + srcE);
            fn.emit("store " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + " " + ev + ", ptr " + dstE);
            fn.emit("store i64 " + jp1 + ", ptr " + jAddr);
            fn.emitTerminator("br label %" + shiftCond);

            fn.startBlock(doneRem);
            fn.emit("store i64 " + lm1 + ", ptr " + lenP);
            fn.emitTerminator("ret i1 true");

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(falseLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 7. __mar_dummy_type_of(ptr %d, string %name) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_TYPE_OF_FN
                            + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String val = fn.nextTemp("v");
            String tn = fn.nextTemp("tn");
            String isNull = fn.nextTemp("isn");
            String safeTn = fn.nextTemp("stn");
            String slen = fn.nextTemp("sl");
            fn.emit(val + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + DUMMY_GET_FN
                    + "(ptr %d, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + tn + ", null");
            fn.emit(safeTn + " = select i1 " + isNull + ", ptr " + nullTypeName.globalName() + ", ptr " + tn);
            fn.emit(slen + " = call i64 @strlen(ptr " + safeTn + ")");
            String packed = packSlice(fn, safeTn, slen, "ts");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
            module.addFunction(fn);
        }

        // 8. __mar_dummy_field_count(ptr %d) -> i64
        {
            FunctionBuilder fn = new FunctionBuilder("define internal i64 @" + DUMMY_FIELD_COUNT_FN + "(ptr %d)");
            String isNull = fn.nextTemp("isn");
            String nullLbl = fn.nextLabel("dfc.n");
            String okLbl = fn.nextLabel("dfc.ok");
            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + okLbl);
            fn.startBlock(nullLbl);
            fn.emitTerminator("ret i64 0");
            fn.startBlock(okLbl);
            String lp = fn.nextTemp("lp");
            String len = fn.nextTemp("len");
            fn.emit(lp + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(len + " = load i64, ptr " + lp);
            fn.emitTerminator("ret i64 " + len);
            module.addFunction(fn);
        }

        // 9. __mar_dummy_fields(ptr %d) -> string[]
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DUMMY_FIELDS_FN + "(ptr %d)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String isNull = fn.nextTemp("isn");
            String emptyLbl = fn.nextLabel("df.emp");
            String initLbl = fn.nextLabel("df.init");
            String allocLbl = fn.nextLabel("df.alloc");
            String condLbl = fn.nextLabel("df.cond");
            String bodyLbl = fn.nextLabel("df.body");
            String doneLbl = fn.nextLabel("df.done");

            fn.emit(isNull + " = icmp eq ptr %d, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + emptyLbl + ", label %" + initLbl);

            fn.startBlock(initLbl);
            String entPP = fn.nextTemp("epp");
            String lenP = fn.nextTemp("lp");
            String entP = fn.nextTemp("ep");
            String len = fn.nextTemp("len");
            String isZero = fn.nextTemp("iz");
            fn.emit(entPP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 0");
            fn.emit(lenP + " = getelementptr " + LlvmTypeMapper.DYN_DUMMY_LLVM_TYPE + ", ptr %d, i32 0, i32 1");
            fn.emit(entP + " = load ptr, ptr " + entPP);
            fn.emit(len + " = load i64, ptr " + lenP);
            fn.emit(isZero + " = icmp eq i64 " + len + ", 0");
            fn.emitTerminator("br i1 " + isZero + ", label %" + emptyLbl + ", label %" + allocLbl);

            fn.startBlock(allocLbl);
            String outBuf = fn.nextTemp("obuf");
            fn.emit(outBuf + " = call ptr @calloc(i64 " + len + ", i64 16)");
            fn.emit("store i64 0, ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + len);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String e = fn.nextTemp("e");
            String kp = fn.nextTemp("kp");
            String kv = fn.nextTemp("kv");
            String dst = fn.nextTemp("dst");
            String ni = fn.nextTemp("ni");
            fn.emit(e + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + entP + ", i64 " + i);
            fn.emit(kp + " = getelementptr " + LlvmTypeMapper.DYN_ENTRY_LLVM_TYPE + ", ptr " + e + ", i32 0, i32 0");
            fn.emit(kv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + kp);
            fn.emit(dst + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + outBuf + ", i64 " + i);
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + kv + ", ptr " + dst);
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            String packed = packSlice(fn, outBuf, len, "fs");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);

            fn.startBlock(emptyLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");
            module.addFunction(fn);
        }
    }

    private void emitStaticDummyHelpers() {
        declareStrlen();
        StringGlobal nullTypeName = module.internString("null");

        // 1. __mar_static_dummy_has(ptr %desc, string %name) -> i1
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal i1 @" + STATIC_DUMMY_HAS_FN + "(ptr %desc, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdh.c");
            String bodyLbl = fn.nextLabel("sdh.b");
            String hitLbl = fn.nextLabel("sdh.h");
            String stepLbl = fn.nextLabel("sdh.s");
            String missLbl = fn.nextLabel("sdh.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            fn.emitTerminator("ret i1 true");
            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);
            fn.startBlock(missLbl);
            fn.emitTerminator("ret i1 false");
            module.addFunction(fn);
        }

        // 2. __mar_static_dummy_type_of(ptr %desc, string %name) -> string
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STATIC_DUMMY_TYPE_OF_FN
                            + "(ptr %desc, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdt.c");
            String bodyLbl = fn.nextLabel("sdt.b");
            String hitLbl = fn.nextLabel("sdt.h");
            String stepLbl = fn.nextLabel("sdt.s");
            String missLbl = fn.nextLabel("sdt.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp");
            String tv = fn.nextTemp("tv");
            String slen = fn.nextTemp("sl");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(tv + " = load ptr, ptr " + tp);
            fn.emit(slen + " = call i64 @strlen(ptr " + tv + ")");
            String packed = packSlice(fn, tv, slen, "ts");
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            LlvmValue nul = buildConstantStringValue(nullTypeName, fn);
            fn.emitTerminator("ret " + nul.typed());
            module.addFunction(fn);
        }

        // 3. __mar_static_dummy_get(ptr %desc, ptr %obj, string %name) -> %__mar_dyn_val
        // Static field tag encoding (high bits carry bit width for ints/floats):
        //   101=i8, 102=i16, 103=i32, 104=i64, 105=i128 (signed -> dyn tag 1)
        //   201=u8, 202=u16, 203=u32, 204=u64, 205=u128 (unsigned -> dyn tag 2)
        //   301=half, 302=bhalf, 303=float, 304=double (float64 -> dyn tag 3), 305=fp128 (dyn tag 4)
        //   5=bool, 6=char, 7=string, 8=ptr, 9=fat16, 10=composite
        {
            FunctionBuilder fn = new FunctionBuilder(
                    "define internal " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + STATIC_DUMMY_GET_FN
                            + "(ptr %desc, ptr %obj, " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            String cntP = fn.nextTemp("cp");
            String arrP = fn.nextTemp("ap");
            String cnt = fn.nextTemp("cnt");
            String arr = fn.nextTemp("arr");
            fn.emit(cntP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 0");
            fn.emit(arrP + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + ", ptr %desc, i32 0, i32 1");
            fn.emit(cnt + " = load i64, ptr " + cntP);
            fn.emit(arr + " = load ptr, ptr " + arrP);
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("sdg.c");
            String bodyLbl = fn.nextLabel("sdg.b");
            String hitLbl = fn.nextLabel("sdg.h");
            String stepLbl = fn.nextLabel("sdg.s");
            String missLbl = fn.nextLabel("sdg.m");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("more");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(more + " = icmp ult i64 " + i + ", " + cnt);
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + missLbl);

            fn.startBlock(bodyLbl);
            String ep = fn.nextTemp("ep");
            String np = fn.nextTemp("np");
            String nv = fn.nextTemp("nv");
            String eq = fn.nextTemp("eq");
            fn.emit(ep + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + arr + ", i64 " + i);
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 0");
            fn.emit(nv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nv
                    + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String tp = fn.nextTemp("tp");
            String op = fn.nextTemp("op");
            String gp = fn.nextTemp("gp");
            String tn = fn.nextTemp("tn");
            String off = fn.nextTemp("off");
            String ftag = fn.nextTemp("ftag");
            String fptr = fn.nextTemp("fptr");
            fn.emit(tp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 1");
            fn.emit(op + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 2");
            fn.emit(gp + " = getelementptr " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + ", ptr " + ep + ", i32 0, i32 3");
            fn.emit(tn + " = load ptr, ptr " + tp);
            fn.emit(off + " = load i64, ptr " + op);
            fn.emit(ftag + " = load i32, ptr " + gp);
            fn.emit(fptr + " = getelementptr i8, ptr %obj, i64 " + off);

            String l101 = fn.nextLabel("t101"), l102 = fn.nextLabel("t102"), l103 = fn.nextLabel("t103"), l104 = fn.nextLabel("t104"), l105 = fn.nextLabel("t105");
            String l201 = fn.nextLabel("t201"), l202 = fn.nextLabel("t202"), l203 = fn.nextLabel("t203"), l204 = fn.nextLabel("t204"), l205 = fn.nextLabel("t205");
            String l301 = fn.nextLabel("t301"), l302 = fn.nextLabel("t302"), l303 = fn.nextLabel("t303"), l304 = fn.nextLabel("t304"), l305 = fn.nextLabel("t305");
            String l5 = fn.nextLabel("t5"), l6 = fn.nextLabel("t6"), l7 = fn.nextLabel("t7"), l8 = fn.nextLabel("t8"), l9 = fn.nextLabel("t9");
            fn.emitTerminator("switch i32 " + ftag + ", label %" + missLbl + " [ "
                    + "i32 101, label %" + l101 + " i32 102, label %" + l102 + " i32 103, label %" + l103 + " i32 104, label %" + l104 + " i32 105, label %" + l105
                    + " i32 201, label %" + l201 + " i32 202, label %" + l202 + " i32 203, label %" + l203 + " i32 204, label %" + l204 + " i32 205, label %" + l205
                    + " i32 301, label %" + l301 + " i32 302, label %" + l302 + " i32 303, label %" + l303 + " i32 304, label %" + l304 + " i32 305, label %" + l305
                    + " i32 5, label %" + l5 + " i32 6, label %" + l6 + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " i32 9, label %" + l9 + " ]");

            // Signed ints
            emitStaticFieldReadInt(fn, l101, fptr, "i8", true, tn);
            emitStaticFieldReadInt(fn, l102, fptr, "i16", true, tn);
            emitStaticFieldReadInt(fn, l103, fptr, "i32", true, tn);
            emitStaticFieldReadInt(fn, l104, fptr, "i64", true, tn);
            emitStaticFieldReadInt(fn, l105, fptr, "i128", true, tn);
            // Unsigned ints
            emitStaticFieldReadInt(fn, l201, fptr, "i8", false, tn);
            emitStaticFieldReadInt(fn, l202, fptr, "i16", false, tn);
            emitStaticFieldReadInt(fn, l203, fptr, "i32", false, tn);
            emitStaticFieldReadInt(fn, l204, fptr, "i64", false, tn);
            emitStaticFieldReadInt(fn, l205, fptr, "i128", false, tn);
            // Floats
            emitStaticFieldReadFloat(fn, l301, fptr, "half", tn);
            emitStaticFieldReadFloat(fn, l302, fptr, "bfloat", tn);
            emitStaticFieldReadFloat(fn, l303, fptr, "float", tn);
            emitStaticFieldReadFloat(fn, l304, fptr, "double", tn);
            emitStaticFieldReadFp128(fn, l305, fptr, tn);

            // Bool (5)
            fn.startBlock(l5);
            String bv = fn.nextTemp("bv"), bv64 = fn.nextTemp("bv64");
            fn.emit(bv + " = load i1, ptr " + fptr + ", align 1");
            fn.emit(bv64 + " = zext i1 " + bv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 5, tn, bv64, "0"));

            // Char (6)
            fn.startBlock(l6);
            String cv = fn.nextTemp("cv"), cv64 = fn.nextTemp("cv64");
            fn.emit(cv + " = load i32, ptr " + fptr + ", align 1");
            fn.emit(cv64 + " = zext i32 " + cv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 6, tn, cv64, "0"));

            // String (7)
            fn.startBlock(l7);
            String sv = fn.nextTemp("sv"), sp = fn.nextTemp("sp"), sl = fn.nextTemp("sl"), spi = fn.nextTemp("spi");
            fn.emit(sv + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + fptr + ", align 1");
            fn.emit(sp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 0");
            fn.emit(sl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sv + ", 1");
            fn.emit(spi + " = ptrtoint ptr " + sp + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 7, tn, spi, sl));

            // Ptr (8)
            fn.startBlock(l8);
            String pv = fn.nextTemp("pv"), pvi = fn.nextTemp("pvi");
            fn.emit(pv + " = load ptr, ptr " + fptr + ", align 1");
            fn.emit(pvi + " = ptrtoint ptr " + pv + " to i64");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 8, tn, pvi, "0"));

            // Fat16 (9)
            fn.startBlock(l9);
            String f0p = fptr, f1p = fn.nextTemp("f1p"), w0 = fn.nextTemp("w0"), w1 = fn.nextTemp("w1");
            fn.emit(w0 + " = load i64, ptr " + f0p + ", align 1");
            fn.emit(f1p + " = getelementptr i8, ptr " + fptr + ", i64 8");
            fn.emit(w1 + " = load i64, ptr " + f1p + ", align 1");
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 9, tn, w0, w1));

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(missLbl);
            fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 0, nullTypeName.globalName(), "0", "0"));
            module.addFunction(fn);
        }
    }

    private static String packDynVal(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi) {
        String d0 = fn.nextTemp("dv0");
        String d1 = fn.nextTemp("dv1");
        String d2 = fn.nextTemp("dv2");
        String d3 = fn.nextTemp("dv");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " undef, i32 " + tag + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d0 + ", ptr " + typeNamePtr + ", 1");
        fn.emit(d2 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d1 + ", i64 " + lo + ", 2");
        fn.emit(d3 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d2 + ", i64 " + hi + ", 3");
        return d3;
    }

    private static void emitStaticFieldReadInt(FunctionBuilder fn, String lbl, String fptr, String intTy, boolean signed, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        fn.emit(v + " = load " + intTy + ", ptr " + fptr + ", align 1");
        String v128 = v;
        if (!"i128".equals(intTy)) {
            v128 = fn.nextTemp("v128");
            fn.emit(v128 + " = " + (signed ? "sext " : "zext ") + intTy + " " + v + " to i128");
        }
        String lo = fn.nextTemp("lo");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        fn.emit(lo + " = trunc i128 " + v128 + " to i64");
        fn.emit(hi128 + " = lshr i128 " + v128 + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, signed ? 1 : 2, tn, lo, hi));
    }

    private static void emitStaticFieldReadFloat(FunctionBuilder fn, String lbl, String fptr, String flTy, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        fn.emit(v + " = load " + flTy + ", ptr " + fptr + ", align 1");
        String d = v;
        if (!"double".equals(flTy)) {
            d = fn.nextTemp("d");
            fn.emit(d + " = fpext " + flTy + " " + v + " to double");
        }
        String bits = fn.nextTemp("fb");
        fn.emit(bits + " = bitcast double " + d + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 3, tn, bits, "0"));
    }

    private static void emitStaticFieldReadFp128(FunctionBuilder fn, String lbl, String fptr, String tn) {
        fn.startBlock(lbl);
        String v = fn.nextTemp("v");
        String b = fn.nextTemp("b");
        String lo = fn.nextTemp("lo");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        fn.emit(v + " = load fp128, ptr " + fptr + ", align 1");
        fn.emit(b + " = bitcast fp128 " + v + " to i128");
        fn.emit(lo + " = trunc i128 " + b + " to i64");
        fn.emit(hi128 + " = lshr i128 " + b + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emitTerminator("ret " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + packDynVal(fn, 4, tn, lo, hi));
    }

    private void emitDynValToStrHelper() {
        StringGlobal nul = module.internString("null");
        StringGlobal tru = module.internString("true");
        StringGlobal fls = module.internString("false");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + DYN_VAL_TO_STR_FN
                        + "(" + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v)"
        );
        String tag = fn.nextTemp("tag");
        String lo = fn.nextTemp("lo");
        String hi = fn.nextTemp("hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " %v, 3");

        String l0 = fn.nextLabel("dvs.0"), l1 = fn.nextLabel("dvs.1"), l2 = fn.nextLabel("dvs.2");
        String l3 = fn.nextLabel("dvs.3"), l4 = fn.nextLabel("dvs.4"), l5 = fn.nextLabel("dvs.5");
        String l6 = fn.nextLabel("dvs.6"), l7 = fn.nextLabel("dvs.7"), l8 = fn.nextLabel("dvs.8");
        fn.emitTerminator("switch i32 " + tag + ", label %" + l0 + " [ "
                + "i32 1, label %" + l1 + " i32 2, label %" + l2 + " i32 3, label %" + l3
                + " i32 4, label %" + l4 + " i32 5, label %" + l5 + " i32 6, label %" + l6
                + " i32 7, label %" + l7 + " i32 8, label %" + l8 + " ]");

        fn.startBlock(l0);
        fn.emitTerminator("ret " + buildConstantStringValue(nul, fn).typed());

        fn.startBlock(l1);
        String sLo = fn.nextTemp("slo"), sHi = fn.nextTemp("shi"), sHiSh = fn.nextTemp("shis"), s128 = fn.nextTemp("s128"), sRes = fn.nextTemp("sres");
        fn.emit(sLo + " = zext i64 " + lo + " to i128");
        fn.emit(sHi + " = zext i64 " + hi + " to i128");
        fn.emit(sHiSh + " = shl i128 " + sHi + ", 64");
        fn.emit(s128 + " = or i128 " + sHiSh + ", " + sLo);
        fn.emit(sRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + I128_TO_STR_FN + "(i128 " + s128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + sRes);

        fn.startBlock(l2);
        String uLo = fn.nextTemp("ulo"), uHi = fn.nextTemp("uhi"), uHiSh = fn.nextTemp("uhis"), u128 = fn.nextTemp("u128"), uRes = fn.nextTemp("ures");
        fn.emit(uLo + " = zext i64 " + lo + " to i128");
        fn.emit(uHi + " = zext i64 " + hi + " to i128");
        fn.emit(uHiSh + " = shl i128 " + uHi + ", 64");
        fn.emit(u128 + " = or i128 " + uHiSh + ", " + uLo);
        fn.emit(uRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + U128_TO_STR_FN + "(i128 " + u128 + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + uRes);

        fn.startBlock(l3);
        String dv = fn.nextTemp("dv"), dRes = fn.nextTemp("dres");
        fn.emit(dv + " = bitcast i64 " + lo + " to double");
        fn.emit(dRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F64_TO_STR_FN + "(double " + dv + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + dRes);

        fn.startBlock(l4);
        String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv"), qRes = fn.nextTemp("qres");
        fn.emit(qLo + " = zext i64 " + lo + " to i128");
        fn.emit(qHi + " = zext i64 " + hi + " to i128");
        fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
        fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
        fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
        fn.emit(qRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F128_TO_STR_FN + "(fp128 " + qv + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + qRes);

        fn.startBlock(l5);
        String bCond = fn.nextTemp("bc"), bRes = fn.nextTemp("bres");
        LlvmValue tv = buildConstantStringValue(tru, fn);
        LlvmValue fv = buildConstantStringValue(fls, fn);
        fn.emit(bCond + " = icmp ne i64 " + lo + ", 0");
        fn.emit(bRes + " = select i1 " + bCond + ", " + tv.typed() + ", " + fv.typed());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + bRes);

        fn.startBlock(l6);
        String cp = fn.nextTemp("cp"), cRes = fn.nextTemp("cres");
        fn.emit(cp + " = trunc i64 " + lo + " to i32");
        fn.emit(cRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + CHAR_TO_STR_FN + "(i32 " + cp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cRes);

        fn.startBlock(l7);
        String sp = fn.nextTemp("sp");
        fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packSlice(fn, sp, hi, "ss"));

        fn.startBlock(l8);
        String pp = fn.nextTemp("pp"), pRes = fn.nextTemp("pres");
        fn.emit(pp + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(pRes + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + PTR_TO_STR_FN + "(ptr " + pp + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + pRes);
        module.addFunction(fn);
    }

    private void emitParseBoolHelper() {
        declareAbort();
        StringGlobal trueStr = module.internString("true");
        StringGlobal falseStr = module.internString("false");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i1 @" + PARSE_BOOL_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        LlvmValue tv = buildConstantStringValue(trueStr, fn);
        LlvmValue fv = buildConstantStringValue(falseStr, fn);
        String isT = fn.nextTemp("ist");
        String retTLbl = fn.nextLabel("pb.t");
        String chkFLbl = fn.nextLabel("pb.chkf");
        String retFLbl = fn.nextLabel("pb.f");
        String failLbl = fn.nextLabel("pb.fail");

        fn.emit(isT + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, " + tv.typed() + ")");
        fn.emitTerminator("br i1 " + isT + ", label %" + retTLbl + ", label %" + chkFLbl);

        fn.startBlock(retTLbl);
        fn.emitTerminator("ret i1 true");

        fn.startBlock(chkFLbl);
        String isF = fn.nextTemp("isf");
        fn.emit(isF + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, " + fv.typed() + ")");
        fn.emitTerminator("br i1 " + isF + ", label %" + retFLbl + ", label %" + failLbl);

        fn.startBlock(retFLbl);
        fn.emitTerminator("ret i1 false");

        fn.startBlock(failLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
        module.addFunction(fn);
    }

    private void emitSliceToStringHelper() {
        StringGlobal prefix = module.internString("slice[length: ");
        StringGlobal suffix = module.internString("]");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + SLICE_TO_STR_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s)"
        );
        String len = fn.nextTemp("len");
        String lenStr = fn.nextTemp("lstr");
        String part1 = fn.nextTemp("p1");
        String full = fn.nextTemp("full");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(lenStr + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + U64_TO_STR_FN + "(i64 " + len + ")");
        LlvmValue preVal = buildConstantStringValue(prefix, fn);
        LlvmValue sufVal = buildConstantStringValue(suffix, fn);
        fn.emit(part1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + preVal.typed() + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + lenStr + ")");
        fn.emit(full + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + STR_CONCAT_FN
                + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + part1 + ", " + sufVal.typed() + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + full);
        module.addFunction(fn);
    }
}