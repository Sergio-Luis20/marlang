package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.BuiltinTypes;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits LLVM IR runtime helpers for OO subtype/interface dispatch and dynamic {@code has} attribute lookup.
 */
final class LlvmOoRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmOoRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
    }

    void emitOoIsSubtypeHelper() {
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


    void emitOoCheckTypeInfoHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + OO_CHECK_TYPEINFO_FN + "(ptr %actual, ptr %target)"
        );
        String ok = fn.nextTemp("ok");
        String okLbl = fn.nextLabel("cast.ok");
        String failLbl = fn.nextLabel("cast.fail");
        fn.emit(ok + " = call i1 @" + OO_IS_SUBTYPE_FN + "(ptr %actual, ptr %target)");
        fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + failLbl);

        fn.startBlock(failLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Invalid cast", fn);

        fn.startBlock(okLbl);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }


    void emitOoCheckClassCastHelper() {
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


    void emitOoFindItableHelper() {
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


    void emitOoLookupItableHelper() {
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
        runtime.emitThrowBuiltin(BuiltinTypes.CAST_EXCEPTION, "Object does not implement target interface", fn);

        fn.startBlock(okLbl);
        fn.emitTerminator("ret ptr " + found);
        module.addFunction(fn);
    }


    void emitOoIsClassHelper() {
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


    void emitOoIsIfaceInstanceHelper() {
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


    void emitOoTryObjToIfaceHelper() {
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


    void emitOoTryIfaceToIfaceHelper() {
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


    void emitOoDynToIfaceHelper() {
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


    void emitOoIfaceCastHelper() {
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


    void emitCstrEqHelper() {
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


    void emitDirVisibleHelper() {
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
    void emitHasEntryVisibleHelper() {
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
    void emitHasLookupHelper() {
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

}