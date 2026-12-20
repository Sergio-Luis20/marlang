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
    static final String PTR_TO_STR_FN = "__mar_ptr_to_string";
    static final String SLICE_TO_STR_FN = "__mar_slice_to_string";
    static final String BYTES_HASH_FN = "__mar_bytes_hash";
    static final String LEN_TO_INT_FN = "__mar_len_to_i32";
    static final String LEN_TO_UINT_FN = "__mar_len_to_u32";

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
    private boolean needPtrToStr = false;
    private boolean needSliceToStr = false;
    private boolean needBytesHash = false;
    private boolean needLenToInt = false;
    private boolean needLenToUint = false;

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
    void requirePtrToStr() { needPtrToStr = true; }
    void requireSliceToStr() { needSliceToStr = true; }
    void requireBytesHash() { needBytesHash = true; }
    void requireLenToInt() { needLenToInt = true; }
    void requireLenToUint() { needLenToUint = true; }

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
        if (needPtrToStr) emitPtrToStringHelper();
        if (needBytesHash) emitBytesHashHelper();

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