package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;

/**
 * Emits LLVM IR for enum global tables, ordinal lookup helpers, variant data initialization, synthesized enum built-ins, and variant dispatchers.
 */
final class LlvmEnumCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmEnumCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    void emitEnumDataInitialization(EnumDeclarationStatement enumDecl, FunctionBuilder fn) {
        CompositeSemanticType owner = cg.getCompositeOwner(enumDecl);
        CodegenContext evalCtx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, null, owner);

        if (!owner.instanceFields().isEmpty() && !owner.enumVariants().isEmpty()) {
            String dataGlobal = "@" + NameMangler.mangleEnumData(owner);
            String dataType = owner.enumDataLlvmTypeName();
            String backingLlvm = LlvmTypeMapper.map(owner.enumBackingType());

            for (EnumVariant variantAst : enumDecl.variants()) {
                CompositeSemanticType.EnumVariantInfo vInfo = owner.resolveEnumVariant(variantAst.name().lexeme()).orElseThrow();
                String elemPtr = fn.nextTemp("einit." + cg.sanitizeHint(vInfo.name()));
                String valSlot = fn.nextTemp("eval." + cg.sanitizeHint(vInfo.name()));
                fn.emit(elemPtr + " = getelementptr " + dataType + ", ptr " + dataGlobal + ", i64 " + vInfo.ordinal());
                fn.emit(valSlot + " = getelementptr " + dataType + ", ptr " + elemPtr + ", i32 0, i32 0");
                fn.emit("store " + backingLlvm + " " + vInfo.value() + ", ptr " + valSlot);

                if (owner.hasInstanceFieldInitializers()) {
                    cg.emitFieldInitializerCall(owner, elemPtr, fn);
                }
                Optional<FunctionSymbol> ctorOpt = model.getVariantConstructor(variantAst);
                if (ctorOpt.isPresent()) {
                    List<LlvmValue> args = cg.evalArgs(variantAst.arguments(), evalCtx);
                    cg.emitInstanceMethodCall(owner, ctorOpt.get(), elemPtr, args, null, fn);
                }
            }
        }

        for (EnumVariant variantAst : enumDecl.variants()) {
            for (Statement vm : variantAst.members()) {
                if (vm instanceof VariableDeclarationStatement fieldDecl) {
                    for (VariableDeclarator declarator : fieldDecl.declarators()) {
                        if (declarator.initializer() == null) {
                            continue;
                        }
                        FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                        cg.storeInitializedSlot(declarator.initializer(), field.type(), cg.staticFieldAddresses.get(field), evalCtx);
                    }
                }
            }
        }
    }

    void emitEnumMembers(EnumDeclarationStatement enumDecl) {
        CompositeSemanticType owner = cg.getCompositeOwner(enumDecl);
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        String linkage = ownerPrivate ? "internal " : "";
        List<CompositeSemanticType.EnumVariantInfo> variants = owner.enumVariants();
        String backingLlvm = LlvmTypeMapper.map(owner.enumBackingType());

        // 1. Emit static global tables: values, names, and per-variant data.
        emitEnumGlobalTables(owner, variants, backingLlvm, linkage);

        // 2. Emit ordinal lookup helper @__mar_enum_ord_<E>(<backing> %v) -> i32.
        emitEnumOrdHelper(owner, variants, backingLlvm, linkage);

        // 3. Emit field initializer if instance fields have default expressions.
        cg.emitCompositeFieldInitializer(owner, enumDecl.members());

        // 4. Emit constructors (with isEnumStorageThis = true so this.field writes to %enum_data.<E>).
        for (Statement member : enumDecl.members()) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                FunctionSymbol sym = (FunctionSymbol) model.getSymbol(ctor).orElseThrow();
                cg.emitCallableDefinition(
                        owner, sym, NameMangler.mangleFunction(sym, model),
                        ctor.parameters(), ctor.body(), true, true, false, null, true
                );
            }
        }

        // 5. Emit per-variant method override bodies.
        for (EnumVariant variantAst : enumDecl.variants()) {
            for (Statement vm : variantAst.members()) {
                if (vm instanceof FunctionDeclarationStatement method && method.body() != null) {
                    FunctionSymbol sym = cg.getFunctionSymbol(method);
                    CompositeSemanticType.EnumVariantInfo vInfo = model.getVariantMethodOwner(method).orElseThrow();
                    String mangled = NameMangler.mangleEnumVariantMethod(owner, vInfo, sym);
                    cg.emitCallableDefinition(
                            owner, sym, mangled, method.parameters(), method.body(), true, true, false, null, false
                    );
                }
            }
        }

        // 6. Emit synthesized built-in enum methods (name, ordinal, value, compareTo, equals, hashCode, toString, values, valueOf).
        emitEnumSynthesizedBuiltIns(owner, variants, backingLlvm, ownerPrivate);

        // 7. Emit user methods and properties declared in enum body (direct or via variant switch dispatcher).
        Set<String> emittedDispatchers = new HashSet<>();
        for (Statement member : enumDecl.members()) {
            if (member instanceof PropertyDeclarationStatement propDecl) {
                cg.emitPropertyAccessors(owner, propDecl);
            } else if (member instanceof FunctionDeclarationStatement method) {
                FunctionSymbol sym = cg.getFunctionSymbol(method);
                boolean isStatic = model.isStaticMethod(sym);
                boolean isPrivate = (sym.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous()) || ownerPrivate;
                String publicMangled = NameMangler.mangleMemberFunction(owner, sym, false, isStatic);

                if (isStatic || isPrivate || !owner.hasVariantOverrideFor(sym)) {
                    if (method.body() != null) {
                        cg.emitCallableDefinition(
                                owner, sym, publicMangled, method.parameters(), method.body(),
                                !isStatic, isPrivate, false, null, false
                        );
                    } else if (!isStatic) {
                        emittedDispatchers.add(publicMangled);
                        emitEnumMethodDispatcher(owner, sym, publicMangled, null, ownerPrivate);
                    }
                } else {
                    String defaultName = NameMangler.mangleEnumDefaultMethod(owner, sym);
                    if (method.body() != null) {
                        cg.emitCallableDefinition(
                                owner, sym, defaultName, method.parameters(), method.body(),
                                true, true, false, null, false
                        );
                    }
                    emittedDispatchers.add(publicMangled);
                    emitEnumMethodDispatcher(
                            owner, sym, publicMangled, method.body() != null ? "@" + defaultName : null, ownerPrivate
                    );
                }
            }
        }

        // 8. Emit dispatchers for interface methods overridden directly in enum variants (not declared in enum body).
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol req : OoLayoutBuilder.computeInterfaceSlots(iface)) {
                if (owner.declaresOwnNonPrivateInstanceMethod(req) || !owner.hasVariantOverrideFor(req)) {
                    continue;
                }
                String dispatchName = NameMangler.mangleMemberFunction(owner, req, false, false);
                if (!emittedDispatchers.add(dispatchName)) {
                    continue;
                }
                Optional<CompositeSemanticType.InterfaceMethodCandidate> defaultImpl =
                        owner.findMaximallySpecificInterfaceMethods(req).stream()
                                .filter(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT))
                                .findFirst();
                String defaultTarget = null;
                if (defaultImpl.isPresent()) {
                    var best = defaultImpl.get();
                    defaultTarget = "@" + cg.ooMeta.emitInterfaceDefaultBridge(
                            owner, best.declaringInterface(), best.method(), req.signature().returnType()
                    );
                }
                emitEnumMethodDispatcher(owner, req, dispatchName, defaultTarget, ownerPrivate);
            }
        }
    }

    private void emitEnumGlobalTables(
            CompositeSemanticType owner,
            List<CompositeSemanticType.EnumVariantInfo> variants,
            String backingLlvm,
            String linkage
    ) {
        int count = variants.size();
        String valuesGlobal = "@" + NameMangler.mangleEnumValues(owner);
        String namesGlobal = "@" + NameMangler.mangleEnumNames(owner);

        if (count == 0) {
            module.addGlobalDefinition(valuesGlobal + " = " + linkage + "constant [1 x " + backingLlvm + "] zeroinitializer");
            module.addGlobalDefinition(namesGlobal + " = " + linkage + "constant [1 x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "] zeroinitializer");
            if (!owner.instanceFields().isEmpty()) {
                String dataGlobal = "@" + NameMangler.mangleEnumData(owner);
                module.addGlobalDefinition(dataGlobal + " = " + linkage + "global [1 x " + owner.enumDataLlvmTypeName() + "] zeroinitializer");
            }
            return;
        }

        StringBuilder valsSb = new StringBuilder();
        StringBuilder namesSb = new StringBuilder();

        for (int i = 0; i < count; i++) {
            CompositeSemanticType.EnumVariantInfo v = variants.get(i);
            if (i > 0) {
                valsSb.append(", ");
                namesSb.append(", ");
            }
            valsSb.append(backingLlvm).append(' ').append(v.value());

            StringGlobal nameStr = module.internString(v.name());
            namesSb.append(LlvmTypeMapper.SLICE_LLVM_TYPE)
                    .append(" { ptr ").append(nameStr.globalName())
                    .append(", i64 ").append(nameStr.utf8ByteLength()).append(" }");
        }

        module.addGlobalDefinition(valuesGlobal + " = " + linkage + "constant [" + count + " x " + backingLlvm + "] [ " + valsSb + " ]");
        module.addGlobalDefinition(namesGlobal + " = " + linkage + "constant [" + count + " x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "] [ " + namesSb + " ]");

        if (!owner.instanceFields().isEmpty()) {
            String dataGlobal = "@" + NameMangler.mangleEnumData(owner);
            module.addGlobalDefinition(dataGlobal + " = " + linkage + "global [" + count + " x " + owner.enumDataLlvmTypeName() + "] zeroinitializer");
        }
    }

    private void emitEnumOrdHelper(
            CompositeSemanticType owner,
            List<CompositeSemanticType.EnumVariantInfo> variants,
            String backingLlvm,
            String linkage
    ) {
        String fnName = NameMangler.mangleEnumOrdHelper(owner);
        FunctionBuilder fn = new FunctionBuilder("define " + linkage + "i32 @" + fnName + "(" + backingLlvm + " %val)");

        if (variants.isEmpty()) {
            runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Invalid enum value", fn);
            module.addFunction(fn);
            return;
        }

        if (owner.areEnumValuesSequential()) {
            int bits = LlvmTypeMapper.intBitWidth(owner.enumBackingType());
            if (bits == 32) {
                fn.emitTerminator("ret i32 %val");
            } else if (bits < 32) {
                String res = fn.nextTemp("ord");
                fn.emit(res + " = zext " + backingLlvm + " %val to i32");
                fn.emitTerminator("ret i32 " + res);
            } else {
                String res = fn.nextTemp("ord");
                fn.emit(res + " = trunc " + backingLlvm + " %val to i32");
                fn.emitTerminator("ret i32 " + res);
            }
            module.addFunction(fn);
            return;
        }

        String trapLbl = fn.nextLabel("ord.trap");
        List<String> labels = new ArrayList<>(variants.size());
        StringBuilder sw = new StringBuilder("switch ").append(backingLlvm)
                .append(" %val, label %").append(trapLbl).append(" [ ");
        for (int i = 0; i < variants.size(); i++) {
            String lbl = fn.nextLabel("ord." + i);
            labels.add(lbl);
            sw.append(backingLlvm).append(' ').append(variants.get(i).value())
                    .append(", label %").append(lbl).append(' ');
        }
        sw.append(']');
        fn.emitTerminator(sw.toString());

        for (int i = 0; i < variants.size(); i++) {
            fn.startBlock(labels.get(i));
            fn.emitTerminator("ret i32 " + i);
        }

        fn.startBlock(trapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Invalid enum value", fn);
        module.addFunction(fn);
    }

    private void emitEnumSynthesizedBuiltIns(
            CompositeSemanticType owner,
            List<CompositeSemanticType.EnumVariantInfo> variants,
            String backingLlvm,
            boolean ownerPrivate
    ) {
        String linkage = ownerPrivate ? "internal " : "";
        String ordHelper = "@" + NameMangler.mangleEnumOrdHelper(owner);
        String namesGlobal = "@" + NameMangler.mangleEnumNames(owner);
        String valuesGlobal = "@" + NameMangler.mangleEnumValues(owner);

        // name()
        owner.synthesizedEnumName().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + mangled + "(ptr %this)"
            );
            String val = fn.nextTemp("v");
            String ord32 = fn.nextTemp("ord");
            String ord64 = fn.nextTemp("ord64");
            String ptr = fn.nextTemp("np");
            String res = fn.nextTemp("name");
            fn.emit(val + " = load " + backingLlvm + ", ptr %this");
            fn.emit(ord32 + " = call i32 " + ordHelper + "(" + backingLlvm + " " + val + ")");
            fn.emit(ord64 + " = zext i32 " + ord32 + " to i64");
            fn.emit(ptr + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + namesGlobal + ", i64 " + ord64);
            fn.emit(res + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + ptr);
            fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
            module.addFunction(fn);
        });

        // ordinal()
        owner.synthesizedEnumOrdinal().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder("define " + linkage + "i32 @" + mangled + "(ptr %this)");
            String val = fn.nextTemp("v");
            String ord = fn.nextTemp("ord");
            fn.emit(val + " = load " + backingLlvm + ", ptr %this");
            fn.emit(ord + " = call i32 " + ordHelper + "(" + backingLlvm + " " + val + ")");
            fn.emitTerminator("ret i32 " + ord);
            module.addFunction(fn);
        });

        // value()
        owner.synthesizedEnumValue().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder("define " + linkage + backingLlvm + " @" + mangled + "(ptr %this)");
            String val = fn.nextTemp("v");
            fn.emit(val + " = load " + backingLlvm + ", ptr %this");
            fn.emitTerminator("ret " + backingLlvm + " " + val);
            module.addFunction(fn);
        });

        // compareTo(E other)
        owner.synthesizedEnumCompareTo().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + "i32 @" + mangled + "(ptr %this, " + backingLlvm + " %other)"
            );
            String lv = fn.nextTemp("lv");
            String lo = fn.nextTemp("lo");
            String ro = fn.nextTemp("ro");
            String diff = fn.nextTemp("diff");
            fn.emit(lv + " = load " + backingLlvm + ", ptr %this");
            fn.emit(lo + " = call i32 " + ordHelper + "(" + backingLlvm + " " + lv + ")");
            fn.emit(ro + " = call i32 " + ordHelper + "(" + backingLlvm + " %other)");
            fn.emit(diff + " = sub i32 " + lo + ", " + ro);
            fn.emitTerminator("ret i32 " + diff);
            module.addFunction(fn);
        });

        // equals(E other)
        owner.synthesizedEquals().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + "i1 @" + mangled + "(ptr %this, " + backingLlvm + " %other)"
            );
            String lv = fn.nextTemp("lv");
            String eq = fn.nextTemp("eq");
            fn.emit(lv + " = load " + backingLlvm + ", ptr %this");
            fn.emit(eq + " = icmp eq " + backingLlvm + " " + lv + ", %other");
            fn.emitTerminator("ret i1 " + eq);
            module.addFunction(fn);
        });

        // hashCode()
        owner.synthesizedHashCode().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            FunctionBuilder fn = new FunctionBuilder("define " + linkage + "i64 @" + mangled + "(ptr %this)");
            String lv = fn.nextTemp("lv");
            fn.emit(lv + " = load " + backingLlvm + ", ptr %this");
            LlvmValue h = cg.builtInGen.emitHashCode(new LlvmValue(backingLlvm, lv, owner.enumBackingType()), fn);
            fn.emitTerminator("ret i64 " + h.operand());
            module.addFunction(fn);
        });

        // toString() (synthesized only when user did not declare toString() in enum body)
        owner.synthesizedToString().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, false);
            String nameFn = "@" + NameMangler.mangleMemberFunction(owner, owner.synthesizedEnumName().orElseThrow(), false, false);
            if (!owner.hasVariantOverrideFor(sym)) {
                FunctionBuilder fn = new FunctionBuilder(
                        "define " + linkage + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + mangled + "(ptr %this)"
                );
                String res = fn.nextTemp("ts");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nameFn + "(ptr %this)");
                fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + res);
                module.addFunction(fn);
            } else {
                emitEnumMethodDispatcher(owner, sym, mangled, nameFn, ownerPrivate);
            }
        });

        // static values()
        owner.synthesizedEnumValues().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, true);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + mangled + "()"
            );
            if (variants.isEmpty()) {
                fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " zeroinitializer");
            } else {
                String packed = LlvmRuntimeEmitter.packSlice(fn, valuesGlobal, Integer.toString(variants.size()), "vals");
                fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
            }
            module.addFunction(fn);
        });

        // static valueOf(string name)
        owner.synthesizedEnumValueOf().ifPresent(sym -> {
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, true);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + backingLlvm + " @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            if (variants.isEmpty()) {
                runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "No enum constant matching name", fn);
                module.addFunction(fn);
                return;
            }
            runtime.requireStrEq();
            String idxAddr = fn.emitEntryAlloca("i64", "idx");
            fn.emit("store i64 0, ptr " + idxAddr);

            String condLbl = fn.nextLabel("vo.cond");
            String bodyLbl = fn.nextLabel("vo.body");
            String hitLbl = fn.nextLabel("vo.hit");
            String stepLbl = fn.nextLabel("vo.step");
            String failLbl = fn.nextLabel("vo.fail");

            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String cmp = fn.nextTemp("cmp");
            fn.emit(i + " = load i64, ptr " + idxAddr);
            fn.emit(cmp + " = icmp ult i64 " + i + ", " + variants.size());
            fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + failLbl);

            fn.startBlock(bodyLbl);
            String np = fn.nextTemp("np");
            String cand = fn.nextTemp("cand");
            String eq = fn.nextTemp("eq");
            fn.emit(np + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + namesGlobal + ", i64 " + i);
            fn.emit(cand + " = load " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + np);
            fn.emit(eq + " = call i1 @" + LlvmRuntimeEmitter.STR_EQ_FN + "("
                    + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name, "
                    + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + cand + ")");
            fn.emitTerminator("br i1 " + eq + ", label %" + hitLbl + ", label %" + stepLbl);

            fn.startBlock(hitLbl);
            String vp = fn.nextTemp("vp");
            String res = fn.nextTemp("res");
            fn.emit(vp + " = getelementptr " + backingLlvm + ", ptr " + valuesGlobal + ", i64 " + i);
            fn.emit(res + " = load " + backingLlvm + ", ptr " + vp);
            fn.emitTerminator("ret " + backingLlvm + " " + res);

            fn.startBlock(stepLbl);
            String nextI = fn.nextTemp("ni");
            fn.emit(nextI + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(failLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "No enum constant matching name", fn);
            module.addFunction(fn);
        });
    }

    private void emitEnumMethodDispatcher(
            CompositeSemanticType owner,
            FunctionSymbol baseMethod,
            String dispatchMangled,
            String defaultTargetFn,
            boolean internalLinkage
    ) {
        FunctionSemanticType sig = baseMethod.signature();
        SemanticType retType = sig.returnType();
        String retLlvm = LlvmTypeMapper.map(retType);
        String linkage = internalLinkage ? "internal " : "";
        String backingLlvm = LlvmTypeMapper.map(owner.enumBackingType());

        StringBuilder headerParams = new StringBuilder("ptr %this");
        StringBuilder forwardArgs = new StringBuilder("ptr %this");
        List<String> paramLlvmTypes = cg.ooMeta.llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            forwardArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define " + linkage + retLlvm + " @" + dispatchMangled + "(" + headerParams + ")"
        );
        String val = fn.nextTemp("ev");
        fn.emit(val + " = load " + backingLlvm + ", ptr %this");

        record VariantTarget(CompositeSemanticType.EnumVariantInfo variant, FunctionSymbol overrideSym, String label) {
        }
        List<VariantTarget> targets = new ArrayList<>();
        for (CompositeSemanticType.EnumVariantInfo v : owner.enumVariants()) {
            Optional<FunctionSymbol> ovOpt = v.findMethodOverride(baseMethod);
            if (ovOpt.isPresent()) {
                targets.add(new VariantTarget(v, ovOpt.get(), fn.nextLabel("ev." + cg.sanitizeHint(v.name()))));
            }
        }

        String defLbl = fn.nextLabel("ev.default");
        StringBuilder sw = new StringBuilder("switch ").append(backingLlvm)
                .append(" ").append(val).append(", label %").append(defLbl).append(" [ ");
        for (VariantTarget t : targets) {
            sw.append(backingLlvm).append(' ').append(t.variant().value())
                    .append(", label %").append(t.label()).append(' ');
        }
        sw.append(']');
        fn.emitTerminator(sw.toString());

        for (VariantTarget t : targets) {
            fn.startBlock(t.label());
            String ovMangled = NameMangler.mangleEnumVariantMethod(owner, t.variant(), t.overrideSym());
            SemanticType ovRet = t.overrideSym().signature().returnType();
            String ovRetLlvm = LlvmTypeMapper.map(ovRet);
            if (retType.isVoid()) {
                fn.emit("call void @" + ovMangled + "(" + forwardArgs + ")");
                fn.emitTerminator("ret void");
            } else {
                String raw = fn.nextTemp("ov");
                fn.emit(raw + " = call " + ovRetLlvm + " @" + ovMangled + "(" + forwardArgs + ")");
                LlvmValue conv = cg.opGen.convertValue(new LlvmValue(ovRetLlvm, raw, ovRet), retType, fn);
                fn.emitTerminator("ret " + conv.typed());
            }
        }

        fn.startBlock(defLbl);
        if (defaultTargetFn != null) {
            if (retType.isVoid()) {
                fn.emit("call void " + defaultTargetFn + "(" + forwardArgs + ")");
                fn.emitTerminator("ret void");
            } else {
                String res = fn.nextTemp("def");
                fn.emit(res + " = call " + retLlvm + " " + defaultTargetFn + "(" + forwardArgs + ")");
                fn.emitTerminator("ret " + retLlvm + " " + res);
            }
        } else {
            runtime.emitThrowBuiltin(BuiltinTypes.UNSUPPORTED_OPERATION_EXCEPTION, "Unimplemented enum method", fn);
        }
        module.addFunction(fn);
    }

    private String emitCallEnumOrdHelper(CompositeSemanticType enumType, String backingOperand, FunctionBuilder fn) {
        ensureEnumOrdHelperDeclared(enumType);
        String backingLlvm = LlvmTypeMapper.map(enumType.enumBackingType());
        String ord = fn.nextTemp("eord");
        fn.emit(ord + " = call i32 @" + NameMangler.mangleEnumOrdHelper(enumType)
                + "(" + backingLlvm + " " + backingOperand + ")");
        return ord;
    }

    String emitEnumDataEntryPtr(CompositeSemanticType enumType, String backingOperand, FunctionBuilder fn) {
        String ord32 = emitCallEnumOrdHelper(enumType, backingOperand, fn);
        String ord64 = fn.nextTemp("eord64");
        fn.emit(ord64 + " = zext i32 " + ord32 + " to i64");
        if (enumType.instanceFields().isEmpty()) {
            ensureEnumValuesDeclared(enumType);
            String backingLlvm = LlvmTypeMapper.map(enumType.enumBackingType());
            String valPtr = fn.nextTemp("evalp");
            fn.emit(valPtr + " = getelementptr " + backingLlvm
                    + ", ptr @" + NameMangler.mangleEnumValues(enumType) + ", i64 " + ord64);
            return valPtr;
        }
        ensureEnumDataDeclared(enumType);
        String entryPtr = fn.nextTemp("edata");
        fn.emit(entryPtr + " = getelementptr " + enumType.enumDataLlvmTypeName()
                + ", ptr @" + NameMangler.mangleEnumData(enumType) + ", i64 " + ord64);
        return entryPtr;
    }

    private void ensureEnumValuesDeclared(CompositeSemanticType enumType) {
        if (enumType.ownerModule().equals(model.moduleId())) {
            return;
        }
        String name = "@" + NameMangler.mangleEnumValues(enumType);
        int count = Math.max(1, enumType.enumVariants().size());
        String backingLlvm = LlvmTypeMapper.map(enumType.enumBackingType());
        module.declareExtern(name, name + " = external constant [" + count + " x " + backingLlvm + "]");
    }

    LlvmValue emitEnumFieldLoad(
            CompositeSemanticType enumType,
            LlvmValue enumVal,
            FieldSymbol field,
            FunctionBuilder fn
    ) {
        String dataPtr = emitEnumDataEntryPtr(enumType, enumVal.operand(), fn);
        String fieldPtr = cg.emitFieldPtr(dataPtr, enumType, field, fn);
        return cg.loadSlot(fieldPtr, field.type(), field.name(), fn);
    }

    private void ensureEnumOrdHelperDeclared(CompositeSemanticType enumType) {
        if (enumType.ownerModule().equals(model.moduleId())) {
            return;
        }
        String fnName = NameMangler.mangleEnumOrdHelper(enumType);
        String backingLlvm = LlvmTypeMapper.map(enumType.enumBackingType());
        module.declareExtern(fnName, "declare i32 @" + fnName + "(" + backingLlvm + ")");
    }

    private void ensureEnumDataDeclared(CompositeSemanticType enumType) {
        if (enumType.ownerModule().equals(model.moduleId())) {
            return;
        }
        String name = "@" + NameMangler.mangleEnumData(enumType);
        int count = Math.max(1, enumType.enumVariants().size());
        String qual = enumType.instanceFields().isEmpty() ? "constant" : "global";
        module.declareExtern(name, name + " = external " + qual + " [" + count + " x " + enumType.enumDataLlvmTypeName() + "]");
    }
}