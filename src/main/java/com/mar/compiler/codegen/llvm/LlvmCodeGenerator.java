package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Supplier;

public final class LlvmCodeGenerator implements ASTVisitor<LlvmValue, LlvmCodeGenerator.CodegenContext> {

    private static final String GLOBAL_INIT_FN = "__mar_init_globals";

    public static final class CodegenContext {
        private final FunctionBuilder fn;
        private final Map<VariableSymbol, String> localAddresses;
        private final Deque<JumpTarget> breakTargets = new ArrayDeque<>();
        private final Deque<JumpTarget> continueTargets = new ArrayDeque<>();
        private final Map<String, JumpTarget> labeledBreakTargets = new HashMap<>();
        private final Map<String, JumpTarget> labeledContinueTargets = new HashMap<>();
        private final Deque<YieldTarget> yieldTargets = new ArrayDeque<>();
        private final SemanticType returnType;
        private final String thisPtr;
        private final CompositeSemanticType currentType;
        private final boolean isEnumStorageThis;
        private String pendingLabel;

        public record JumpTarget(String label) {
        }

        public record YieldTarget(String slotPtr, SemanticType targetType, String mergeLabel) {
        }

        public CodegenContext(FunctionBuilder fn, Map<VariableSymbol, String> localAddresses, SemanticType returnType) {
            this(fn, localAddresses, returnType, null, null);
        }

        public CodegenContext(
                FunctionBuilder fn,
                Map<VariableSymbol, String> localAddresses,
                SemanticType returnType,
                String thisPtr,
                CompositeSemanticType currentType
        ) {
            this(fn, localAddresses, returnType, thisPtr, currentType, false);
        }

        public CodegenContext(
                FunctionBuilder fn,
                Map<VariableSymbol, String> localAddresses,
                SemanticType returnType,
                String thisPtr,
                CompositeSemanticType currentType,
                boolean isEnumStorageThis
        ) {
            this.fn = fn;
            this.localAddresses = localAddresses;
            this.returnType = returnType;
            this.thisPtr = thisPtr;
            this.currentType = currentType;
            this.isEnumStorageThis = isEnumStorageThis;
        }

        public FunctionBuilder fn() {
            return fn;
        }

        public String consumePendingLabel() {
            String label = pendingLabel;
            pendingLabel = null;
            return label;
        }

        public void setPendingLabel(String label) {
            this.pendingLabel = label;
        }
    }

    private final SemanticModel model;
    private final IrModuleBuilder module = new IrModuleBuilder();
    private final LlvmRuntimeEmitter runtime = new LlvmRuntimeEmitter(module);
    private static final boolean USE_COMDAT = !System.getProperty("os.name", "")
            .toLowerCase(Locale.ROOT).contains("mac");

    private final Map<VariableSymbol, String> globalAddresses = new IdentityHashMap<>();
    private final Map<FieldSymbol, String> staticFieldAddresses = new IdentityHashMap<>();
    private final Set<String> emittedThunks = new HashSet<>();
    private final Set<String> emittedComdats = new HashSet<>();
    private final Set<CompositeSemanticType> locallyEmittedSpecializedTypes =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<FunctionSymbol> locallyEmittedSpecializedFunctions =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private boolean hasGlobalInitializer = false;

    private boolean isDefinedInThisModule(CompositeSemanticType type) {
        return type.ownerModule().equals(model.moduleId())
                || locallyEmittedSpecializedTypes.contains(type);
    }

    private boolean isLinkonceType(CompositeSemanticType owner) {
        return owner != null
                && owner.isGenericSpecialization()
                && !owner.modifiers().contains(TokenType.KW_PRIVATE);
    }

    private String registerComdat(String symbolNameWithoutAt) {
        if (!USE_COMDAT) {
            return "";
        }
        if (emittedComdats.add(symbolNameWithoutAt)) {
            module.addGlobalDefinition("$" + symbolNameWithoutAt + " = comdat any");
        }
        return " comdat";
    }

    private void addGlobalDef(String symbolNameWithoutAt, boolean linkonce, boolean isPrivate, String kindAndInit) {
        if (linkonce) {
            String comdat = registerComdat(symbolNameWithoutAt);
            String comdatClause = comdat.isEmpty() ? "" : "," + comdat;
            module.addGlobalDefinition("@" + symbolNameWithoutAt + " = linkonce_odr " + kindAndInit + comdatClause);
        } else {
            String linkage = isPrivate ? "internal " : "";
            module.addGlobalDefinition("@" + symbolNameWithoutAt + " = " + linkage + kindAndInit);
        }
    }

    private String buildFunctionHeader(
            String retType,
            String mangled,
            String paramHeader,
            boolean internalLinkage,
            boolean linkonceOdr,
            boolean inlineHint
    ) {
        String linkage = linkonceOdr ? "linkonce_odr " : (internalLinkage ? "internal " : "");
        String inlineAttr = inlineHint ? " inlinehint" : "";
        String comdat = linkonceOdr ? registerComdat(mangled) : "";
        return "define " + linkage + retType + " @" + mangled + "(" + paramHeader + ")" + inlineAttr + comdat;
    }

    public LlvmCodeGenerator(SemanticModel model) {
        this.model = Objects.requireNonNull(model, "model cannot be null");
    }

    public String generate(List<Statement> topLevelDeclarations) {
        if (model.hasErrors()) {
            throw new IllegalStateException("Cannot generate LLVM IR when semantic analysis reported errors.");
        }

        module.addComment("Generated by the Mar compiler (LLVM IR, opaque pointers)");

        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            locallyEmittedSpecializedTypes.add(spec.concreteType());
        }
        for (GenericSpecialization.FunctionSpecialization spec : model.functionSpecializations()) {
            locallyEmittedSpecializedFunctions.add(spec.concreteSymbol());
        }

        Set<String> emittedTypeNames = new HashSet<>();
        for (CompositeSemanticType composite : model.declaredTypes()) {
            emitTypeDefinitionIfNeeded(composite, emittedTypeNames);
        }
        for (CompositeSemanticType composite : model.importedComposites()) {
            emitTypeDefinitionIfNeeded(composite, emittedTypeNames);
        }

        List<Statement> typeDecls = new ArrayList<>();
        List<VariableDeclarationStatement> globalDecls = new ArrayList<>();
        List<FunctionDeclarationStatement> functionDecls = new ArrayList<>();

        for (Statement stmt : topLevelDeclarations) {
            if ((stmt instanceof StructDeclarationStatement s && !s.isGeneric())
                    || (stmt instanceof UnionDeclarationStatement u && !u.isGeneric())
                    || (stmt instanceof ClassDeclarationStatement c && !c.isGeneric())
                    || (stmt instanceof InterfaceDeclarationStatement i && !i.isGeneric())
                    || stmt instanceof EnumDeclarationStatement
                    || stmt instanceof DummyDeclarationStatement) {
                typeDecls.add(stmt);
                emitStaticFieldDeclarations(stmt);
            } else if (stmt instanceof VariableDeclarationStatement varDecl) {
                globalDecls.add(varDecl);
                emitGlobalDeclaration(varDecl);
            } else if (stmt instanceof FunctionDeclarationStatement fnDecl
                    && !fnDecl.isGeneric()
                    && model.getSymbol(fnDecl).isPresent()) {
                functionDecls.add(fnDecl);
                emitExternFunctionIfNeeded(fnDecl);
            }
        }

        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            typeDecls.add(spec.clonedAst());
            emitStaticFieldDeclarations(spec.clonedAst());
        }

        emitGlobalInitializerFunction(globalDecls, typeDecls);

        for (Statement typeDecl : typeDecls) {
            emitCompositeMembers(typeDecl);
            emitOoMetadataIfNeeded(typeDecl);
        }

        for (FunctionDeclarationStatement fnDecl : functionDecls) {
            if (fnDecl.body() != null) {
                emitFunctionDefinition(fnDecl);
            }
        }

        for (GenericSpecialization.FunctionSpecialization spec : model.functionSpecializations()) {
            FunctionDeclarationStatement specDecl = spec.clonedAst();
            if (specDecl.body() == null) {
                continue;
            }
            FunctionSymbol sym = spec.concreteSymbol();
            CompositeSemanticType owner = spec.template().ownerType();
            boolean hasThis = owner != null && !spec.template().isStatic();
            boolean isPrivate = sym.modifiers().contains(TokenType.KW_PRIVATE)
                    || (owner != null && owner.modifiers().contains(TokenType.KW_PRIVATE));
            boolean isLinkonce = !isPrivate;
            String mangled = NameMangler.mangleFunction(sym, model);
            emitCallableDefinition(
                    owner, sym, mangled, specDecl.parameters(), specDecl.body(),
                    hasThis, isPrivate, isLinkonce, false, null, false
            );
        }

        if (model.isEntryModule()) {
            model.getMainFunction().ifPresent(this::emitMainWrapperIfNeeded);
        }
        runtime.emitRequestedHelpers();

        return module.build();
    }

    private void emitTypeDefinitionIfNeeded(
            CompositeSemanticType composite,
            Set<String> emittedTypeNames
    ) {
        if (composite.isStruct() || composite.isUnion() || composite.isClass() || composite.isDummy()) {
            if (emittedTypeNames.add(composite.llvmTypeName())) {
                module.addTypeDefinition(LlvmTypeMapper.defineCompositeType(composite));
            }
        } else if (composite.isEnum() && !composite.instanceFields().isEmpty()) {
            if (emittedTypeNames.add(composite.enumDataLlvmTypeName())) {
                module.addTypeDefinition(LlvmTypeMapper.defineEnumDataType(composite));
            }
        }
    }

    // ==================== Top-Level Declarations & Main Wrapper ====================

    private void emitGlobalDeclaration(VariableDeclarationStatement decl) {
        for (VariableDeclarator declarator : decl.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for global '" + declarator.name().lexeme() + "'")
            );
            String llvmName = "@" + NameMangler.mangleGlobalVariable(sym, model);
            String llvmType = LlvmTypeMapper.map(sym.type());
            globalAddresses.put(sym, llvmName);

            if (sym.isExtern()) {
                module.declareExtern(sym.name(), llvmName + " = external global " + llvmType);
            } else {
                String linkage = sym.isModulePrivate() ? "internal " : "";
                module.addGlobalDefinition(
                        llvmName + " = " + linkage + "global " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type())
                );
            }
        }
    }

    private void emitExternFunctionIfNeeded(FunctionDeclarationStatement decl) {
        if (decl.body() != null) {
            return;
        }
        declareFunctionSignature(getFunctionSymbol(decl));
    }

    private void emitFunctionDefinition(FunctionDeclarationStatement decl) {
        FunctionSymbol sym = getFunctionSymbol(decl);
        String mangled = NameMangler.mangleFunction(sym, model);
        boolean isEntryMain = model.isEntryModule()
                && model.getMainFunction().map(m -> m == sym).orElse(false);
        boolean isUserMainWrapperTarget = isEntryMain && NameMangler.USER_MAIN_SYMBOL.equals(mangled);
        boolean isDirectMain = isEntryMain && "main".equals(mangled);
        boolean isNonEntryMain = !isEntryMain && "main".equals(sym.name());
        boolean isPrivate = sym.isModulePrivate() || isUserMainWrapperTarget || isNonEntryMain;

        emitCallableDefinition(null, sym, mangled, decl.parameters(), decl.body(), false, isPrivate, isDirectMain, null);
    }

    private void emitCallableDefinition(
            CompositeSemanticType owner,
            FunctionSymbol sym,
            String mangled,
            List<Parameter> rawParams,
            BlockStatement body,
            boolean hasThis,
            boolean internalLinkage,
            boolean emitStartup,
            ConstructorDeclarationStatement classCtorNode
    ) {
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        emitCallableDefinition(owner, sym, mangled, rawParams, body, hasThis, internalLinkage, linkonce, emitStartup, classCtorNode, false);
    }

    private void emitCallableDefinition(
            CompositeSemanticType owner,
            FunctionSymbol sym,
            String mangled,
            List<Parameter> rawParams,
            BlockStatement body,
            boolean hasThis,
            boolean internalLinkage,
            boolean emitStartup,
            ConstructorDeclarationStatement classCtorNode,
            boolean isEnumStorageThis
    ) {
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        emitCallableDefinition(owner, sym, mangled, rawParams, body, hasThis, internalLinkage, linkonce, emitStartup, classCtorNode, isEnumStorageThis);
    }

    private void emitCallableDefinition(
            CompositeSemanticType owner,
            FunctionSymbol sym,
            String mangled,
            List<Parameter> rawParams,
            BlockStatement body,
            boolean hasThis,
            boolean internalLinkage,
            boolean linkonceOdr,
            boolean emitStartup,
            ConstructorDeclarationStatement classCtorNode,
            boolean isEnumStorageThis
    ) {
        FunctionSemanticType sig = sym.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());

        StringBuilder paramHeader = new StringBuilder();
        if (hasThis) {
            String thisLlvm = (owner != null && owner.isInterface()) ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            paramHeader.append(thisLlvm).append(" %this");
        }

        List<VariableSymbol> paramSymbols = new ArrayList<>(rawParams.size());
        List<String> paramArgNames = new ArrayList<>(rawParams.size());
        for (int i = 0; i < rawParams.size(); i++) {
            Parameter param = rawParams.get(i);
            VariableSymbol paramSym = model.getParameterDeclaration(param).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for parameter '" + param.name().lexeme() + "'")
            );
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String argName = "%arg." + sanitizeHint(paramSym.name()) + "." + i;

            if (!paramHeader.isEmpty()) {
                paramHeader.append(", ");
            }
            paramHeader.append(paramLlvmType).append(' ').append(argName);
            paramSymbols.add(paramSym);
            paramArgNames.add(argName);
        }

        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader(retType, mangled, paramHeader.toString(), internalLinkage, linkonceOdr, sym.isInline())
        );

        Map<VariableSymbol, String> locals = new IdentityHashMap<>();
        CodegenContext ctx = new CodegenContext(fn, locals, sig.returnType(), hasThis ? "%this" : null, owner, isEnumStorageThis);

        if (emitStartup) {
            emitStartupCalls(fn);
        }

        for (int i = 0; i < paramSymbols.size(); i++) {
            VariableSymbol paramSym = paramSymbols.get(i);
            String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
            String slot = fn.emitEntryAlloca(paramLlvmType, sanitizeHint(paramSym.name()));
            fn.emit("store " + paramLlvmType + " " + paramArgNames.get(i) + ", ptr " + slot);
            locals.put(paramSym, slot);

            Parameter rawParam = rawParams.get(i);
            Optional<SemanticModel.DestructureBinding> dBindOpt = model.getDestructureBinding(rawParam);
            if (dBindOpt.isPresent()) {
                emitDestructurePrologue(dBindOpt.get(), paramArgNames.get(i), slot, locals, fn);
            }
        }

        List<Statement> stmts = body.statements();
        int startIdx = 0;
        if (classCtorNode != null && owner != null && owner.isClass()) {
            boolean hasExplicitSuper = false;
            if (!stmts.isEmpty()
                    && stmts.getFirst() instanceof ExpressionStatement(Expression firstExpr)
                    && firstExpr instanceof CallExpression superCall
                    && model.isSuperCall(superCall)
                    && superCall.callee() instanceof SuperExpression) {
                hasExplicitSuper = true;
                startIdx = 1;
                CompositeSemanticType superCls = owner.superClass().orElseThrow();
                Optional<FunctionSymbol> superCtorOpt = model.getResolvedConstructor(superCall);
                if (superCtorOpt.isPresent()) {
                    List<LlvmValue> superArgs = evalArgs(superCall.arguments(), ctx);
                    emitInstanceMethodCall(superCls, superCtorOpt.get(), "%this", superArgs, superCall, fn);
                } else {
                    emitImplicitSuperChainInit(superCls, "%this", fn);
                }
            }
            if (!hasExplicitSuper && owner.superClass().isPresent()) {
                Optional<FunctionSymbol> impSuper = model.getImplicitSuperConstructor(classCtorNode);
                if (impSuper.isPresent()) {
                    emitInstanceMethodCall(owner.superClass().get(), impSuper.get(), "%this", List.of(), null, fn);
                } else {
                    emitImplicitSuperChainInit(owner.superClass().get(), "%this", fn);
                }
            }
            if (owner.hasInstanceFieldInitializers()) {
                emitFieldInitializerCall(owner, "%this", fn);
            }
        }

        for (int i = startIdx; i < stmts.size(); i++) {
            if (fn.isTerminated()) {
                break;
            }
            stmts.get(i).accept(this, ctx);
        }

        if (!fn.isTerminated()) {
            if (sig.returnType().isVoid()) {
                fn.emitTerminator("ret void");
            } else {
                fn.emitTerminator("unreachable");
            }
        }
        module.addFunction(fn);
    }

    private void emitMainWrapperIfNeeded(FunctionSymbol mainSym) {
        String mangled = NameMangler.mangleFunction(mainSym, model);
        if ("main".equals(mangled)) {
            return;
        }

        FunctionSemanticType sig = mainSym.signature();
        boolean returnsInt = sig.returnType() == PrimitiveType.INT;
        boolean takesArgs = !sig.parameterTypes().isEmpty();

        FunctionBuilder fn = new FunctionBuilder("define i32 @main(i32 %argc, ptr %argv)");
        emitStartupCalls(fn);

        if (!takesArgs) {
            if (returnsInt) {
                String res = fn.nextTemp("ret");
                fn.emit(res + " = call i32 @" + mangled + "()");
                fn.emitTerminator("ret i32 " + res);
            } else {
                fn.emit("call void @" + mangled + "()");
                fn.emitTerminator("ret i32 0");
            }
            module.addFunction(fn);
            return;
        }

        runtime.declareStrlen();

        String argc64 = fn.nextTemp("argc64");
        String buf = fn.nextTemp("args.buf");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit(argc64 + " = sext i32 %argc to i64");
        fn.emit(buf + " = alloca " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", i64 " + argc64);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLabel = fn.nextLabel("args.cond");
        String bodyLabel = fn.nextLabel("args.body");
        String doneLabel = fn.nextLabel("args.done");
        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        String iVal = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(iVal + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp slt i64 " + iVal + ", " + argc64);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLabel + ", label %" + doneLabel);

        fn.startBlock(bodyLabel);
        String argvElemPtr = fn.nextTemp("argv.elem.ptr");
        String cstr = fn.nextTemp("cstr");
        String len = fn.nextTemp("len");
        String dstPtr = fn.nextTemp("args.dst");
        String nextI = fn.nextTemp("i.next");
        fn.emit(argvElemPtr + " = getelementptr ptr, ptr %argv, i64 " + iVal);
        fn.emit(cstr + " = load ptr, ptr " + argvElemPtr);
        fn.emit(len + " = call i64 @strlen(ptr " + cstr + ")");
        String packedStr = LlvmRuntimeEmitter.packSlice(fn, cstr, len, "str");
        fn.emit(dstPtr + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + buf + ", i64 " + iVal);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packedStr + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + iVal + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(doneLabel);
        String argsSlice = LlvmRuntimeEmitter.packSlice(fn, buf, argc64, "args.slice");
        if (returnsInt) {
            String res = fn.nextTemp("ret");
            fn.emit(res + " = call i32 @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + argsSlice + ")");
            fn.emitTerminator("ret i32 " + res);
        } else {
            fn.emit("call void @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + argsSlice + ")");
            fn.emitTerminator("ret i32 0");
        }
        module.addFunction(fn);
    }

    // ==================== OO Metadata: Vtables, TypeInfo, Itables & Thunks ====================

    private void emitOoMetadataIfNeeded(Statement typeDecl) {
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        if (owner.isAnnotation()) {
            return;
        }
        if (owner.isDummy()) {
            emitStaticDummyDescriptor(owner);
            return;
        }
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
        boolean isLinkonce = isLinkonceType(owner);

        runtime.declareOoTypes();
        String typeInfoRaw = NameMangler.mangleTypeInfo(owner);
        String typeInfoName = "@" + typeInfoRaw;

        if (owner.isInterface()) {
            String ifaceIdRaw = NameMangler.mangleIfaceId(owner);
            addGlobalDef(ifaceIdRaw, isLinkonce, isPrivate, "constant i8 0");

            Set<CompositeSemanticType> superIfaces = owner.allSuperInterfaces();
            List<String> superEntries = new ArrayList<>(superIfaces.size());
            for (CompositeSemanticType sup : superIfaces) {
                ensureIfaceIdDeclared(sup);
                String supId = "@" + NameMangler.mangleIfaceId(sup);
                superEntries.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " { ptr " + supId + ", ptr " + supId + " }");
            }
            String entriesPtr = "null";
            if (!superEntries.isEmpty()) {
                String entriesName = "@" + NameMangler.mangleIfaceEntries(owner);
                module.addGlobalDefinition(
                        entriesName + " = internal constant [" + superEntries.size() + " x "
                                + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                                + String.join(", ", superEntries) + " ]"
                );
                entriesPtr = entriesName;
            }
            StringGlobal nameStr = module.internString(owner.name());
            addGlobalDef(
                    typeInfoRaw, isLinkonce, isPrivate,
                    "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                            + " { ptr " + nameStr.globalName()
                            + ", ptr null"
                            + ", i64 " + superEntries.size()
                            + ", ptr " + entriesPtr
                            + ", i64 0, ptr null }"
            );
            return;
        }

        Set<CompositeSemanticType> allIfaces = owner.allSuperInterfaces();

        // 1. Emit an itable global for every implemented interface (direct or transitive).
        List<String> entryLiterals = new ArrayList<>(allIfaces.size());
        for (CompositeSemanticType iface : allIfaces) {
            String itableRaw = NameMangler.mangleItable(owner, iface);
            String itableName = "@" + itableRaw;
            List<FunctionSymbol> ifaceSlots = OoLayoutBuilder.computeInterfaceSlots(iface);
            StringBuilder elems = new StringBuilder();
            elems.append("ptr ").append(typeInfoName);
            for (FunctionSymbol req : ifaceSlots) {
                elems.append(", ");
                Optional<OoLayoutBuilder.ResolvedImpl> implOpt =
                        OoLayoutBuilder.resolveConcreteImplementation(owner, req);
                if (implOpt.isEmpty()) {
                    elems.append("ptr null");
                } else {
                    OoLayoutBuilder.ResolvedImpl impl = implOpt.get();
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner, req, impl.method(), impl.owner(), impl.isInterfaceDefault()
                    ));
                }
            }
            int arrayLen = 1 + ifaceSlots.size();
            addGlobalDef(itableRaw, isLinkonce, isPrivate, "constant [" + arrayLen + " x ptr] [ " + elems + " ]");

            ensureIfaceIdDeclared(iface);
            entryLiterals.add(LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE
                    + " { ptr @" + NameMangler.mangleIfaceId(iface) + ", ptr " + itableName + " }");
        }

        String entriesPtr = "null";
        if (!entryLiterals.isEmpty()) {
            String entriesName = "@" + NameMangler.mangleIfaceEntries(owner);
            module.addGlobalDefinition(
                    entriesName + " = internal constant [" + entryLiterals.size() + " x "
                            + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                            + String.join(", ", entryLiterals) + " ]"
            );
            entriesPtr = entriesName;
        }

        // 1.5. Emit attribute metadata table for runtime 'has' / 'has set' on concrete types.
        AttrTableRef attrTable = owner.isAbstract()
                ? new AttrTableRef(0, "null")
                : emitAttrEntriesForType(owner);

        // 2. Emit TypeInfo global.
        StringGlobal nameStr = module.internString(owner.name());
        String superTiPtr = "null";
        if (owner.isClass() && owner.superClass().isPresent()) {
            CompositeSemanticType superCls = owner.superClass().get();
            ensureTypeInfoDeclared(superCls);
            superTiPtr = "@" + NameMangler.mangleTypeInfo(superCls);
        }
        addGlobalDef(
                typeInfoRaw, isLinkonce, isPrivate,
                "constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                        + " { ptr " + nameStr.globalName()
                        + ", ptr " + superTiPtr
                        + ", i64 " + entryLiterals.size()
                        + ", ptr " + entriesPtr
                        + ", i64 " + attrTable.count()
                        + ", ptr " + attrTable.ptrOperand() + " }"
        );

        // 3. For classes, emit the vtable global [1 + N x ptr].
        if (owner.isClass()) {
            List<OoLayoutBuilder.VtableSlot> slots = OoLayoutBuilder.computeClassVtable(owner);
            StringBuilder elems = new StringBuilder();
            elems.append("ptr ").append(typeInfoName);
            for (OoLayoutBuilder.VtableSlot slot : slots) {
                elems.append(", ");
                if (slot.isAbstract()) {
                    elems.append("ptr null");
                } else {
                    elems.append("ptr ").append(resolveDispatchEntryPointer(
                            owner,
                            slot.slotSignature(),
                            slot.implementation(),
                            slot.implOwner(),
                            slot.isInterfaceDefault()
                    ));
                }
            }
            int vtLen = 1 + slots.size();
            String vtRaw = NameMangler.mangleVtable(owner);
            addGlobalDef(vtRaw, isLinkonce, isPrivate, "constant [" + vtLen + " x ptr] [ " + elems + " ]");
        }
    }

    private String resolveDispatchEntryPointer(
            CompositeSemanticType concreteOwner,
            FunctionSymbol slotSignature,
            FunctionSymbol implMethod,
            CompositeSemanticType implOwner,
            boolean isInterfaceDefault
    ) {
        SemanticType slotRet = slotSignature.signature().returnType();
        SemanticType implRet = implMethod.signature().returnType();

        if (isInterfaceDefault) {
            return "@" + emitInterfaceDefaultBridge(concreteOwner, implOwner, implMethod, slotRet);
        }

        ensureMemberFunctionDeclared(implOwner, implMethod, false, false);
        String implMangled = NameMangler.mangleMemberFunction(implOwner, implMethod, false, false);

        if (!LlvmTypeMapper.map(implRet).equals(LlvmTypeMapper.map(slotRet))) {
            return "@" + emitCovariantReturnThunk(concreteOwner, implOwner, implMethod, slotRet);
        }
        return "@" + implMangled;
    }

    private String emitInterfaceDefaultBridge(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol defaultMethod,
            SemanticType slotReturnType
    ) {
        String bridgeName = NameMangler.mangleDefaultMethodBridge(concreteOwner, ifaceOwner, defaultMethod, slotReturnType);
        if (!emittedThunks.add(bridgeName)) {
            return bridgeName;
        }

        ensureMemberFunctionDeclared(ifaceOwner, defaultMethod, false, false);
        FunctionSemanticType sig = defaultMethod.signature();
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());

        StringBuilder headerParams = new StringBuilder("ptr %this");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            callArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + slotRetLlvm + " @" + bridgeName + "(" + headerParams + ")"
        );
        String itableRef = "@" + NameMangler.mangleItable(concreteOwner, ifaceOwner);
        String ifacePacked = LlvmRuntimeEmitter.packInterface(fn, "%this", itableRef, "iface");
        String implMangled = NameMangler.mangleMemberFunction(ifaceOwner, defaultMethod, false, false);

        if (sig.returnType().isVoid()) {
            fn.emit("call void @" + implMangled + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String raw = fn.nextTemp("raw");
            fn.emit(raw + " = call " + implRetLlvm + " @" + implMangled
                    + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifacePacked + callArgs + ")");
            LlvmValue conv = convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return bridgeName;
    }

    private String emitCovariantReturnThunk(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType implOwner,
            FunctionSymbol implMethod,
            SemanticType slotReturnType
    ) {
        String thunkName = NameMangler.mangleCovariantThunk(concreteOwner, implMethod, slotReturnType);
        if (!emittedThunks.add(thunkName)) {
            return thunkName;
        }

        ensureMemberFunctionDeclared(implOwner, implMethod, false, false);
        FunctionSemanticType sig = implMethod.signature();
        String slotRetLlvm = LlvmTypeMapper.map(slotReturnType);
        String implRetLlvm = LlvmTypeMapper.map(sig.returnType());

        StringBuilder headerParams = new StringBuilder("ptr %this");
        StringBuilder callArgs = new StringBuilder("ptr %this");
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            callArgs.append(", ").append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + slotRetLlvm + " @" + thunkName + "(" + headerParams + ")"
        );
        String implMangled = NameMangler.mangleMemberFunction(implOwner, implMethod, false, false);
        String raw = fn.nextTemp("raw");
        fn.emit(raw + " = call " + implRetLlvm + " @" + implMangled + "(" + callArgs + ")");
        LlvmValue conv = convertValue(new LlvmValue(implRetLlvm, raw, sig.returnType()), slotReturnType, fn);
        fn.emitTerminator("ret " + conv.typed());
        module.addFunction(fn);
        return thunkName;
    }

    private List<String> llvmParamTypes(FunctionSemanticType sig) {
        int count = sig.parameterTypes().size();
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            if (sig.variadic() && i == count - 1) {
                out.add(LlvmTypeMapper.SLICE_LLVM_TYPE);
            } else {
                out.add(LlvmTypeMapper.map(sig.parameterTypes().get(i)));
            }
        }
        return out;
    }

    private void ensureVtableDeclared(CompositeSemanticType cls) {
        if (isDefinedInThisModule(cls)) {
            return;
        }
        String name = "@" + NameMangler.mangleVtable(cls);
        int len = 1 + OoLayoutBuilder.computeClassVtable(cls).size();
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
    }

    private void ensureTypeInfoDeclared(CompositeSemanticType type) {
        runtime.declareOoTypes();
        if (isDefinedInThisModule(type)) {
            return;
        }
        String name = "@" + NameMangler.mangleTypeInfo(type);
        module.declareExtern(name, name + " = external constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE);
    }

    private void ensureIfaceIdDeclared(CompositeSemanticType iface) {
        if (isDefinedInThisModule(iface)) {
            return;
        }
        String name = "@" + NameMangler.mangleIfaceId(iface);
        module.declareExtern(name, name + " = external constant i8");
    }

    private void ensureItableDeclared(CompositeSemanticType concrete, CompositeSemanticType iface) {
        if (isDefinedInThisModule(concrete)) {
            return;
        }
        String name = "@" + NameMangler.mangleItable(concrete, iface);
        int len = 1 + OoLayoutBuilder.computeInterfaceSlots(iface).size();
        module.declareExtern(name, name + " = external constant [" + len + " x ptr]");
    }

    // ==================== Statements ====================

    @Override
    public LlvmValue visitBlockStatement(BlockStatement blockStatement, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        if (label == null) {
            emitStatementList(blockStatement.statements(), ctx);
            return LlvmValue.VOID;
        }

        String afterLabel = ctx.fn().nextLabel("block.after");
        ctx.labeledBreakTargets.put(label, new CodegenContext.JumpTarget(afterLabel));
        try {
            emitStatementList(blockStatement.statements(), ctx);
            if (!ctx.fn().isTerminated()) {
                ctx.fn().emitTerminator("br label %" + afterLabel);
            }
        } finally {
            ctx.labeledBreakTargets.remove(label);
        }
        ctx.fn().startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitExpressionStatement(ExpressionStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        eval(stmt.expression(), ctx);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitVariableDeclarationStatement(VariableDeclarationStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        for (VariableDeclarator declarator : stmt.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for local '" + declarator.name().lexeme() + "'")
            );
            String llvmType = LlvmTypeMapper.map(sym.type());
            String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(sym.name()));
            ctx.localAddresses.put(sym, slot);

            if (declarator.initializer() != null) {
                storeInitializedSlot(declarator.initializer(), sym.type(), slot, ctx);
            }
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitIfStatement(IfStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();
        LlvmValue cond = eval(stmt.condition(), ctx);

        String thenLabel = fn.nextLabel("if.then");
        String mergeLabel = fn.nextLabel("if.end");
        String elseLabel = stmt.elseBranch() != null ? fn.nextLabel("if.else") : mergeLabel;

        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + thenLabel + ", label %" + elseLabel);

        fn.startBlock(thenLabel);
        stmt.thenBranch().accept(this, ctx);
        boolean thenFallsThrough = !fn.isTerminated();
        if (thenFallsThrough) {
            fn.emitTerminator("br label %" + mergeLabel);
        }

        boolean elseFallsThrough = stmt.elseBranch() == null;
        if (stmt.elseBranch() != null) {
            fn.startBlock(elseLabel);
            stmt.elseBranch().accept(this, ctx);
            elseFallsThrough = !fn.isTerminated();
            if (elseFallsThrough) {
                fn.emitTerminator("br label %" + mergeLabel);
            }
        }

        if (thenFallsThrough || elseFallsThrough) {
            fn.startBlock(mergeLabel);
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitWhileStatement(WhileStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        String condLabel = fn.nextLabel("while.cond");
        String bodyLabel = fn.nextLabel("while.body");
        String afterLabel = fn.nextLabel("while.after");
        String falseLabel = stmt.elseBody() != null ? fn.nextLabel("while.else") : afterLabel;

        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        LlvmValue cond = eval(stmt.condition(), ctx);
        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + falseLabel);

        withLoopTargets(ctx, label, afterLabel, condLabel, () -> {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        });

        if (stmt.elseBody() != null) {
            fn.startBlock(falseLabel);
            stmt.elseBody().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + afterLabel);
            }
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitDoWhileStatement(DoWhileStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        String bodyLabel = fn.nextLabel("do.body");
        String condLabel = fn.nextLabel("do.cond");
        String afterLabel = fn.nextLabel("do.after");

        fn.emitTerminator("br label %" + bodyLabel);

        withLoopTargets(ctx, label, afterLabel, condLabel, () -> {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        });

        fn.startBlock(condLabel);
        LlvmValue cond = eval(stmt.condition(), ctx);
        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitForStatement(ForStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        if (stmt.initializer() != null) {
            stmt.initializer().accept(this, ctx);
        }

        String condLabel = fn.nextLabel("for.cond");
        String bodyLabel = fn.nextLabel("for.body");
        String updateLabel = fn.nextLabel("for.update");
        String afterLabel = fn.nextLabel("for.after");

        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        if (stmt.condition() != null) {
            LlvmValue cond = eval(stmt.condition(), ctx);
            fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);
        } else {
            fn.emitTerminator("br label %" + bodyLabel);
        }

        withLoopTargets(ctx, label, afterLabel, updateLabel, () -> {
            fn.startBlock(bodyLabel);
            stmt.body().accept(this, ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + updateLabel);
            }
        });

        fn.startBlock(updateLabel);
        for (Expression update : stmt.updates()) {
            eval(update, ctx);
        }
        if (!fn.isTerminated()) {
            fn.emitTerminator("br label %" + condLabel);
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitSwitchStatement(SwitchStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        LlvmValue condVal = eval(stmt.condition(), ctx);
        List<SwitchCase> cases = stmt.cases();
        String afterLabel = fn.nextLabel("switch.after");

        List<String> caseLabels = new ArrayList<>(cases.size());
        String defaultLabel = afterLabel;
        for (SwitchCase aCase : cases) {
            String caseLbl = fn.nextLabel(aCase.isDefault() ? "switch.default" : "switch.case");
            caseLabels.add(caseLbl);
            if (aCase.isDefault()) {
                defaultLabel = caseLbl;
            }
        }

        for (int i = 0; i < cases.size(); i++) {
            SwitchCase switchCase = cases.get(i);
            if (switchCase.isDefault()) {
                continue;
            }
            for (Expression caseExpr : switchCase.expressions()) {
                LlvmValue caseVal = eval(caseExpr, ctx);
                LlvmValue eq = emitEqualityComparison(condVal, caseVal, false, fn);
                String nextCheck = fn.nextLabel("switch.next");
                fn.emitTerminator("br i1 " + eq.operand() + ", label %" + caseLabels.get(i) + ", label %" + nextCheck);
                fn.startBlock(nextCheck);
            }
        }
        fn.emitTerminator("br label %" + defaultLabel);

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel);
        ctx.breakTargets.push(breakTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
        }

        try {
            for (int i = 0; i < cases.size(); i++) {
                SwitchCase switchCase = cases.get(i);
                fn.startBlock(caseLabels.get(i));
                emitStatementList(switchCase.statements(), ctx);
                if (!fn.isTerminated()) {
                    if (switchCase.isArrow()) {
                        fn.emitTerminator("br label %" + afterLabel);
                    } else {
                        String fallthrough = (i + 1 < cases.size()) ? caseLabels.get(i + 1) : afterLabel;
                        fn.emitTerminator("br label %" + fallthrough);
                    }
                }
            }
        } finally {
            ctx.breakTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
            }
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitLabeledStatement(LabeledStatement stmt, CodegenContext ctx) {
        ctx.setPendingLabel(stmt.label().lexeme());
        stmt.statement().accept(this, ctx);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitBreakStatement(BreakStatement stmt, CodegenContext ctx) {
        CodegenContext.JumpTarget target = stmt.label() != null
                ? ctx.labeledBreakTargets.get(stmt.label().lexeme())
                : ctx.breakTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active break target.");
        }
        ctx.fn().emitTerminator("br label %" + target.label());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitContinueStatement(ContinueStatement stmt, CodegenContext ctx) {
        CodegenContext.JumpTarget target = stmt.label() != null
                ? ctx.labeledContinueTargets.get(stmt.label().lexeme())
                : ctx.continueTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active continue target.");
        }
        ctx.fn().emitTerminator("br label %" + target.label());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitYieldStatement(YieldStatement stmt, CodegenContext ctx) {
        CodegenContext.YieldTarget target = ctx.yieldTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active yield target.");
        }
        LlvmValue val = convertValue(eval(stmt.expression(), ctx), target.targetType(), ctx.fn());
        String llvmType = LlvmTypeMapper.map(target.targetType());
        ctx.fn().emit("store " + llvmType + " " + val.operand() + ", ptr " + target.slotPtr());
        ctx.fn().emitTerminator("br label %" + target.mergeLabel());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitReturnStatement(ReturnStatement stmt, CodegenContext ctx) {
        if (stmt.value() == null) {
            ctx.fn().emitTerminator("ret void");
            return LlvmValue.VOID;
        }
        LlvmValue val = eval(stmt.value(), ctx);
        LlvmValue converted = ctx.returnType != null ? convertValue(val, ctx.returnType, ctx.fn()) : val;
        ctx.fn().emitTerminator("ret " + converted.typed());
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    // ==================== Expressions ====================

    @Override
    public LlvmValue visitLiteralExpression(LiteralExpression expr, CodegenContext ctx) {
        DecodedLiteral decoded = model.getDecodedLiteral(expr).orElseThrow(
                () -> new IllegalStateException("Literal was not decoded: " + expr.token().lexeme())
        );
        SemanticType type = exprType(expr);
        return switch (decoded) {
            case DecodedLiteral.IntLiteral intLit ->
                    new LlvmValue(LlvmTypeMapper.map(type), intLit.value().toString(), type);
            case DecodedLiteral.FloatLiteral floatLit -> {
                PrimitiveType p = model.getAdaptedFloatLiteral(expr).orElse((PrimitiveType) type);
                yield new LlvmValue(LlvmTypeMapper.map(p), LlvmTypeMapper.formatFloatConstant(floatLit, p, false), p);
            }
            case DecodedLiteral.CharLiteral charLit ->
                    new LlvmValue("i32", Integer.toString(charLit.codePoint()), PrimitiveType.CHAR);
            case DecodedLiteral.BoolLiteral boolLit ->
                    new LlvmValue("i1", boolLit.value() ? "true" : "false", PrimitiveType.BOOLEAN);
            case DecodedLiteral.NullLiteral _ ->
                    new LlvmValue("ptr", "null", NullType.INSTANCE);
            case DecodedLiteral.StringLiteral strLit -> {
                StringGlobal global = module.internString(strLit.value());
                if (strLit.prefix() == DecodedLiteral.StringPrefix.C) {
                    yield new LlvmValue("ptr", global.globalName(), TypeCompatibility.C_STRING_TYPE);
                }
                yield LlvmRuntimeEmitter.buildConstantStringValue(global, ctx.fn());
            }
        };
    }

    @Override
    public LlvmValue visitStringInterpolationExpression(StringInterpolationExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        List<String> literalParts = model.getInterpolatedParts(expr).orElseThrow(
                () -> new IllegalStateException("Missing decoded parts for StringInterpolationExpression at " + expr.pos())
        );
        List<Expression> exprs = expr.expressions();

        LlvmValue acc = null;
        String firstLit = literalParts.getFirst();
        if (!firstLit.isEmpty()) {
            acc = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(firstLit), fn);
        }

        for (int i = 0; i < exprs.size(); i++) {
            LlvmValue val = eval(exprs.get(i), ctx);
            LlvmValue valStr = val.semanticType() == StringSemanticType.INSTANCE ? val : emitToString(val, fn);
            acc = concatStringValues(acc, valStr, fn);

            String nextLit = literalParts.get(i + 1);
            if (!nextLit.isEmpty()) {
                LlvmValue litVal = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(nextLit), fn);
                acc = concatStringValues(acc, litVal, fn);
            }
        }

        if (acc == null) {
            return LlvmRuntimeEmitter.buildConstantStringValue(module.internString(""), fn);
        }
        return acc;
    }

    private LlvmValue concatStringValues(LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        if (left == null) {
            return right;
        }
        runtime.requireStrConcat();
        String res = fn.nextTemp("strcat");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + left.typed() + ", " + right.typed() + ")");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
    }

    @Override
    public LlvmValue visitIdentifierExpression(IdentifierExpression expr, CodegenContext ctx) {
        Optional<CompositeSemanticType.EnumVariantInfo> enumVarOpt = model.getResolvedEnumVariant(expr);
        if (enumVarOpt.isPresent()) {
            CompositeSemanticType enumType = (CompositeSemanticType) exprType(expr);
            return new LlvmValue(LlvmTypeMapper.map(enumType), enumVarOpt.get().value().toString(), enumType);
        }
        Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getResolvedProperty(expr);
        if (propOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = propOpt.get();
            PropertyReceiver recv = evalPropertyReceiver(expr, prop, ctx);
            return emitPropertyGetWithReceiver(prop, recv, ctx.fn());
        }
        Symbol sym = model.getSymbol(expr).orElseThrow(
                () -> new IllegalStateException("Unresolved identifier: " + expr.token().lexeme())
        );
        return switch (sym) {
            case VariableSymbol varSym ->
                    loadSlot(resolveVariableAddress(varSym, ctx), varSym.type(), varSym.name(), ctx.fn());
            case FieldSymbol field -> {
                if (field.isStatic()) {
                    yield loadSlot(resolveStaticFieldAddress(field), field.type(), field.name(), ctx.fn());
                }
                if (model.getVariantFieldOwner(field).isPresent()) {
                    yield loadSlot(staticFieldAddresses.get(field), field.type(), field.name(), ctx.fn());
                }
                if (field.owner().isEnum() && !ctx.isEnumStorageThis) {
                    LlvmValue enumVal = loadSlot(ctx.thisPtr, field.owner(), "this.enum", ctx.fn());
                    yield emitEnumFieldLoad(field.owner(), enumVal, field, ctx.fn());
                }
                String addr = emitFieldPtr(ctx.thisPtr, field.owner(), field, ctx.fn());
                yield loadSlot(addr, field.type(), field.name(), field.owner().isPacked(), ctx.fn());
            }
            case FunctionSymbol fnSym -> {
                ensureFunctionDeclared(fnSym);
                yield new LlvmValue("ptr", "@" + NameMangler.mangleFunction(fnSym, model), fnSym.signature());
            }
            case TypeSymbol _ -> LlvmValue.VOID;
        };
    }

    @Override
    public LlvmValue visitUnaryExpression(UnaryExpression expr, CodegenContext ctx) {
        TokenType op = expr.operator().type();
        SemanticType resultType = exprType(expr);
        FunctionBuilder fn = ctx.fn();

        if (op == TokenType.DASH && expr.operand() instanceof LiteralExpression lit) {
            DecodedLiteral dec = model.getDecodedLiteral(lit).orElse(null);
            if (dec instanceof DecodedLiteral.IntLiteral(BigInteger value)) {
                return new LlvmValue(LlvmTypeMapper.map(resultType), value.negate().toString(), resultType);
            }
            if (dec instanceof DecodedLiteral.FloatLiteral floatLit) {
                PrimitiveType p = model.getAdaptedFloatLiteral(lit).orElse((PrimitiveType) resultType);
                return new LlvmValue(LlvmTypeMapper.map(p), LlvmTypeMapper.formatFloatConstant(floatLit, p, true), p);
            }
        }

        return switch (op) {
            case PLUS -> eval(expr.operand(), ctx);
            case DASH -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("neg");
                if (resultType.isFloating()) {
                    fn.emit(temp + " = fneg " + val.typed());
                } else {
                    fn.emit(temp + " = sub " + val.llvmType() + " 0, " + val.operand());
                }
                yield new LlvmValue(val.llvmType(), temp, resultType);
            }
            case BANG -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("not");
                fn.emit(temp + " = xor i1 " + val.operand() + ", true");
                yield new LlvmValue("i1", temp, PrimitiveType.BOOLEAN);
            }
            case BIT_NOT -> {
                LlvmValue val = eval(expr.operand(), ctx);
                String temp = fn.nextTemp("bnot");
                fn.emit(temp + " = xor " + val.typed() + ", -1");
                yield new LlvmValue(val.llvmType(), temp, resultType);
            }
            case AMPERSAND -> new LlvmValue("ptr", emitLValueAddress(expr.operand(), ctx), resultType);
            case STAR -> loadSlot(eval(expr.operand(), ctx).operand(), resultType, "deref", fn);
            case INC, DEC -> {
                boolean postfix = isPostfix(expr);
                boolean isInc = (op == TokenType.INC);
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getResolvedProperty(expr.operand());
                if (propOpt.isPresent()) {
                    CompositeSemanticType.PropertyInfo prop = propOpt.get();
                    PropertyReceiver recv = evalPropertyReceiver(expr.operand(), prop, ctx);
                    LlvmValue oldVal = emitPropertyGetWithReceiver(prop, recv, fn);
                    String llvmType = LlvmTypeMapper.map(resultType);
                    String newVal = fn.nextTemp("upd");
                    if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                        fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal.operand() + ", i64 " + (isInc ? "1" : "-1"));
                    } else if (resultType.isFloating()) {
                        String one = LlvmTypeMapper.formatFloatConstant(1.0, (PrimitiveType) resultType);
                        fn.emit(newVal + " = " + (isInc ? "fadd " : "fsub ") + llvmType + " " + oldVal.operand() + ", " + one);
                    } else {
                        fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal.operand() + ", 1");
                    }
                    LlvmValue newLlvmVal = new LlvmValue(llvmType, newVal, resultType);
                    emitPropertySetWithReceiver(prop, recv, newLlvmVal, fn);
                    yield postfix ? oldVal : newLlvmVal;
                }
                if (expr.operand() instanceof MemberAccessExpression mem && model.getHasSetTarget(mem).isPresent()) {
                    HasSetBinding hs = model.getHasSetTarget(mem).orElseThrow();
                    LlvmValue oldVal = emitHasSetGet(hs, ctx);
                    String llvmType = LlvmTypeMapper.map(resultType);
                    String newVal = fn.nextTemp("upd");
                    if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                        fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal.operand() + ", i64 " + (isInc ? "1" : "-1"));
                    } else if (resultType.isFloating()) {
                        String one = LlvmTypeMapper.formatFloatConstant(1.0, (PrimitiveType) resultType);
                        fn.emit(newVal + " = " + (isInc ? "fadd " : "fsub ") + llvmType + " " + oldVal.operand() + ", " + one);
                    } else {
                        fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal.operand() + ", 1");
                    }
                    LlvmValue newLlvmVal = new LlvmValue(llvmType, newVal, resultType);
                    emitHasSetSet(hs, newLlvmVal, ctx);
                    yield postfix ? oldVal : newLlvmVal;
                }
                String addr = emitLValueAddress(expr.operand(), ctx);
                boolean unal = isPackedLValue(expr.operand());
                String llvmType = LlvmTypeMapper.map(resultType);
                String oldVal = loadSlot(addr, resultType, "old", unal, fn).operand();

                String newVal = fn.nextTemp("upd");
                if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                    fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal + ", i64 " + (isInc ? "1" : "-1"));
                } else if (resultType.isFloating()) {
                    String one = LlvmTypeMapper.formatFloatConstant(1.0, (PrimitiveType) resultType);
                    fn.emit(newVal + " = " + (isInc ? "fadd " : "fsub ") + llvmType + " " + oldVal + ", " + one);
                } else {
                    fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal + ", 1");
                }
                emitStore(llvmType, newVal, addr, unal, fn);
                yield new LlvmValue(llvmType, postfix ? oldVal : newVal, resultType);
            }
            default -> throw new UnsupportedOperationException("Unsupported unary operator in codegen: " + op);
        };
    }

    @Override
    public LlvmValue visitBinaryExpression(BinaryExpression expr, CodegenContext ctx) {
        TokenType op = expr.operator().type();
        FunctionBuilder fn = ctx.fn();

        if (op == TokenType.PLUS) {
            Optional<String> folded = model.getFoldedString(expr);
            if (folded.isPresent()) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString(folded.get()), fn);
            }
        }
        if (op == TokenType.AND || op == TokenType.OR) {
            return emitShortCircuitLogical(expr, op == TokenType.AND, ctx);
        }
        if (op == TokenType.DOUBLE_QUESTION) {
            return emitNullCoalescing(expr, ctx);
        }

        LlvmValue left = eval(expr.left(), ctx);
        LlvmValue right = eval(expr.right(), ctx);
        return emitBinaryOp(op, left, right, exprType(expr), fn);
    }

    @Override
    public LlvmValue visitAssignmentExpression(AssignmentExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = exprType(expr.target());
        String targetLlvm = LlvmTypeMapper.map(targetType);

        Optional<CompositeSemanticType.PropertyInfo> targetPropOpt = model.getResolvedProperty(expr.target());
        if (targetPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = targetPropOpt.get();
            if (model.isDirectPropertyBackingWrite(expr.target())) {
                FieldSymbol bf = prop.backingField().orElseThrow();
                String bfAddr = emitFieldPtr(ctx.thisPtr, prop.owner(), bf, fn);
                if (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value())) {
                    String zero = LlvmTypeMapper.zeroValue(targetType);
                    fn.emit("store " + targetLlvm + " " + zero + ", ptr " + bfAddr);
                    return new LlvmValue(targetLlvm, zero, targetType);
                }
                LlvmValue val = convertValue(eval(expr.value(), ctx), targetType, fn);
                fn.emit("store " + targetLlvm + " " + val.operand() + ", ptr " + bfAddr);
                return val;
            }
            return emitPropertyAssignment(expr, prop, ctx);
        }

        if (expr.target() instanceof MemberAccessExpression mem && model.getHasSetTarget(mem).isPresent()) {
            return emitHasSetAssignment(expr, model.getHasSetTarget(mem).orElseThrow(), ctx);
        }

        if (expr.target() instanceof MemberAccessExpression mem
                && model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.DUMMY_DYNAMIC_FIELD).orElse(false)) {
            return emitDynamicDummyFieldAssignment(expr, mem, ctx);
        }

        String addr = emitLValueAddress(expr.target(), ctx);
        boolean unal = isPackedLValue(expr.target());

        if (op == TokenType.ASSIGN) {
            if (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value())) {
                String zero = LlvmTypeMapper.zeroValue(targetType);
                emitStore(targetLlvm, zero, addr, unal, fn);
                return new LlvmValue(targetLlvm, zero, targetType);
            }
            LlvmValue val = convertValue(eval(expr.value(), ctx), targetType, fn);
            emitStore(targetLlvm, val.operand(), addr, unal, fn);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = loadSlot(addr, targetType, "cur", unal, fn);
            String isNull = emitIsNull(cur, fn);

            String assignLbl = fn.nextLabel("coalesce.assign");
            String doneLbl = fn.nextLabel("coalesce.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = convertValue(eval(expr.value(), ctx), targetType, fn);
            emitStore(targetLlvm, rhs.operand(), addr, unal, fn);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("coalesce");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            String cur = loadSlot(addr, PrimitiveType.BOOLEAN, "cur", unal, fn).operand();
            String rhsLbl = fn.nextLabel("logassign.rhs");
            String doneLbl = fn.nextLabel("logassign.done");
            String startBlock = fn.currentBlock();

            if (isAnd) {
                fn.emitTerminator("br i1 " + cur + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = eval(expr.value(), ctx);
            emitStore("i1", rhs.operand(), addr, unal, fn);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("logassign");
            fn.emit(phi + " = phi i1 [ " + cur + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue leftVal = loadSlot(addr, targetType, "cur", unal, fn);
        LlvmValue rightVal = eval(expr.value(), ctx);

        TokenType binOp = switch (op) {
            case PLUS_EQ -> TokenType.PLUS;
            case DASH_EQ -> TokenType.DASH;
            case STAR_EQ -> TokenType.STAR;
            case SLASH_EQ -> TokenType.SLASH;
            case PERCENT_EQ -> TokenType.PERCENT;
            case AMPERSAND_EQ -> TokenType.AMPERSAND;
            case BAR_EQ -> TokenType.BAR;
            case XOR_EQ -> TokenType.XOR;
            case BIT_LSHIFT_EQ -> TokenType.BIT_LSHIFT;
            case BIT_RSHIFT_EQ -> TokenType.BIT_RSHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + op);
        };

        LlvmValue converted = convertValue(emitBinaryOp(binOp, leftVal, rightVal, targetType, fn), targetType, fn);
        emitStore(targetLlvm, converted.operand(), addr, unal, fn);
        return converted;
    }

    @Override
    public LlvmValue visitMemberAccessExpression(MemberAccessExpression expr, CodegenContext ctx) {
        Optional<PrimitiveStaticMember> primMemberOpt = model.getPrimitiveStaticMember(expr);
        if (primMemberOpt.isPresent()) {
            return emitPrimitiveStaticConstant(primMemberOpt.get(), ctx.fn());
        }
        ResolvedMember member = model.getResolvedMember(expr).orElseThrow(
                () -> new IllegalStateException("Unresolved member: " + expr.identifier().lexeme())
        );
        FunctionBuilder fn = ctx.fn();

        if (member.kind() == MemberKind.MODULE_VARIABLE) {
            VariableSymbol sym = (VariableSymbol) model.getSymbol(expr).orElseThrow();
            return loadSlot(resolveVariableAddress(sym, ctx), sym.type(), sym.name(), fn);
        }
        if (member.kind() == MemberKind.MODULE_FUNCTION) {
            FunctionSymbol fnSym = (FunctionSymbol) model.getSymbol(expr).orElseThrow();
            ensureFunctionDeclared(fnSym);
            return new LlvmValue("ptr", "@" + NameMangler.mangleFunction(fnSym, model), fnSym.signature());
        }
        if (member.kind() == MemberKind.MODULE_TYPE) {
            return LlvmValue.VOID;
        }

        if (member.kind() == MemberKind.ENUM_VARIANT) {
            CompositeSemanticType.EnumVariantInfo variant = model.getResolvedEnumVariant(expr).orElseThrow();
            CompositeSemanticType enumType = (CompositeSemanticType) exprType(expr);
            return new LlvmValue(LlvmTypeMapper.map(enumType), variant.value().toString(), enumType);
        }

        if (member.kind() == MemberKind.ENUM_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            if (model.getVariantFieldOwner(field).isPresent()) {
                return loadSlot(staticFieldAddresses.get(field), field.type(), field.name(), fn);
            }
            CompositeSemanticType enumType = field.owner();
            if (ctx.isEnumStorageThis && expr.object() instanceof ThisExpression) {
                return loadSlot(emitFieldPtr(ctx.thisPtr, enumType, field, fn), field.type(), field.name(), fn);
            }
            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                return emitSafeNullGuard(obj, field.type(), "safe.nonnull", fn, () -> {
                    LlvmValue enumVal = autoDerefIfNeeded(obj, member, fn);
                    return emitEnumFieldLoad(enumType, enumVal, field, fn);
                });
            }
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue enumVal = autoDerefIfNeeded(obj, member, fn);
            return emitEnumFieldLoad(enumType, enumVal, field, fn);
        }

        if (member.kind() == MemberKind.HAS_SET_BINDING) {
            HasSetBinding hs = model.getHasSetTarget(expr).orElseThrow();
            return emitHasSetGet(hs, ctx);
        }

        if (member.kind() == MemberKind.PROPERTY) {
            CompositeSemanticType.PropertyInfo prop = model.getResolvedProperty(expr).orElseThrow();
            if (expr.safe() && !prop.isStatic()) {
                LlvmValue obj = eval(expr.object(), ctx);
                SemanticType rawObjType = model.getExpressionType(expr.object()).orElse(ErrorType.INSTANCE);
                CompositeSemanticType recvOwner = extractCompositeOwner(rawObjType);
                return emitSafeNullGuard(obj, prop.type(), "safe.prop", fn, () -> {
                    PropertyReceiver recv = receiverFromEvaluatedObject(recvOwner, obj, member.autoDereferenced(), fn);
                    return emitPropertyGetWithReceiver(prop, recv, fn);
                });
            }
            PropertyReceiver recv = evalPropertyReceiver(expr, prop, ctx);
            return emitPropertyGetWithReceiver(prop, recv, fn);
        }

        if (member.kind() == MemberKind.STATIC_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            if (!(model.getSymbol(expr.object()).orElse(null) instanceof TypeSymbol)) {
                eval(expr.object(), ctx);
            }
            return loadSlot(resolveStaticFieldAddress(field), field.type(), field.name(), fn);
        }

        if (member.kind() == MemberKind.CLASS_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            boolean packed = field.owner().isPacked();
            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                return emitSafeNullGuard(obj, field.type(), "safe.nonnull", fn, () -> {
                    String clsPtr = member.autoDereferenced() ? loadPtr(obj.operand(), fn) : obj.operand();
                    String fPtr = emitFieldPtr(clsPtr, field.owner(), field, fn);
                    return loadSlot(fPtr, field.type(), field.name(), packed, fn);
                });
            }
            String basePtr = emitClassReceiverPtr(expr.object(), member.autoDereferenced(), ctx);
            return loadSlot(emitFieldPtr(basePtr, field.owner(), field, fn), field.type(), field.name(), packed, fn);
        }

        if (member.kind() == MemberKind.STRUCT_FIELD || member.kind() == MemberKind.UNION_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            boolean packed = field.owner().isPacked();
            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                return emitSafeNullGuard(obj, field.type(), "safe.nonnull", fn, () -> {
                    String fPtr = emitFieldPtr(obj.operand(), field.owner(), field, fn);
                    return loadSlot(fPtr, field.type(), field.name(), packed, fn);
                });
            }
            String basePtr = emitCompositeAddress(expr.object(), member.autoDereferenced(), ctx);
            return loadSlot(emitFieldPtr(basePtr, field.owner(), field, fn), field.type(), field.name(), packed, fn);
        }

        if (member.kind() == MemberKind.DUMMY_DYNAMIC_FIELD) {
            runtime.requireDummyRuntime();
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(member.name()), fn);
            String res = fn.nextTemp("dget");
            fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + recv.operand() + ", " + keyStr.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
        }

        if (member.kind() == MemberKind.DUMMY_FIELD_COUNT) {
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
            if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                return new LlvmValue("i64", Integer.toString(sd.instanceFields().size()), PrimitiveType.ULONG);
            }
            runtime.requireDummyRuntime();
            String res = fn.nextTemp("dfcnt");
            fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.DUMMY_FIELD_COUNT_FN + "(ptr " + recv.operand() + ")");
            return new LlvmValue("i64", res, PrimitiveType.ULONG);
        }

        if (member.kind() == MemberKind.DUMMY_FIELDS) {
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
            if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                ensureStaticDummyDescriptorDeclared(sd);
                int cnt = sd.instanceFields().size();
                if (cnt == 0) {
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, "zeroinitializer", TypeCompatibility.STRING_SLICE_TYPE);
                }
                String packed = LlvmRuntimeEmitter.packSlice(fn, "@" + NameMangler.mangleDummyNamesArray(sd), Integer.toString(cnt), "dfields");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, TypeCompatibility.STRING_SLICE_TYPE);
            }
            runtime.requireDummyRuntime();
            String res = fn.nextTemp("dfields");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_FIELDS_FN + "(ptr " + recv.operand() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, TypeCompatibility.STRING_SLICE_TYPE);
        }

        LlvmValue obj = eval(expr.object(), ctx);
        if (expr.safe()) {
            return emitSafeNullGuard(obj, member.type(), "safe.nonnull", fn, () -> {
                LlvmValue base = autoDerefIfNeeded(obj, member, fn);
                return extractBuiltInField(base, member, fn);
            });
        }
        return extractBuiltInField(autoDerefIfNeeded(obj, member, fn), member, fn);
    }

    @Override
    public LlvmValue visitCallExpression(CallExpression call, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();

        // 1. Construtor na stack (struct/union): Point(1, 2) ou Point()
        Optional<FunctionSymbol> resolvedCtor = model.getResolvedConstructor(call);
        Optional<CompositeSemanticType> implicitCtor = model.getImplicitDefaultConstructor(call);
        if ((resolvedCtor.isPresent() || implicitCtor.isPresent()) && !model.isSuperCall(call)) {
            CompositeSemanticType owner = resolvedCtor
                    .map(c -> model.getMemberOwner(c).orElseThrow())
                    .orElseGet(implicitCtor::orElseThrow);
            String llvmType = owner.llvmTypeName();
            String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(owner.name()));
            fn.emit("store " + llvmType + " zeroinitializer, ptr " + slot);
            emitValueObjectConstruction(call, owner, call.arguments(), slot, ctx);
            return loadSlot(slot, owner, owner.name(), fn);
        }

        // 2. Chamada de método (primitivo estático, usuário, estático, módulo ou built-in)
        if (call.callee() instanceof MemberAccessExpression mem) {
            Optional<PrimitiveStaticMember> maybePrim = model.getPrimitiveStaticMember(mem);
            if (maybePrim.isPresent() && maybePrim.get().isMethod()) {
                return emitPrimitiveStaticMethodCall(maybePrim.get(), evalArgs(call.arguments(), ctx), fn);
            }
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent() && maybeMember.get().isMethod()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.STATIC_METHOD || member.kind() == MemberKind.MODULE_FUNCTION) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    return emitDirectFunctionCall(target, evalArgs(call.arguments(), ctx), call, fn);
                }
                if (member.kind() == MemberKind.USER_METHOD) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
                    CompositeSemanticType recvOwner = extractCompositeOwner(rawObjType);

                    // 2a. super.metodo(...) -> despacho direto não-virtual
                    if (model.isSuperCall(call)) {
                        CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(recvOwner);
                        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                        if (declOwner.isInterface()) {
                            return emitInterfaceDefaultDirectCall(ctx.currentType, declOwner, target, ctx.thisPtr, args, call, fn);
                        }
                        return emitInstanceMethodCall(declOwner, target, ctx.thisPtr, args, call, fn);
                    }

                    // 2b. Interface receiver -> despacho via itable
                    if (recvOwner != null && recvOwner.isInterface()) {
                        if (mem.safe()) {
                            LlvmValue obj = eval(mem.object(), ctx);
                            return emitSafeNullGuard(obj, target.signature().returnType(), "safe.call", fn, () -> {
                                LlvmValue ifaceVal = member.autoDereferenced()
                                        ? loadSlot(obj.operand(), recvOwner, "iface.deref", fn)
                                        : obj;
                                return emitInterfaceMethodCall(recvOwner, target, ifaceVal, evalArgs(call.arguments(), ctx), call, fn);
                            });
                        }
                        LlvmValue ifaceVal = emitInterfaceReceiver(mem.object(), member.autoDereferenced(), recvOwner, ctx);
                        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                        return emitNullableRefMethodCall(ifaceVal, target, fn,
                                () -> emitInterfaceMethodCall(recvOwner, target, ifaceVal, args, call, fn));
                    }

                    // 2c. Class receiver -> despacho virtual via vtable (ou direto se private)
                    if (recvOwner != null && recvOwner.isClass()) {
                        if (mem.safe()) {
                            LlvmValue obj = eval(mem.object(), ctx);
                            return emitSafeNullGuard(obj, target.signature().returnType(), "safe.call", fn, () -> {
                                String clsPtr = member.autoDereferenced() ? loadPtr(obj.operand(), fn) : obj.operand();
                                return emitClassMethodCall(recvOwner, target, clsPtr, evalArgs(call.arguments(), ctx), call, fn);
                            });
                        }
                        String clsPtr = emitClassReceiverPtr(mem.object(), member.autoDereferenced(), ctx);
                        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                        return emitNullableRefMethodCall(new LlvmValue("ptr", clsPtr, recvOwner), target, fn,
                                () -> emitClassMethodCall(recvOwner, target, clsPtr, args, call, fn));
                    }

                    // 2d. Struct / Union / Enum receiver
                    if (mem.safe()) {
                        LlvmValue obj = eval(mem.object(), ctx);
                        return emitSafeNullGuard(obj, target.signature().returnType(), "safe.call", fn, () -> {
                            List<LlvmValue> args = evalArgs(call.arguments(), ctx);
                            return emitValueMethodCall(recvOwner, target, obj.operand(), args, call, fn);
                        });
                    }
                    String recvPtr = (recvOwner != null && recvOwner.isEnum() && mem.object() instanceof ThisExpression)
                            ? ctx.thisPtr
                            : emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
                    return emitValueMethodCall(recvOwner, target, recvPtr, evalArgs(call.arguments(), ctx), call, fn);
                }
                return emitBuiltInMethodCall(mem, member, call.arguments(), ctx);
            }
        }

        // 3. Chamada direta (função livre, método implícito via 'this' ou estático dentro do tipo)
        List<LlvmValue> args = evalArgs(call.arguments(), ctx);
        Optional<Symbol> directSym = model.getSymbol(call);
        if (directSym.isPresent() && directSym.get() instanceof FunctionSymbol target) {
            if (model.getMemberOwner(target).isPresent() && !model.isStaticMethod(target)) {
                if (ctx.currentType != null && ctx.currentType.isInterface()) {
                    return emitInterfaceMethodCall(
                            ctx.currentType,
                            target,
                            new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, ctx.thisPtr, ctx.currentType),
                            args,
                            call,
                            fn
                    );
                }
                if (ctx.currentType != null && ctx.currentType.isClass()) {
                    return emitClassMethodCall(ctx.currentType, target, ctx.thisPtr, args, call, fn);
                }
                return emitValueMethodCall(ctx.currentType, target, ctx.thisPtr, args, call, fn);
            }
            return emitDirectFunctionCall(target, args, call, fn);
        }

        // 3.5. Chamada de campo funcional em dummy dinâmico (ex.: d.sum(1, 2))
        Optional<FunctionSemanticType> dynCallOpt = model.getDynamicDummyCall(call);
        if (dynCallOpt.isPresent()) {
            return emitDynamicDummyFieldCall(eval(call.callee(), ctx), dynCallOpt.get(), args, fn);
        }

        // 4. Chamada indireta via ponteiro de função
        return emitIndirectFunctionCall(eval(call.callee(), ctx), args, fn);
    }

    @Override
    public LlvmValue visitPipelineExpression(PipelineExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue pipedVal = eval(expr.left(), ctx);

        if (expr.right() instanceof IdentifierExpression idExpr) {
            Optional<Symbol> sym = model.getSymbol(expr);
            if (sym.isPresent() && sym.get() instanceof FunctionSymbol target) {
                return emitDirectFunctionCall(target, List.of(pipedVal), null, fn);
            }
            return emitIndirectFunctionCall(eval(idExpr, ctx), List.of(pipedVal), fn);
        }

        if (expr.right() instanceof MemberAccessExpression memExpr) {
            Optional<Symbol> sym = model.getSymbol(expr);
            if (sym.isPresent() && sym.get() instanceof FunctionSymbol target) {
                return emitDirectFunctionCall(target, List.of(pipedVal), null, fn);
            }
            return emitIndirectFunctionCall(eval(memExpr, ctx), List.of(pipedVal), fn);
        }

        if (expr.right() instanceof CallExpression rightCall) {
            List<LlvmValue> allArgs = new ArrayList<>(1 + rightCall.arguments().size());
            allArgs.add(pipedVal);
            for (Expression arg : rightCall.arguments()) {
                allArgs.add(eval(arg, ctx));
            }
            Optional<Symbol> sym = model.getSymbol(expr);
            if (sym.isPresent() && sym.get() instanceof FunctionSymbol target) {
                return emitDirectFunctionCall(target, allArgs, rightCall, fn);
            }
            return emitIndirectFunctionCall(eval(rightCall.callee(), ctx), allArgs, fn);
        }

        throw new IllegalStateException("Unexpected pipeline RHS: " + expr.right().getClass().getSimpleName());
    }

    @Override
    public LlvmValue visitTernaryExpression(TernaryExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = exprType(expr);
        LlvmValue cond = eval(expr.condition(), ctx);

        String thenLbl = fn.nextLabel("tern.then");
        String elseLbl = fn.nextLabel("tern.else");
        String mergeLbl = fn.nextLabel("tern.end");

        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + thenLbl + ", label %" + elseLbl);

        fn.startBlock(thenLbl);
        LlvmValue thenVal = resultType.isVoid() ? eval(expr.thenBranch(), ctx)
                : convertValue(eval(expr.thenBranch(), ctx), resultType, fn);
        String thenEnd = fn.currentBlock();
        boolean thenLive = !fn.isTerminated();
        if (thenLive) {
            fn.emitTerminator("br label %" + mergeLbl);
        }

        fn.startBlock(elseLbl);
        LlvmValue elseVal = resultType.isVoid() ? eval(expr.elseBranch(), ctx)
                : convertValue(eval(expr.elseBranch(), ctx), resultType, fn);
        String elseEnd = fn.currentBlock();
        boolean elseLive = !fn.isTerminated();
        if (elseLive) {
            fn.emitTerminator("br label %" + mergeLbl);
        }

        fn.startBlock(mergeLbl);
        if (resultType.isVoid()) {
            return LlvmValue.VOID;
        }
        String resLlvm = LlvmTypeMapper.map(resultType);
        if (thenLive && elseLive) {
            String phi = fn.nextTemp("tern");
            fn.emit(phi + " = phi " + resLlvm + " [ " + thenVal.operand() + ", %" + thenEnd + " ], [ " + elseVal.operand() + ", %" + elseEnd + " ]");
            return new LlvmValue(resLlvm, phi, resultType);
        }
        if (thenLive) {
            return thenVal;
        }
        if (elseLive) {
            return elseVal;
        }
        return new LlvmValue(resLlvm, LlvmTypeMapper.zeroValue(resultType), resultType);
    }

    @Override
    public LlvmValue visitIndexExpression(IndexExpression expr, CodegenContext ctx) {
        Optional<SemanticType> stackElem = model.getStackArrayElementType(expr);
        if (stackElem.isPresent()) {
            return emitStackArrayAllocation(stackElem.get(), (SliceSemanticType) exprType(expr), expr.index(), ctx);
        }
        return loadSlot(emitLValueAddress(expr, ctx), exprType(expr), "elem", ctx.fn());
    }

    @Override
    public LlvmValue visitSliceExpression(SliceExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue target = eval(expr.target(), ctx);

        SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
        String elemLlvm = LlvmTypeMapper.map(sliceType.elementType());

        String basePtr;
        if (target.semanticType() instanceof SliceSemanticType) {
            basePtr = fn.nextTemp("slice.base");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
        } else {
            basePtr = target.operand();
        }

        String startOperand;
        if (expr.hasStart()) {
            startOperand = convertValue(eval(expr.start(), ctx), PrimitiveType.ULONG, fn).operand();
        } else {
            startOperand = "0";
        }

        String endOperand;
        if (expr.hasEnd()) {
            endOperand = convertValue(eval(expr.end(), ctx), PrimitiveType.ULONG, fn).operand();
        } else {
            endOperand = fn.nextTemp("slice.fullend");
            fn.emit(endOperand + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 1");
        }

        String subPtr = fn.nextTemp("slice.ptr");
        String subLen = fn.nextTemp("slice.len");
        fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + startOperand);
        fn.emit(subLen + " = sub i64 " + endOperand + ", " + startOperand);
        String packed = LlvmRuntimeEmitter.packSlice(fn, subPtr, subLen, "slice");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType);
    }

    @Override
    public LlvmValue visitNullAssertionExpression(NullAssertionExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.declareAbort();

        LlvmValue val = eval(expr.expression(), ctx);
        String isNull = emitIsNull(val, fn);
        String trapLbl = fn.nextLabel("assert.trap");
        String okLbl = fn.nextLabel("assert.ok");

        fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        return val;
    }

    @Override
    public LlvmValue visitBlockExpression(BlockExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        Optional<SemanticType> emptyTarget = model.getEmptyBraceTarget(expr);
        if (emptyTarget.isPresent()) {
            SemanticType t = emptyTarget.get();
            if (t == DummySemanticType.INSTANCE) {
                runtime.requireDummyRuntime();
                String d = fn.nextTemp("dnew");
                fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
                return new LlvmValue("ptr", d, DummySemanticType.INSTANCE);
            }
            CompositeSemanticType comp = (CompositeSemanticType) t;
            String slot = fn.emitEntryAlloca(comp.llvmTypeName(), "init.empty");
            fn.emit("store " + comp.llvmTypeName() + " zeroinitializer, ptr " + slot);
            if (comp.hasInstanceFieldInitializers()) {
                emitFieldInitializerCall(comp, slot, fn);
            }
            return loadSlot(slot, comp, comp.name(), fn);
        }
        SemanticType resultType = exprType(expr);

        if (resultType.isVoid()) {
            emitStatementList(expr.statements(), ctx);
            return LlvmValue.VOID;
        }

        String resLlvm = LlvmTypeMapper.map(resultType);
        String slot = fn.emitEntryAlloca(resLlvm, "yield");
        String mergeLbl = fn.nextLabel("blockexpr.end");

        ctx.yieldTargets.push(new CodegenContext.YieldTarget(slot, resultType, mergeLbl));
        try {
            emitStatementList(expr.statements(), ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + mergeLbl);
            }
        } finally {
            ctx.yieldTargets.pop();
        }

        fn.startBlock(mergeLbl);
        return loadSlot(slot, resultType, "yield.val", fn);
    }

    @Override
    public LlvmValue visitStackArrayAllocationExpression(StackArrayAllocationExpression expr, CodegenContext ctx) {
        SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
        return emitStackArrayAllocation(sliceType.elementType(), sliceType, expr.size(), ctx);
    }

    @Override
    public LlvmValue visitNewArrayExpression(NewArrayExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.declareMalloc();
        runtime.declareCalloc();

        ManagedRefSemanticType refType = (ManagedRefSemanticType) exprType(expr);
        SliceSemanticType sliceType = (SliceSemanticType) refType.target();
        long elemSize = model.layout().sizeOf(sliceType.elementType()).orElseThrow();
        LlvmValue size = convertValue(eval(expr.size(), ctx), PrimitiveType.ULONG, fn);

        String dataPtr = fn.nextTemp("heap.data");
        String sliceBox = fn.nextTemp("heap.slicebox");
        fn.emit(dataPtr + " = call ptr @calloc(i64 " + size.operand() + ", i64 " + elemSize + ")");
        fn.emit(sliceBox + " = call ptr @malloc(i64 16)");
        String packed = LlvmRuntimeEmitter.packSlice(fn, dataPtr, size.operand(), "slice");
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + sliceBox);
        return new LlvmValue("ptr", sliceBox, refType);
    }

    @Override
    public LlvmValue visitCastExpression(CastExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType targetType = exprType(expr);
        LlvmValue src = eval(expr.expression(), ctx);
        CastKind kind = model.getCastKind(expr).orElseThrow(
                () -> new IllegalStateException("Missing CastKind on CastExpression.")
        );

        return switch (kind) {
            case IDENTITY, POINTER_TO_POINTER, FUNCTION_POINTER_CAST -> {
                if (src.semanticType() == NullType.INSTANCE) {
                    yield new LlvmValue(LlvmTypeMapper.map(targetType), LlvmTypeMapper.zeroValue(targetType), targetType);
                }
                yield new LlvmValue(LlvmTypeMapper.map(targetType), src.operand(), targetType);
            }
            case MANAGED_REF_CAST -> {
                if (src.semanticType() == DynamicValueType.INSTANCE) {
                    yield emitUnboxDynamicValue(src, targetType, true, fn);
                }
                if (targetType == DummySemanticType.INSTANCE && src.semanticType() instanceof CompositeSemanticType sc && sc.isDummy()) {
                    yield emitPromoteStaticDummyToDynamic(src, sc, fn);
                }
                yield emitPolymorphicOrRefCast(src, targetType, fn);
            }
            case WIDEN_INT, NARROW_INT, INT_SIGN_REINTERPRET, INT_TO_FLOAT, FLOAT_TO_INT,
                 WIDEN_FLOAT, NARROW_FLOAT, CHAR_TO_INT, INT_TO_CHAR ->
                    convertValue(src, targetType, fn);
            case POINTER_TO_INT -> {
                String dstLlvm = LlvmTypeMapper.map(targetType);
                String temp = fn.nextTemp("p2i");
                fn.emit(temp + " = ptrtoint ptr " + src.operand() + " to " + dstLlvm);
                yield new LlvmValue(dstLlvm, temp, targetType);
            }
            case INT_TO_POINTER -> {
                String temp = fn.nextTemp("i2p");
                fn.emit(temp + " = inttoptr " + src.typed() + " to ptr");
                yield new LlvmValue("ptr", temp, targetType);
            }
            case SLICE_REINTERPRET -> {
                SliceSemanticType srcSlice = (SliceSemanticType) src.semanticType();
                SliceSemanticType dstSlice = (SliceSemanticType) targetType;
                long srcElemSize = model.layout().sizeOf(srcSlice.elementType()).orElseThrow();
                long dstElemSize = model.layout().sizeOf(dstSlice.elementType()).orElseThrow();

                String basePtr = fn.nextTemp("reint.ptr");
                String oldLen = fn.nextTemp("reint.oldlen");
                String byteLen = fn.nextTemp("reint.bytes");
                String newLen = fn.nextTemp("reint.newlen");

                fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + src.operand() + ", 0");
                fn.emit(oldLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + src.operand() + ", 1");
                fn.emit(byteLen + " = mul i64 " + oldLen + ", " + srcElemSize);
                fn.emit(newLen + " = udiv i64 " + byteLen + ", " + dstElemSize);
                String packed = LlvmRuntimeEmitter.packSlice(fn, basePtr, newLen, "reint");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, targetType);
            }
        };
    }

    @Override
    public LlvmValue visitSizeofExpression(SizeofExpression expr, CodegenContext ctx) {
        SemanticType target = model.getSizeofType(expr)
                .orElseGet(() -> model.getResolvedType(expr.targetType()).orElseThrow());
        long sizeBytes = model.layout().sizeOf(target).orElseThrow();
        return new LlvmValue("i64", Long.toString(sizeBytes), PrimitiveType.ULONG);
    }

    @Override
    public LlvmValue visitNewObjectExpression(NewObjectExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.declareCalloc();

        SemanticType resultType = exprType(expr);
        if (resultType instanceof CompositeSemanticType cls && cls.isClass()) {
            String ptr = fn.nextTemp("new.cls");
            fn.emit(ptr + " = call ptr @calloc(i64 1, i64 " + cls.sizeBytes() + ")");
            ensureVtableDeclared(cls);
            fn.emit("store ptr @" + NameMangler.mangleVtable(cls) + ", ptr " + ptr);

            Optional<FunctionSymbol> ctorOpt = model.getResolvedConstructor(expr);
            if (ctorOpt.isPresent()) {
                List<LlvmValue> args = evalArgs(expr.arguments(), ctx);
                emitInstanceMethodCall(cls, ctorOpt.get(), ptr, args, null, fn);
            } else {
                emitImplicitSuperChainInit(cls, ptr, fn);
            }
            return new LlvmValue("ptr", ptr, cls);
        }

        ManagedRefSemanticType refType = (ManagedRefSemanticType) resultType;
        CompositeSemanticType composite = (CompositeSemanticType) refType.target();
        String ptr = fn.nextTemp("new.obj");
        fn.emit(ptr + " = call ptr @calloc(i64 1, i64 " + composite.sizeBytes() + ")");
        emitValueObjectConstruction(expr, composite, expr.arguments(), ptr, ctx);
        return new LlvmValue("ptr", ptr, refType);
    }

    @Override
    public LlvmValue visitAsmExpression(AsmExpression expr, CodegenContext ctx) {
        throw new UnsupportedOperationException("Inline asm codegen is not implemented yet.");
    }

    @Override
    public LlvmValue visitSwapExpression(SwapExpression expr, CodegenContext ctx) {
        throw new UnsupportedOperationException("swap expression codegen is not implemented yet.");
    }

    @Override
    public LlvmValue visitDummyExpression(DummyExpression expr, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitThisExpression(ThisExpression expr, CodegenContext ctx) {
        if (ctx.currentType.isInterface()) {
            return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, ctx.thisPtr, ctx.currentType);
        }
        if (ctx.currentType.isClass()) {
            return new LlvmValue("ptr", ctx.thisPtr, ctx.currentType);
        }
        if (ctx.currentType.isEnum()) {
            return loadSlot(ctx.thisPtr, ctx.currentType, "this.enum", ctx.fn());
        }
        return new LlvmValue("ptr", ctx.thisPtr, new PointerSemanticType(ctx.currentType));
    }

    @Override
    public LlvmValue visitSuperExpression(SuperExpression expr, CodegenContext ctx) {
        CompositeSemanticType superCls = ctx.currentType.superClass().orElseThrow();
        return new LlvmValue("ptr", ctx.thisPtr, superCls);
    }

    @Override
    public LlvmValue visitAsBindingExpression(AsBindingExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue val = eval(expr.expression(), ctx);
        VariableSymbol sym = model.getPatternBinding(expr).orElseThrow(
                () -> new IllegalStateException("Missing pattern binding for 'as' at " + expr.pos())
        );
        String slot = ctx.localAddresses.computeIfAbsent(
                sym, s -> fn.emitEntryAlloca(LlvmTypeMapper.map(s.type()), sanitizeHint(s.name()))
        );
        fn.emit("store " + val.typed() + ", ptr " + slot);
        return val;
    }

    @Override
    public LlvmValue visitTypeCheckExpression(TypeCheckExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue src = eval(expr.expression(), ctx);
        TypeCheckKind kind = model.getTypeCheckKind(expr).orElseThrow(
                () -> new IllegalStateException("Missing TypeCheckKind for 'is' at " + expr.pos())
        );
        SemanticType targetType = model.getResolvedType(expr.targetType()).orElseThrow();
        VariableSymbol bindingSym = expr.hasBinding() ? model.getPatternBinding(expr).orElseThrow() : null;
        String slot = bindingSym != null
                ? ctx.localAddresses.computeIfAbsent(
                bindingSym, s -> fn.emitEntryAlloca(LlvmTypeMapper.map(s.type()), sanitizeHint(s.name())))
                : null;

        return switch (kind) {
            case ALWAYS_TRUE -> {
                if (slot != null) {
                    LlvmValue conv = convertValue(src, targetType, fn);
                    fn.emit("store " + conv.typed() + ", ptr " + slot);
                }
                yield new LlvmValue("i1", "true", PrimitiveType.BOOLEAN);
            }
            case ALWAYS_FALSE -> new LlvmValue("i1", "false", PrimitiveType.BOOLEAN);
            case NON_NULL_ONLY -> {
                String isNull = emitIsNull(src, fn);
                String matched = fn.nextTemp("is.ok");
                fn.emit(matched + " = xor i1 " + isNull + ", true");
                if (slot != null) {
                    String targetLlvm = LlvmTypeMapper.map(targetType);
                    if (src.semanticType().equals(targetType) || src.llvmType().equals(targetLlvm)) {
                        fn.emit("store " + targetLlvm + " " + src.operand() + ", ptr " + slot);
                    } else {
                        String bindLbl = fn.nextLabel("is.bind");
                        String doneLbl = fn.nextLabel("is.done");
                        fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                        fn.startBlock(bindLbl);
                        LlvmValue conv = convertValue(src, targetType, fn);
                        fn.emit("store " + conv.typed() + ", ptr " + slot);
                        fn.emitTerminator("br label %" + doneLbl);
                        fn.startBlock(doneLbl);
                    }
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case CLASS_CHECK -> {
                CompositeSemanticType targetCls = (CompositeSemanticType) targetType;
                runtime.requireOoIsClass();
                ensureTypeInfoDeclared(targetCls);
                String matched = fn.nextTemp("is.cls");
                fn.emit(matched + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_CLASS_FN
                        + "(ptr " + src.operand() + ", ptr @" + NameMangler.mangleTypeInfo(targetCls) + ")");
                if (slot != null) {
                    fn.emit("store ptr " + src.operand() + ", ptr " + slot);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case OBJ_TO_IFACE_CHECK -> {
                CompositeSemanticType targetIface = (CompositeSemanticType) targetType;
                runtime.requireOoTryObjToIface();
                ensureIfaceIdDeclared(targetIface);
                String itable = fn.nextTemp("is.it");
                String matched = fn.nextTemp("is.ifok");
                fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_TRY_OBJ_TO_IFACE_FN
                        + "(ptr " + src.operand() + ", ptr @" + NameMangler.mangleIfaceId(targetIface) + ")");
                fn.emit(matched + " = icmp ne ptr " + itable + ", null");
                if (slot != null) {
                    String packed = LlvmRuntimeEmitter.packInterface(fn, src.operand(), itable, "is.ifval");
                    fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + slot);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case IFACE_TO_IFACE_CHECK -> {
                CompositeSemanticType targetIface = (CompositeSemanticType) targetType;
                runtime.requireOoTryIfaceToIface();
                ensureIfaceIdDeclared(targetIface);
                String newIt = fn.nextTemp("is.nit");
                String matched = fn.nextTemp("is.i2i");
                fn.emit(newIt + " = call ptr @" + LlvmRuntimeEmitter.OO_TRY_IFACE_TO_IFACE_FN
                        + "(" + src.typed() + ", ptr @" + NameMangler.mangleIfaceId(targetIface) + ")");
                fn.emit(matched + " = icmp ne ptr " + newIt + ", null");
                if (slot != null) {
                    String obj = fn.nextTemp("is.iobj");
                    fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                    String packed = LlvmRuntimeEmitter.packInterface(fn, obj, newIt, "is.ifval");
                    fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + slot);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case IFACE_TO_CLASS_OR_VALUE_CHECK -> {
                CompositeSemanticType targetComp = (CompositeSemanticType) targetType;
                runtime.requireOoIsIfaceInstance();
                ensureTypeInfoDeclared(targetComp);
                String matched = fn.nextTemp("is.ii");
                fn.emit(matched + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_IFACE_INSTANCE_FN
                        + "(" + src.typed() + ", ptr @" + NameMangler.mangleTypeInfo(targetComp) + ")");
                if (slot != null) {
                    String obj = fn.nextTemp("is.obj");
                    fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                    if (targetComp.isClass()) {
                        fn.emit("store ptr " + obj + ", ptr " + slot);
                    } else {
                        String bindLbl = fn.nextLabel("is.unbox");
                        String doneLbl = fn.nextLabel("is.done");
                        fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                        fn.startBlock(bindLbl);
                        LlvmValue unboxed = loadSlot(obj, targetComp, "is.val", fn);
                        fn.emit("store " + unboxed.typed() + ", ptr " + slot);
                        fn.emitTerminator("br label %" + doneLbl);
                        fn.startBlock(doneLbl);
                    }
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
        };
    }

    @Override
    public LlvmValue visitHasCheckExpression(HasCheckExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = model.getHasResolution(expr).orElseThrow(
                () -> new IllegalStateException("Missing HasResolution for 'has' at " + expr.pos())
        );
        SemanticType attrType = model.getResolvedType(expr.attributeType()).orElseThrow();
        VariableSymbol bindingSym = expr.hasBinding() ? model.getPatternBinding(expr).orElseThrow() : null;
        String bindingSlot = bindingSym != null
                ? ctx.localAddresses.computeIfAbsent(
                bindingSym, s -> fn.emitEntryAlloca(LlvmTypeMapper.map(s.type()), sanitizeHint(s.name())))
                : null;
        HasSetBinding hsBinding = (expr.writable() && expr.hasBinding())
                ? model.getHasSetBinding(expr).orElse(null)
                : null;

        if (res.kind() == HasResolution.Kind.ALWAYS_FALSE) {
            eval(expr.expression(), ctx);
            return new LlvmValue("i1", "false", PrimitiveType.BOOLEAN);
        }

        if (res.kind() != HasResolution.Kind.DYNAMIC) {
            return emitStaticHasCheck(expr, res, attrType, bindingSlot, hsBinding, ctx);
        }

        return emitDynamicHasCheck(expr, attrType, bindingSlot, hsBinding, ctx);
    }

    // ==================== Unused Visitor Methods ====================

    @Override public LlvmValue visitSimpleType(SimpleType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitParameterizedType(ParameterizedType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitPointerType(PointerType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitArrayType(ArrayType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitFunctionType(FunctionType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitManagedReferenceType(ManagedReferenceType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitWildcardType(WildcardType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitStructDeclarationStatement(StructDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitUnionDeclarationStatement(UnionDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitClassDeclarationStatement(ClassDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitInterfaceDeclarationStatement(InterfaceDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitAnnotationDeclarationStatement(AnnotationDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitEnumDeclarationStatement(EnumDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitDummyDeclarationStatement(DummyDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitConstructorDeclarationStatement(ConstructorDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitPropertyDeclarationStatement(PropertyDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitImportDeclarationStatement(ImportDeclarationStatement stmt, CodegenContext ctx) { return LlvmValue.VOID; }



    // ==================== Initializers, Static/Dynamic Dummy & Destructuring Codegen ====================

    @Override
    public LlvmValue visitInitializerExpression(InitializerExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticModel.InitializerPlan plan = model.getInitializerPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing InitializerPlan at " + expr.pos())
        );
        CompositeSemanticType target = plan.targetType();
        String llvmType = target.llvmTypeName();
        String slot = fn.emitEntryAlloca(llvmType, "init." + sanitizeHint(target.name()));
        fn.emit("store " + llvmType + " zeroinitializer, ptr " + slot);
        if (target.hasInstanceFieldInitializers()) {
            emitFieldInitializerCall(target, slot, fn);
        }
        for (var entry : plan.fieldValues().entrySet()) {
            FieldSymbol field = entry.getKey();
            Expression valExpr = entry.getValue();
            String fieldPtr = emitFieldPtr(slot, target, field, fn);
            storeInitializedSlot(valExpr, field.type(), fieldPtr, target.isPacked(), ctx);
        }
        return loadSlot(slot, target, target.name(), fn);
    }

    @Override
    public LlvmValue visitDummyLiteralExpression(DummyLiteralExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticModel.DummyLiteralPlan plan = model.getDummyLiteralPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing DummyLiteralPlan at " + expr.pos())
        );
        SemanticType targetType = plan.targetType();

        // 1. Static dummy literal
        if (targetType instanceof CompositeSemanticType comp && comp.isDummy()) {
            String llvmType = comp.llvmTypeName();
            String slot = fn.emitEntryAlloca(llvmType, "dinit." + sanitizeHint(comp.name()));
            fn.emit("store " + llvmType + " zeroinitializer, ptr " + slot);
            if (comp.hasInstanceFieldInitializers()) {
                emitFieldInitializerCall(comp, slot, fn);
            }
            for (SemanticModel.DummyLiteralPlan.DummyFieldPlan fp : plan.fields()) {
                if (fp.staticField() != null && fp.value() != null) {
                    String fPtr = emitFieldPtr(slot, comp, fp.staticField(), fn);
                    storeInitializedSlot(fp.value(), fp.staticField().type(), fPtr, comp.isPacked(), ctx);
                }
            }
            return loadSlot(slot, comp, comp.name(), fn);
        }

        // 2. Structural dummy literal
        if (targetType instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            String slot = fn.emitEntryAlloca(sdLlvm, "sdinit");
            fn.emit("store " + sdLlvm + " zeroinitializer, ptr " + slot);
            Map<String, SemanticModel.DummyLiteralPlan.DummyFieldPlan> byName = new LinkedHashMap<>();
            for (var fp : plan.fields()) {
                byName.put(fp.name(), fp);
            }
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec spec = sd.fields().get(i);
                var fp = byName.get(spec.name());
                if (fp != null && fp.value() != null) {
                    String fPtr = fn.nextTemp("sdf." + sanitizeHint(spec.name()));
                    fn.emit(fPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                    storeInitializedSlot(fp.value(), spec.type(), fPtr, false, ctx);
                }
            }
            return loadSlot(slot, sd, "sd", fn);
        }

        // 3. Dynamic dummy literal
        runtime.requireDummyRuntime();
        String d = fn.nextTemp("dnew");
        fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
        for (SemanticModel.DummyLiteralPlan.DummyFieldPlan fp : plan.fields()) {
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(fp.name()), fn);
            LlvmValue boxed;
            if (fp.value() == null) {
                LlvmValue zeroVal = new LlvmValue(LlvmTypeMapper.map(fp.fieldType()), LlvmTypeMapper.zeroValue(fp.fieldType()), fp.fieldType());
                boxed = emitBoxDynamicValue(zeroVal, fp.fieldType(), fn);
            } else if (model.isZeroInitialized(fp.value())) {
                LlvmValue zeroVal = new LlvmValue(LlvmTypeMapper.map(fp.fieldType()), LlvmTypeMapper.zeroValue(fp.fieldType()), fp.fieldType());
                boxed = emitBoxDynamicValue(zeroVal, fp.fieldType(), fn);
            } else {
                LlvmValue rawVal = eval(fp.value(), ctx);
                LlvmValue typedVal = convertValue(rawVal, fp.fieldType(), fn);
                boxed = emitBoxDynamicValue(typedVal, fp.fieldType(), fn);
            }
            fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_SET_FN + "(ptr " + d + ", " + keyStr.typed() + ", " + boxed.typed() + ")");
        }
        return new LlvmValue("ptr", d, DummySemanticType.INSTANCE);
    }

    private void emitDestructurePrologue(
            SemanticModel.DestructureBinding binding,
            String paramArgOperand,
            String paramSlotPtr,
            Map<VariableSymbol, String> locals,
            FunctionBuilder fn
    ) {
        SemanticType paramType = binding.paramType();
        if (paramType instanceof CompositeSemanticType comp && (comp.isDummy() || comp.isStruct())) {
            for (var fb : binding.fields()) {
                String locLlvm = LlvmTypeMapper.map(fb.fieldType());
                String locSlot = fn.emitEntryAlloca(locLlvm, sanitizeHint(fb.fieldName()));
                locals.put(fb.localSymbol(), locSlot);
                String fPtr = emitFieldPtr(paramSlotPtr, comp, fb.staticField(), fn);
                LlvmValue loaded = loadSlot(fPtr, fb.staticField().type(), fb.fieldName(), comp.isPacked(), fn);
                LlvmValue conv = convertValue(loaded, fb.fieldType(), fn);
                fn.emit("store " + locLlvm + " " + conv.operand() + ", ptr " + locSlot);
            }
            return;
        }
        if (paramType instanceof StructuralDummyType sd) {
            String sdLlvm = LlvmTypeMapper.map(sd);
            for (int i = 0; i < binding.fields().size(); i++) {
                var fb = binding.fields().get(i);
                String locLlvm = LlvmTypeMapper.map(fb.fieldType());
                String locSlot = fn.emitEntryAlloca(locLlvm, sanitizeHint(fb.fieldName()));
                locals.put(fb.localSymbol(), locSlot);
                String extracted = fn.nextTemp("ds." + sanitizeHint(fb.fieldName()));
                fn.emit(extracted + " = extractvalue " + sdLlvm + " " + paramArgOperand + ", " + i);
                fn.emit("store " + locLlvm + " " + extracted + ", ptr " + locSlot);
            }
            return;
        }
        // Dynamic dummy (dummy { ... } or untyped { x, y })
        runtime.requireDummyRuntime();
        for (var fb : binding.fields()) {
            String locLlvm = LlvmTypeMapper.map(fb.fieldType());
            String locSlot = fn.emitEntryAlloca(locLlvm, sanitizeHint(fb.fieldName()));
            locals.put(fb.localSymbol(), locSlot);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(fb.fieldName()), fn);
            String rawDyn = fn.nextTemp("dd." + sanitizeHint(fb.fieldName()));
            fn.emit(rawDyn + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + paramArgOperand + ", " + keyStr.typed() + ")");
            LlvmValue dynVal = new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, rawDyn, DynamicValueType.INSTANCE);
            LlvmValue finalVal = fb.fieldType() == DynamicValueType.INSTANCE
                    ? dynVal
                    : emitUnboxDynamicValue(dynVal, fb.fieldType(), false, fn);
            fn.emit("store " + locLlvm + " " + finalVal.operand() + ", ptr " + locSlot);
        }
    }

    private LlvmValue emitDynamicDummyFieldAssignment(
            AssignmentExpression expr,
            MemberAccessExpression mem,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireDummyRuntime();
        ResolvedMember member = model.getResolvedMember(mem).orElseThrow();
        LlvmValue obj = eval(mem.object(), ctx);
        LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
        LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(member.name()), fn);
        LlvmValue rhs = eval(expr.value(), ctx);
        LlvmValue boxed = emitBoxDynamicValue(rhs, rhs.semanticType(), fn);
        fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                + "(ptr " + recv.operand() + ", " + keyStr.typed() + ", " + boxed.typed() + ")");
        return boxed;
    }

    private LlvmValue emitDynamicDummyFieldCall(
            LlvmValue calleeDynVal,
            FunctionSemanticType callSig,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        runtime.declareAbort();
        runtime.declareDummyTypes();
        String tag = fn.nextTemp("dfc.tag");
        String lo = fn.nextTemp("dfc.lo");
        String hi = fn.nextTemp("dfc.hi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 0");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + calleeDynVal.operand() + ", 3");

        String rawFnLbl = fn.nextLabel("dfc.raw");
        String delLbl = fn.nextLabel("dfc.del");
        String trapLbl = fn.nextLabel("dfc.trap");
        String doneLbl = fn.nextLabel("dfc.done");
        fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                + " [ i32 8, label %" + rawFnLbl + " i32 9, label %" + delLbl + " ]");

        SemanticType retType = callSig.returnType();
        String retLlvm = LlvmTypeMapper.map(retType);
        String resSlot = retType.isVoid() ? null : fn.emitEntryAlloca(retLlvm, "dfc.res");

        // Raw function pointer (tag 8)
        fn.startBlock(rawFnLbl);
        String rawPtr = fn.nextTemp("dfc.rp");
        String rpNull = fn.nextTemp("dfc.rpn");
        String rawCallLbl = fn.nextLabel("dfc.rcall");
        fn.emit(rawPtr + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(rpNull + " = icmp eq ptr " + rawPtr + ", null");
        fn.emitTerminator("br i1 " + rpNull + ", label %" + trapLbl + ", label %" + rawCallLbl);

        fn.startBlock(rawCallLbl);
        LlvmValue rawRes = emitIndirectPointerCall(rawPtr, retType, args, "dfcr", fn);
        if (resSlot != null) {
            fn.emit("store " + retLlvm + " " + rawRes.operand() + ", ptr " + resSlot);
        }
        fn.emitTerminator("br label %" + doneLbl);

        // Managed delegate (tag 9)
        fn.startBlock(delLbl);
        String dFnPtr = fn.nextTemp("dfc.dp");
        String dEnvPtr = fn.nextTemp("dfc.ep");
        String dpNull = fn.nextTemp("dfc.dpn");
        String delCallLbl = fn.nextLabel("dfc.dcall");
        fn.emit(dFnPtr + " = inttoptr i64 " + lo + " to ptr");
        fn.emit(dEnvPtr + " = inttoptr i64 " + hi + " to ptr");
        fn.emit(dpNull + " = icmp eq ptr " + dFnPtr + ", null");
        fn.emitTerminator("br i1 " + dpNull + ", label %" + trapLbl + ", label %" + delCallLbl);

        fn.startBlock(delCallLbl);
        List<LlvmValue> delArgs = new ArrayList<>(1 + args.size());
        delArgs.add(new LlvmValue("ptr", dEnvPtr, TypeCompatibility.VOID_POINTER_TYPE));
        delArgs.addAll(args);
        LlvmValue delRes = emitIndirectPointerCall(dFnPtr, retType, delArgs, "dfcd", fn);
        if (resSlot != null) {
            fn.emit("store " + retLlvm + " " + delRes.operand() + ", ptr " + resSlot);
        }
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(doneLbl);
        return resSlot == null ? LlvmValue.VOID : loadSlot(resSlot, retType, "dfc.val", fn);
    }

    private void emitStaticDummyDescriptor(CompositeSemanticType owner) {
        runtime.declareDummyTypes();
        boolean isPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
        boolean isLinkonce = isLinkonceType(owner);
        List<FieldSymbol> fields = owner.instanceFields();

        String metaRaw = NameMangler.mangleDummyMetaArray(owner);
        String namesRaw = NameMangler.mangleDummyNamesArray(owner);
        String descRaw = NameMangler.mangleDummyDesc(owner);

        if (fields.isEmpty()) {
            addGlobalDef(descRaw, isLinkonce, isPrivate,
                    "constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " { i64 0, ptr null, ptr null }");
            return;
        }

        List<String> metaEntries = new ArrayList<>(fields.size());
        List<String> nameEntries = new ArrayList<>(fields.size());
        for (FieldSymbol f : fields) {
            StringGlobal fNameStr = module.internString(f.name());
            StringGlobal fTypeStr = module.internString(f.type().displayName());
            int staticTag = staticDummyFieldTag(f.type());
            String nameSliceLit = LlvmTypeMapper.SLICE_LLVM_TYPE + " { ptr " + fNameStr.globalName()
                    + ", i64 " + fNameStr.utf8ByteLength() + " }";
            nameEntries.add(nameSliceLit);
            metaEntries.add(LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + " { "
                    + nameSliceLit + ", ptr " + fTypeStr.globalName()
                    + ", i64 " + f.byteOffset()
                    + ", i32 " + staticTag + " }");
        }

        addGlobalDef(metaRaw, isLinkonce, isPrivate,
                "constant [" + fields.size() + " x " + LlvmTypeMapper.STATIC_DUMMY_FIELD_LLVM_TYPE + "] [ "
                        + String.join(", ", metaEntries) + " ]");
        addGlobalDef(namesRaw, isLinkonce, isPrivate,
                "constant [" + fields.size() + " x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "] [ "
                        + String.join(", ", nameEntries) + " ]");
        addGlobalDef(descRaw, isLinkonce, isPrivate,
                "constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE + " { i64 " + fields.size()
                        + ", ptr @" + metaRaw + ", ptr @" + namesRaw + " }");
    }

    private void ensureStaticDummyDescriptorDeclared(CompositeSemanticType owner) {
        runtime.declareDummyTypes();
        if (isDefinedInThisModule(owner)) {
            return;
        }
        String descName = "@" + NameMangler.mangleDummyDesc(owner);
        module.declareExtern(descName, descName + " = external constant " + LlvmTypeMapper.STATIC_DUMMY_DESC_LLVM_TYPE);
        if (!owner.instanceFields().isEmpty()) {
            String namesName = "@" + NameMangler.mangleDummyNamesArray(owner);
            module.declareExtern(namesName, namesName + " = external constant ["
                    + owner.instanceFields().size() + " x " + LlvmTypeMapper.SLICE_LLVM_TYPE + "]");
        }
    }

    private static int staticDummyFieldTag(SemanticType type) {
        return switch (type) {
            case PrimitiveType p -> switch (p) {
                case BYTE -> 101;
                case SHORT -> 102;
                case INT -> 103;
                case LONG -> 104;
                case CENT -> 105;
                case UBYTE -> 201;
                case USHORT -> 202;
                case UINT -> 203;
                case ULONG -> 204;
                case UCENT -> 205;
                case HALF -> 301;
                case BHALF -> 302;
                case FLOAT -> 303;
                case DOUBLE -> 304;
                case DECIMAL -> 305;
                case BOOLEAN -> 5;
                case CHAR -> 6;
                case VOID -> 0;
            };
            case StringSemanticType _ -> 7;
            case PointerSemanticType _, FunctionSemanticType _, DummySemanticType _, ObjectSemanticType _ -> 8;
            case ManagedRefSemanticType r -> r.target() instanceof FunctionSemanticType ? 9 : 8;
            case SliceSemanticType _ -> 9;
            case CompositeSemanticType c -> switch (c.kind()) {
                case CLASS -> 8;
                case INTERFACE -> 9;
                case ENUM -> staticDummyFieldTag(c.enumBackingType());
                default -> 10;
            };
            default -> 0;
        };
    }

    private LlvmValue emitPromoteStaticDummyToDynamic(LlvmValue val, CompositeSemanticType sc, FunctionBuilder fn) {
        runtime.requireDummyRuntime();
        String d = fn.nextTemp("dprom");
        fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
        for (FieldSymbol field : sc.instanceFields()) {
            String fLlvm = LlvmTypeMapper.map(field.type());
            String fv = fn.nextTemp("dpf");
            fn.emit(fv + " = extractvalue " + sc.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
            LlvmValue boxed = emitBoxDynamicValue(new LlvmValue(fLlvm, fv, field.type()), field.type(), fn);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(field.name()), fn);
            fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_SET_FN + "(ptr " + d + ", " + keyStr.typed() + ", " + boxed.typed() + ")");
        }
        return new LlvmValue("ptr", d, DummySemanticType.INSTANCE);
    }

    private LlvmValue emitConvertToStructuralDummy(LlvmValue val, StructuralDummyType sd, FunctionBuilder fn) {
        String sdLlvm = LlvmTypeMapper.map(sd);
        String slot = fn.emitEntryAlloca(sdLlvm, "sdconv");
        fn.emit("store " + sdLlvm + " zeroinitializer, ptr " + slot);

        if (val.semanticType() instanceof CompositeSemanticType sc && (sc.isDummy() || sc.isStruct())) {
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec req = sd.fields().get(i);
                FieldSymbol srcField = sc.resolveField(req.name()).orElseThrow();
                String srcLlvm = LlvmTypeMapper.map(srcField.type());
                String fv = fn.nextTemp("sdc.f");
                fn.emit(fv + " = extractvalue " + sc.llvmTypeName() + " " + val.operand() + ", " + srcField.fieldIndex());
                LlvmValue conv = convertValue(new LlvmValue(srcLlvm, fv, srcField.type()), req.type(), fn);
                String dstPtr = fn.nextTemp("sdc.p");
                fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                fn.emit("store " + conv.typed() + ", ptr " + dstPtr);
            }
            return loadSlot(slot, sd, "sd", fn);
        }

        if (val.semanticType() instanceof StructuralDummyType srcSd) {
            String srcLlvm = LlvmTypeMapper.map(srcSd);
            for (int i = 0; i < sd.fields().size(); i++) {
                StructuralDummyType.FieldSpec req = sd.fields().get(i);
                int srcIdx = -1;
                SemanticType srcFieldType = null;
                for (int j = 0; j < srcSd.fields().size(); j++) {
                    if (srcSd.fields().get(j).name().equals(req.name())) {
                        srcIdx = j;
                        srcFieldType = srcSd.fields().get(j).type();
                        break;
                    }
                }
                String fv = fn.nextTemp("sdc.f");
                fn.emit(fv + " = extractvalue " + srcLlvm + " " + val.operand() + ", " + srcIdx);
                LlvmValue conv = convertValue(new LlvmValue(LlvmTypeMapper.map(srcFieldType), fv, srcFieldType), req.type(), fn);
                String dstPtr = fn.nextTemp("sdc.p");
                fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
                fn.emit("store " + conv.typed() + ", ptr " + dstPtr);
            }
            return loadSlot(slot, sd, "sd", fn);
        }

        // Dynamic dummy -> StructuralDummyType (runtime checked per field)
        runtime.requireDummyRuntime();
        for (int i = 0; i < sd.fields().size(); i++) {
            StructuralDummyType.FieldSpec req = sd.fields().get(i);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(req.name()), fn);
            String raw = fn.nextTemp("sdd.g");
            fn.emit(raw + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + val.operand() + ", " + keyStr.typed() + ")");
            LlvmValue unboxed = emitUnboxDynamicValue(
                    new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, raw, DynamicValueType.INSTANCE), req.type(), false, fn
            );
            String dstPtr = fn.nextTemp("sdd.p");
            fn.emit(dstPtr + " = getelementptr " + sdLlvm + ", ptr " + slot + ", i32 0, i32 " + i);
            fn.emit("store " + unboxed.typed() + ", ptr " + dstPtr);
        }
        return loadSlot(slot, sd, "sd", fn);
    }

    private LlvmValue emitBoxDynamicValue(LlvmValue val, SemanticType type, FunctionBuilder fn) {
        runtime.declareDummyTypes();
        if (type == DynamicValueType.INSTANCE) {
            return val;
        }
        if (type == NullType.INSTANCE) {
            StringGlobal nul = module.internString("null");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, packDynValIr(fn, 0, nul.globalName(), "0", "0"), DynamicValueType.INSTANCE);
        }
        StringGlobal typeName = module.internString(type.displayName());
        if (type instanceof PrimitiveType p) {
            if (p.isInteger()) {
                boolean signed = p.isSignedInteger();
                String v128 = val.operand();
                if (LlvmTypeMapper.intBitWidth(p) < 128) {
                    v128 = fn.nextTemp("b128");
                    fn.emit(v128 + " = " + (signed ? "sext " : "zext ") + val.typed() + " to i128");
                }
                String lo = fn.nextTemp("blo"), hi128 = fn.nextTemp("bhi128"), hi = fn.nextTemp("bhi");
                fn.emit(lo + " = trunc i128 " + v128 + " to i64");
                fn.emit(hi128 + " = lshr i128 " + v128 + ", 64");
                fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, signed ? 1 : 2, typeName.globalName(), lo, hi), DynamicValueType.INSTANCE);
            }
            if (p == PrimitiveType.DECIMAL) {
                String b128 = fn.nextTemp("bq128"), lo = fn.nextTemp("bqlo"), hi128 = fn.nextTemp("bqhi128"), hi = fn.nextTemp("bqhi");
                fn.emit(b128 + " = bitcast fp128 " + val.operand() + " to i128");
                fn.emit(lo + " = trunc i128 " + b128 + " to i64");
                fn.emit(hi128 + " = lshr i128 " + b128 + ", 64");
                fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 4, typeName.globalName(), lo, hi), DynamicValueType.INSTANCE);
            }
            if (p.isFloating()) {
                LlvmValue d = convertValue(val, PrimitiveType.DOUBLE, fn);
                String bits = fn.nextTemp("bfb");
                fn.emit(bits + " = bitcast double " + d.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 3, typeName.globalName(), bits, "0"), DynamicValueType.INSTANCE);
            }
            if (p.isBoolean()) {
                String lo = fn.nextTemp("bbool");
                fn.emit(lo + " = zext i1 " + val.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 5, typeName.globalName(), lo, "0"), DynamicValueType.INSTANCE);
            }
            if (p.isChar()) {
                String lo = fn.nextTemp("bchr");
                fn.emit(lo + " = zext i32 " + val.operand() + " to i64");
                return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                        packDynValIr(fn, 6, typeName.globalName(), lo, "0"), DynamicValueType.INSTANCE);
            }
        }
        if (type == StringSemanticType.INSTANCE) {
            String sp = fn.nextTemp("bsp"), sl = fn.nextTemp("bsl"), spi = fn.nextTemp("bspi");
            fn.emit(sp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(sl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(spi + " = ptrtoint ptr " + sp + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 7, typeName.globalName(), spi, sl), DynamicValueType.INSTANCE);
        }
        if ("ptr".equals(val.llvmType())) {
            String pi = fn.nextTemp("bpi");
            fn.emit(pi + " = ptrtoint ptr " + val.operand() + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 8, typeName.globalName(), pi, "0"), DynamicValueType.INSTANCE);
        }
        if (LlvmTypeMapper.SLICE_LLVM_TYPE.equals(val.llvmType())) {
            String p = fn.nextTemp("bfp"), l = fn.nextTemp("bfl"), pi = fn.nextTemp("bfpi");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(l + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 9, typeName.globalName(), pi, l), DynamicValueType.INSTANCE);
        }
        if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(val.llvmType())) {
            String p0 = fn.nextTemp("bp0"), p1 = fn.nextTemp("bp1"), i0 = fn.nextTemp("bi0"), i1 = fn.nextTemp("bi1");
            fn.emit(p0 + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(p1 + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(i0 + " = ptrtoint ptr " + p0 + " to i64");
            fn.emit(i1 + " = ptrtoint ptr " + p1 + " to i64");
            return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                    packDynValIr(fn, 9, typeName.globalName(), i0, i1), DynamicValueType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp && comp.isEnum()) {
            return emitBoxDynamicValue(new LlvmValue(val.llvmType(), val.operand(), comp.enumBackingType()), comp.enumBackingType(), fn);
        }
        // Box arbitrary value composite (struct/union/static dummy) on heap
        runtime.declareMalloc();
        long sz = model.layout().sizeOf(type).orElse(8L);
        String heapPtr = fn.nextTemp("bcomp");
        String pi = fn.nextTemp("bcpi");
        fn.emit(heapPtr + " = call ptr @malloc(i64 " + sz + ")");
        fn.emit("store " + val.typed() + ", ptr " + heapPtr);
        fn.emit(pi + " = ptrtoint ptr " + heapPtr + " to i64");
        return new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE,
                packDynValIr(fn, 10, typeName.globalName(), pi, Long.toString(sz)), DynamicValueType.INSTANCE);
    }

    private static String packDynValIr(FunctionBuilder fn, int tag, String typeNamePtr, String lo, String hi) {
        String d0 = fn.nextTemp("dv0"), d1 = fn.nextTemp("dv1"), d2 = fn.nextTemp("dv2"), d3 = fn.nextTemp("dv");
        fn.emit(d0 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " undef, i32 " + tag + ", 0");
        fn.emit(d1 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d0 + ", ptr " + typeNamePtr + ", 1");
        fn.emit(d2 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d1 + ", i64 " + lo + ", 2");
        fn.emit(d3 + " = insertvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + d2 + ", i64 " + hi + ", 3");
        return d3;
    }

    private LlvmValue emitUnboxDynamicValue(LlvmValue dynVal, SemanticType targetType, boolean explicitCast, FunctionBuilder fn) {
        runtime.declareAbort();
        runtime.declareDummyTypes();
        if (targetType == DynamicValueType.INSTANCE) {
            return dynVal;
        }
        String dstLlvm = LlvmTypeMapper.map(targetType);
        String resSlot = fn.emitEntryAlloca(dstLlvm, "ubx");

        String tag = fn.nextTemp("utag");
        String tn = fn.nextTemp("utn");
        String lo = fn.nextTemp("ulo");
        String hi = fn.nextTemp("uhi");
        fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 0");
        fn.emit(tn + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 1");
        fn.emit(lo + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 2");
        fn.emit(hi + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + dynVal.operand() + ", 3");

        String missingLbl = fn.nextLabel("ubx.miss");
        String presentLbl = fn.nextLabel("ubx.pres");
        String trapLbl = fn.nextLabel("ubx.trap");
        String doneLbl = fn.nextLabel("ubx.done");

        String isMiss = fn.nextTemp("umiss");
        fn.emit(isMiss + " = icmp eq i32 " + tag + ", 0");
        fn.emitTerminator("br i1 " + isMiss + ", label %" + missingLbl + ", label %" + presentLbl);

        // Missing / null handling: explicit cast or nullable target -> zero value; strict non-nullable -> trap (CastException)
        fn.startBlock(missingLbl);
        if (explicitCast || targetType.isNullable()) {
            fn.emit("store " + dstLlvm + " " + LlvmTypeMapper.zeroValue(targetType) + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            fn.emitTerminator("br label %" + trapLbl);
        }

        fn.startBlock(presentLbl);
        if (targetType instanceof PrimitiveType tp) {
            if (tp.isInteger()) {
                String intLbl = fn.nextLabel("ubx.int");
                String flLbl = fn.nextLabel("ubx.fl");
                String decLbl = fn.nextLabel("ubx.dec");
                String chrLbl = fn.nextLabel("ubx.chr");
                if (explicitCast) {
                    fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                            + " [ i32 1, label %" + intLbl + " i32 2, label %" + intLbl
                            + " i32 3, label %" + flLbl + " i32 4, label %" + decLbl + " i32 6, label %" + chrLbl + " ]");
                } else {
                    fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                            + " [ i32 1, label %" + intLbl + " i32 2, label %" + intLbl + " ]");
                }

                fn.startBlock(intLbl);
                String wLo = fn.nextTemp("wlo"), wHi = fn.nextTemp("whi"), wHiSh = fn.nextTemp("whis"), w128 = fn.nextTemp("w128");
                fn.emit(wLo + " = zext i64 " + lo + " to i128");
                fn.emit(wHi + " = zext i64 " + hi + " to i128");
                fn.emit(wHiSh + " = shl i128 " + wHi + ", 64");
                fn.emit(w128 + " = or i128 " + wHiSh + ", " + wLo);
                LlvmValue convI = convertValue(new LlvmValue("i128", w128, tp.isSignedInteger() ? PrimitiveType.CENT : PrimitiveType.UCENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convI.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                if (explicitCast) {
                    fn.startBlock(flLbl);
                    String dv = fn.nextTemp("udv");
                    fn.emit(dv + " = bitcast i64 " + lo + " to double");
                    LlvmValue convF = convertValue(new LlvmValue("double", dv, PrimitiveType.DOUBLE), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convF.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(decLbl);
                    String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv");
                    fn.emit(qLo + " = zext i64 " + lo + " to i128");
                    fn.emit(qHi + " = zext i64 " + hi + " to i128");
                    fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
                    fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
                    fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
                    LlvmValue convQ = convertValue(new LlvmValue("fp128", qv, PrimitiveType.DECIMAL), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convQ.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(chrLbl);
                    String c32 = fn.nextTemp("uc32");
                    fn.emit(c32 + " = trunc i64 " + lo + " to i32");
                    LlvmValue convC = convertValue(new LlvmValue("i32", c32, PrimitiveType.CHAR), tp, fn);
                    fn.emit("store " + dstLlvm + " " + convC.operand() + ", ptr " + resSlot);
                    fn.emitTerminator("br label %" + doneLbl);
                }
            } else if (tp.isFloating()) {
                String flLbl = fn.nextLabel("ubx.fl");
                String decLbl = fn.nextLabel("ubx.dec");
                String siLbl = fn.nextLabel("ubx.si");
                String uiLbl = fn.nextLabel("ubx.ui");
                fn.emitTerminator("switch i32 " + tag + ", label %" + trapLbl
                        + " [ i32 3, label %" + flLbl + " i32 4, label %" + decLbl
                        + " i32 1, label %" + siLbl + " i32 2, label %" + uiLbl + " ]");

                fn.startBlock(flLbl);
                String dv = fn.nextTemp("udv");
                fn.emit(dv + " = bitcast i64 " + lo + " to double");
                LlvmValue convF = convertValue(new LlvmValue("double", dv, PrimitiveType.DOUBLE), tp, fn);
                fn.emit("store " + dstLlvm + " " + convF.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(decLbl);
                String qLo = fn.nextTemp("qlo"), qHi = fn.nextTemp("qhi"), qHiSh = fn.nextTemp("qhis"), q128 = fn.nextTemp("q128"), qv = fn.nextTemp("qv");
                fn.emit(qLo + " = zext i64 " + lo + " to i128");
                fn.emit(qHi + " = zext i64 " + hi + " to i128");
                fn.emit(qHiSh + " = shl i128 " + qHi + ", 64");
                fn.emit(q128 + " = or i128 " + qHiSh + ", " + qLo);
                fn.emit(qv + " = bitcast i128 " + q128 + " to fp128");
                LlvmValue convQ = convertValue(new LlvmValue("fp128", qv, PrimitiveType.DECIMAL), tp, fn);
                fn.emit("store " + dstLlvm + " " + convQ.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(siLbl);
                String sLo = fn.nextTemp("slo"), sHi = fn.nextTemp("shi"), sHiSh = fn.nextTemp("shis"), s128 = fn.nextTemp("s128");
                fn.emit(sLo + " = zext i64 " + lo + " to i128");
                fn.emit(sHi + " = zext i64 " + hi + " to i128");
                fn.emit(sHiSh + " = shl i128 " + sHi + ", 64");
                fn.emit(s128 + " = or i128 " + sHiSh + ", " + sLo);
                LlvmValue convS = convertValue(new LlvmValue("i128", s128, PrimitiveType.CENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convS.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(uiLbl);
                String uLo = fn.nextTemp("ulo"), uHi = fn.nextTemp("uhi"), uHiSh = fn.nextTemp("uhis"), u128 = fn.nextTemp("u128");
                fn.emit(uLo + " = zext i64 " + lo + " to i128");
                fn.emit(uHi + " = zext i64 " + hi + " to i128");
                fn.emit(uHiSh + " = shl i128 " + uHi + ", 64");
                fn.emit(u128 + " = or i128 " + uHiSh + ", " + uLo);
                LlvmValue convU = convertValue(new LlvmValue("i128", u128, PrimitiveType.UCENT), tp, fn);
                fn.emit("store " + dstLlvm + " " + convU.operand() + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else if (tp.isBoolean()) {
                String okLbl = fn.nextLabel("ubx.bool");
                String ok = fn.nextTemp("ubok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 5");
                fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
                fn.startBlock(okLbl);
                String bv = fn.nextTemp("ubv");
                fn.emit(bv + " = icmp ne i64 " + lo + ", 0");
                fn.emit("store i1 " + bv + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else if (tp.isChar()) {
                String okLbl = fn.nextLabel("ubx.chr");
                String ok = fn.nextTemp("ucok");
                fn.emit(ok + " = icmp eq i32 " + tag + ", 6");
                fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
                fn.startBlock(okLbl);
                String cv = fn.nextTemp("ucv");
                fn.emit(cv + " = trunc i64 " + lo + " to i32");
                fn.emit("store i32 " + cv + ", ptr " + resSlot);
                fn.emitTerminator("br label %" + doneLbl);
            } else {
                fn.emitTerminator("br label %" + trapLbl);
            }
        } else if (targetType == StringSemanticType.INSTANCE) {
            String okLbl = fn.nextLabel("ubx.str");
            String ok = fn.nextTemp("usok");
            fn.emit(ok + " = icmp eq i32 " + tag + ", 7");
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String sp = fn.nextTemp("usp");
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            String packed = LlvmRuntimeEmitter.packSlice(fn, sp, hi, "us");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else if ("ptr".equals(dstLlvm)) {
            String okLbl = fn.nextLabel("ubx.ptr");
            String ok = fn.nextTemp("upok");
            fn.emit(ok + " = icmp eq i32 " + tag + ", 8");
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String pv = fn.nextTemp("upv");
            fn.emit(pv + " = inttoptr i64 " + lo + " to ptr");
            fn.emit("store ptr " + pv + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else if (LlvmTypeMapper.SLICE_LLVM_TYPE.equals(dstLlvm)) {
            String okLbl = fn.nextLabel("ubx.sl");
            String ok = fn.nextTemp("uslok");
            fn.emit(ok + " = icmp eq i32 " + tag + ", 9");
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String sp = fn.nextTemp("uslp");
            fn.emit(sp + " = inttoptr i64 " + lo + " to ptr");
            String packed = LlvmRuntimeEmitter.packSlice(fn, sp, hi, "usl");
            fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(dstLlvm)) {
            String okLbl = fn.nextLabel("ubx.if");
            String ok = fn.nextTemp("uifok");
            fn.emit(ok + " = icmp eq i32 " + tag + ", 9");
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String p0 = fn.nextTemp("uip0"), p1 = fn.nextTemp("uip1");
            fn.emit(p0 + " = inttoptr i64 " + lo + " to ptr");
            fn.emit(p1 + " = inttoptr i64 " + hi + " to ptr");
            String packed = LlvmRuntimeEmitter.packInterface(fn, p0, p1, "uif");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        } else {
            // Composite value type (tag 10, verified by typeName)
            runtime.requireCstrEq();
            StringGlobal expTn = module.internString(targetType.displayName());
            String isT10 = fn.nextTemp("ut10"), sameTn = fn.nextTemp("ustn"), ok = fn.nextTemp("ucok");
            String okLbl = fn.nextLabel("ubx.comp");
            fn.emit(isT10 + " = icmp eq i32 " + tag + ", 10");
            fn.emit(sameTn + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + tn + ", ptr " + expTn.globalName() + ")");
            fn.emit(ok + " = and i1 " + isT10 + ", " + sameTn);
            fn.emitTerminator("br i1 " + ok + ", label %" + okLbl + ", label %" + trapLbl);
            fn.startBlock(okLbl);
            String cp = fn.nextTemp("ucp");
            fn.emit(cp + " = inttoptr i64 " + lo + " to ptr");
            LlvmValue loaded = loadSlot(cp, targetType, "ucval", fn);
            fn.emit("store " + dstLlvm + " " + loaded.operand() + ", ptr " + resSlot);
            fn.emitTerminator("br label %" + doneLbl);
        }

        fn.startBlock(trapLbl);
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");

        fn.startBlock(doneLbl);
        return loadSlot(resSlot, targetType, "ubx.res", fn);
    }

    // ==================== Primitive Static Constants & Methods ====================

    private LlvmValue emitPrimitiveStaticConstant(PrimitiveStaticMember psm, FunctionBuilder fn) {
        PrimitiveType p = psm.owner();
        String llvmType = LlvmTypeMapper.map(psm.type());
        return switch (psm.kind()) {
            case BITS -> new LlvmValue("i32", Long.toString(p.sizeBytes() * 8L), PrimitiveType.INT);
            case BYTES -> new LlvmValue("i64", Long.toString(p.sizeBytes()), PrimitiveType.ULONG);
            case MIN_VALUE -> {
                if (p.isInteger() || p.isChar()) {
                    yield new LlvmValue(llvmType, p.minValue().toString(), p);
                }
                yield new LlvmValue(llvmType, floatSpecialHex(p, PrimitiveStaticMember.Kind.MIN_VALUE), p);
            }
            case MAX_VALUE -> {
                if (p.isInteger() || p.isChar()) {
                    yield new LlvmValue(llvmType, p.maxValue().toString(), p);
                }
                yield new LlvmValue(llvmType, floatSpecialHex(p, PrimitiveStaticMember.Kind.MAX_VALUE), p);
            }
            case MIN_NORMAL, NAN, POSITIVE_INFINITY, NEGATIVE_INFINITY ->
                    new LlvmValue(llvmType, floatSpecialHex(p, psm.kind()), p);
            default -> throw new IllegalStateException("Unexpected primitive static constant: " + psm.kind());
        };
    }

    private static String floatSpecialHex(PrimitiveType p, PrimitiveStaticMember.Kind kind) {
        return switch (p) {
            case HALF -> switch (kind) {
                case MAX_VALUE -> "0xH7BFF";
                case MIN_VALUE -> "0xH0001";
                case MIN_NORMAL -> "0xH0400";
                case NAN -> "0xH7E00";
                case POSITIVE_INFINITY -> "0xH7C00";
                case NEGATIVE_INFINITY -> "0xHFC00";
                default -> throw new IllegalStateException();
            };
            case BHALF -> switch (kind) {
                case MAX_VALUE -> "0xR7F7F";
                case MIN_VALUE -> "0xR0001";
                case MIN_NORMAL -> "0xR0080";
                case NAN -> "0xR7FC0";
                case POSITIVE_INFINITY -> "0xR7F80";
                case NEGATIVE_INFINITY -> "0xRFF80";
                default -> throw new IllegalStateException();
            };
            case FLOAT -> switch (kind) {
                case MAX_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MAX_VALUE, PrimitiveType.FLOAT);
                case MIN_VALUE -> LlvmTypeMapper.formatFloatConstant(Float.MIN_VALUE, PrimitiveType.FLOAT);
                case MIN_NORMAL -> LlvmTypeMapper.formatFloatConstant(Float.MIN_NORMAL, PrimitiveType.FLOAT);
                case NAN -> "0x7FF8000000000000";
                case POSITIVE_INFINITY -> "0x7FF0000000000000";
                case NEGATIVE_INFINITY -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DOUBLE -> switch (kind) {
                case MAX_VALUE -> "0x7FEFFFFFFFFFFFFF";
                case MIN_VALUE -> "0x0000000000000001";
                case MIN_NORMAL -> "0x0010000000000000";
                case NAN -> "0x7FF8000000000000";
                case POSITIVE_INFINITY -> "0x7FF0000000000000";
                case NEGATIVE_INFINITY -> "0xFFF0000000000000";
                default -> throw new IllegalStateException();
            };
            case DECIMAL -> switch (kind) {
                case MAX_VALUE -> "0xLFFFFFFFFFFFFFFFF7FFEFFFFFFFFFFFF";
                case MIN_VALUE -> "0xL00000000000000010000000000000000";
                case MIN_NORMAL -> "0xL00000000000000000001000000000000";
                case NAN -> "0xL00000000000000007FFF800000000000";
                case POSITIVE_INFINITY -> "0xL00000000000000007FFF000000000000";
                case NEGATIVE_INFINITY -> "0xL0000000000000000FFFF000000000000";
                default -> throw new IllegalStateException();
            };
            default -> throw new IllegalArgumentException("Not a float type: " + p);
        };
    }

    private LlvmValue emitPrimitiveStaticMethodCall(
            PrimitiveStaticMember psm,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        PrimitiveType p = psm.owner();
        LlvmValue arg = args.getFirst();
        return switch (psm.kind()) {
            case IS_NAN -> {
                LlvmValue v = convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isnan");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp ugt i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String res = fn.nextTemp("isnan");
                fn.emit(res + " = fcmp uno " + v.llvmType() + " " + v.operand() + ", " + v.operand());
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case IS_INFINITE -> {
                LlvmValue v = convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isinf");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp eq i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String posInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.POSITIVE_INFINITY);
                String negInf = floatSpecialHex(p, PrimitiveStaticMember.Kind.NEGATIVE_INFINITY);
                String eqP = fn.nextTemp("eqpinf");
                String eqN = fn.nextTemp("eqninf");
                String res = fn.nextTemp("isinf");
                fn.emit(eqP + " = fcmp oeq " + v.llvmType() + " " + v.operand() + ", " + posInf);
                fn.emit(eqN + " = fcmp oeq " + v.llvmType() + " " + v.operand() + ", " + negInf);
                fn.emit(res + " = or i1 " + eqP + ", " + eqN);
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case IS_FINITE -> {
                LlvmValue v = convertValue(arg, p, fn);
                if (p == PrimitiveType.DECIMAL) {
                    String b = fn.nextTemp("qb"), abs = fn.nextTemp("qabs"), res = fn.nextTemp("isfin");
                    fn.emit(b + " = bitcast fp128 " + v.operand() + " to i128");
                    fn.emit(abs + " = and i128 " + b + ", 170141183460469231731687303715884105727");
                    fn.emit(res + " = icmp ult i128 " + abs + ", 170135991163610696904058773219554885632");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                String diff = fn.nextTemp("fdiff");
                String res = fn.nextTemp("isfin");
                fn.emit(diff + " = fsub " + v.llvmType() + " " + v.operand() + ", " + v.operand());
                fn.emit(res + " = fcmp oeq " + v.llvmType() + " " + diff + ", " + LlvmTypeMapper.zeroValue(p));
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case PARSE -> {
                if (p.isInteger()) {
                    String raw128 = fn.nextTemp("p128");
                    if (p.isSignedInteger()) {
                        runtime.requireParseI128();
                        fn.emit(raw128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_I128_FN
                                + "(" + arg.typed() + ", i128 " + p.minValue() + ", i128 " + p.maxValue() + ")");
                        yield convertValue(new LlvmValue("i128", raw128, PrimitiveType.CENT), p, fn);
                    } else {
                        runtime.requireParseU128();
                        fn.emit(raw128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_U128_FN
                                + "(" + arg.typed() + ", i128 " + p.maxValue() + ")");
                        yield convertValue(new LlvmValue("i128", raw128, PrimitiveType.UCENT), p, fn);
                    }
                }
                if (p.isFloating()) {
                    runtime.requireParseIeeeBits();
                    int expBits = switch (p) {
                        case HALF -> 5;
                        case BHALF, FLOAT -> 8;
                        case DOUBLE -> 11;
                        case DECIMAL -> 15;
                        default -> throw new IllegalStateException();
                    };
                    int fracBits = switch (p) {
                        case HALF -> 10;
                        case BHALF -> 7;
                        case FLOAT -> 23;
                        case DOUBLE -> 52;
                        case DECIMAL -> 112;
                        default -> throw new IllegalStateException();
                    };
                    String bits128 = fn.nextTemp("pfbits");
                    fn.emit(bits128 + " = call i128 @" + LlvmRuntimeEmitter.PARSE_IEEE_BITS_FN
                            + "(" + arg.typed() + ", i32 " + expBits + ", i32 " + fracBits + ")");
                    yield switch (p) {
                        case HALF, BHALF -> {
                            String b16 = fn.nextTemp("pf16");
                            String fv = fn.nextTemp("pfv");
                            String flTy = LlvmTypeMapper.map(p);
                            fn.emit(b16 + " = trunc i128 " + bits128 + " to i16");
                            fn.emit(fv + " = bitcast i16 " + b16 + " to " + flTy);
                            yield new LlvmValue(flTy, fv, p);
                        }
                        case FLOAT -> {
                            String b32 = fn.nextTemp("pf32");
                            String fv = fn.nextTemp("pfv");
                            fn.emit(b32 + " = trunc i128 " + bits128 + " to i32");
                            fn.emit(fv + " = bitcast i32 " + b32 + " to float");
                            yield new LlvmValue("float", fv, p);
                        }
                        case DOUBLE -> {
                            String b64 = fn.nextTemp("pf64");
                            String fv = fn.nextTemp("pfv");
                            fn.emit(b64 + " = trunc i128 " + bits128 + " to i64");
                            fn.emit(fv + " = bitcast i64 " + b64 + " to double");
                            yield new LlvmValue("double", fv, p);
                        }
                        case DECIMAL -> {
                            String fv = fn.nextTemp("pf128");
                            fn.emit(fv + " = bitcast i128 " + bits128 + " to fp128");
                            yield new LlvmValue("fp128", fv, p);
                        }
                        default -> throw new IllegalStateException();
                    };
                }
                if (p.isBoolean()) {
                    runtime.requireParseBool();
                    String res = fn.nextTemp("pbool");
                    fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.PARSE_BOOL_FN + "(" + arg.typed() + ")");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                throw new IllegalStateException("Unsupported parse target: " + p);
            }
            default -> throw new IllegalStateException("Unexpected primitive static method: " + psm.kind());
        };
    }

    // ==================== Built-in Members, Hash & ToString ====================

    private LlvmValue autoDerefIfNeeded(LlvmValue obj, ResolvedMember member, FunctionBuilder fn) {
        if (!member.autoDereferenced()) {
            return obj;
        }
        SemanticType innerType = switch (obj.semanticType()) {
            case PointerSemanticType p -> p.pointee();
            case ManagedRefSemanticType r -> r.target();
            default -> obj.semanticType();
        };
        return loadSlot(obj.operand(), innerType, "autoderef", fn);
    }

    private LlvmValue extractBuiltInField(LlvmValue base, ResolvedMember member, FunctionBuilder fn) {
        return switch (member.kind()) {
            case SLICE_BUFFER -> {
                String p = fn.nextTemp("slice.buf");
                fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + base.operand() + ", 0");
                yield new LlvmValue("ptr", p, member.type());
            }
            case SLICE_LENGTH, STRING_LENGTH -> {
                String len = fn.nextTemp("len");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + base.operand() + ", 1");
                yield new LlvmValue("i64", len, PrimitiveType.ULONG);
            }
            default -> throw new IllegalStateException("Unexpected field MemberKind: " + member.kind());
        };
    }

    private LlvmValue emitBuiltInMethodCall(
            MemberAccessExpression mem,
            ResolvedMember member,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue obj = eval(mem.object(), ctx);

        if (mem.safe()) {
            SemanticType retType = ((FunctionSemanticType) member.type()).returnType();
            return emitSafeNullGuard(obj, retType, "safe.call", fn, () -> {
                LlvmValue recv = autoDerefIfNeeded(obj, member, fn);
                return invokeBuiltInMethod(recv, member.kind(), arguments, ctx);
            });
        }
        return invokeBuiltInMethod(autoDerefIfNeeded(obj, member, fn), member.kind(), arguments, ctx);
    }

    private LlvmValue invokeBuiltInMethod(
            LlvmValue recv,
            MemberKind kind,
            List<Expression> arguments,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        return switch (kind) {
            case STRING_C_STRING -> {
                runtime.requireStrCString();
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call ptr @" + LlvmRuntimeEmitter.STR_C_STRING_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("ptr", res, TypeCompatibility.C_STRING_TYPE);
            }
            case STRING_IS_NULL_TERMINATED -> {
                runtime.requireStrIsNullTerm();
                String res = fn.nextTemp("isnul");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.STR_IS_NULL_TERM_FN + "(" + recv.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case STRING_TO_C_READY -> {
                runtime.requireStrToCReady();
                String res = fn.nextTemp("cready");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_TO_C_READY_FN + "(" + recv.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case BUILTIN_EQUALS -> {
                LlvmValue arg = convertValue(eval(arguments.getFirst(), ctx), recv.semanticType(), fn);
                yield emitEqualityComparison(recv, arg, false, fn);
            }
            case BUILTIN_HASH_CODE -> emitHashCode(recv, fn);
            case BUILTIN_TO_STRING -> emitToString(recv, fn);
            case LENGTH_INT -> {
                runtime.requireLenToInt();
                String len = fn.nextTemp("len");
                String res = fn.nextTemp("ilen");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_INT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.INT);
            }
            case DUMMY_HAS -> {
                LlvmValue nameArg = convertValue(eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    ensureStaticDummyDescriptorDeclared(sd);
                    String res = fn.nextTemp("sdhas");
                    fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.STATIC_DUMMY_HAS_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", " + nameArg.typed() + ")");
                    yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dhas");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_HAS_FN + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_TYPE_OF -> {
                LlvmValue nameArg = convertValue(eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    ensureStaticDummyDescriptorDeclared(sd);
                    String res = fn.nextTemp("sdtof");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STATIC_DUMMY_TYPE_OF_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", " + nameArg.typed() + ")");
                    yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dtof");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_TYPE_OF_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            case DUMMY_GET -> {
                LlvmValue nameArg = convertValue(eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                if (recv.semanticType() instanceof CompositeSemanticType sd && sd.isDummy()) {
                    runtime.requireStaticDummyRuntime();
                    ensureStaticDummyDescriptorDeclared(sd);
                    String slot = spillToTempSlot(recv, fn);
                    String res = fn.nextTemp("sdget");
                    fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STATIC_DUMMY_GET_FN
                            + "(ptr @" + NameMangler.mangleDummyDesc(sd) + ", ptr " + slot + ", " + nameArg.typed() + ")");
                    yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
                }
                runtime.requireDummyRuntime();
                String res = fn.nextTemp("dget");
                fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE);
            }
            case DUMMY_SET -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = convertValue(eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = eval(arguments.get(1), ctx);
                LlvmValue boxed = emitBoxDynamicValue(valArg, valArg.semanticType(), fn);
                fn.emit("call void @" + LlvmRuntimeEmitter.DUMMY_SET_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ")");
                yield LlvmValue.VOID;
            }
            case DUMMY_SET_IF_ABSENT -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = convertValue(eval(arguments.get(0), ctx), StringSemanticType.INSTANCE, fn);
                LlvmValue valArg = eval(arguments.get(1), ctx);
                LlvmValue boxed = emitBoxDynamicValue(valArg, valArg.semanticType(), fn);
                String res = fn.nextTemp("dsia");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_SET_IF_ABSENT_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ", " + boxed.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case DUMMY_REMOVE -> {
                runtime.requireDummyRuntime();
                LlvmValue nameArg = convertValue(eval(arguments.getFirst(), ctx), StringSemanticType.INSTANCE, fn);
                String res = fn.nextTemp("drem");
                fn.emit(res + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_REMOVE_FN
                        + "(ptr " + recv.operand() + ", " + nameArg.typed() + ")");
                yield new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            case LENGTH_UINT -> {
                runtime.requireLenToUint();
                String len = fn.nextTemp("len");
                String res = fn.nextTemp("ulen");
                fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + recv.operand() + ", 1");
                fn.emit(res + " = call i32 @" + LlvmRuntimeEmitter.LEN_TO_UINT_FN + "(i64 " + len + ")");
                yield new LlvmValue("i32", res, PrimitiveType.UINT);
            }
            default -> throw new IllegalStateException("Unexpected built-in method: " + kind);
        };
    }

    private LlvmValue emitHashCode(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
            if (comp.isClass()) {
                Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                        .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
                if (customHash.isPresent()) {
                    String isNull = fn.nextTemp("ch.isnull");
                    String nonNullLbl = fn.nextLabel("ch.nonnull");
                    String doneLbl = fn.nextLabel("ch.done");
                    String startBlock = fn.currentBlock();
                    fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = emitClassMethodCall(comp, customHash.get(), val.operand(), List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("chash");
                    fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue("i64", phi, PrimitiveType.LONG);
                }
            }
            String objPtr = extractNullablePtr(val, fn);
            String pi = fn.nextTemp("opi");
            fn.emit(pi + " = ptrtoint ptr " + objPtr + " to i64");
            return new LlvmValue("i64", emitMix64(pi, fn), PrimitiveType.LONG);
        }
        if (type instanceof CompositeSemanticType comp) {
            if (comp.isEnum()) {
                return emitHashCode(new LlvmValue(val.llvmType(), val.operand(), comp.enumBackingType()), fn);
            }
            Optional<FunctionSymbol> customHash = comp.findExactInstanceMethod("hashCode", List.of())
                    .filter(m -> m.signature().returnType() == PrimitiveType.LONG);
            if (customHash.isPresent()) {
                String slot = spillToTempSlot(val, fn);
                FunctionSymbol target = customHash.get();
                ensureFunctionDeclared(target);
                String res = fn.nextTemp("chash");
                fn.emit(res + " = call i64 @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ")");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            if (comp.isUnion()) {
                runtime.requireBytesHash();
                String slot = spillToTempSlot(val, fn);
                String res = fn.nextTemp("uhash");
                fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.BYTES_HASH_FN + "(ptr " + slot + ", i64 " + comp.sizeBytes() + ")");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return new LlvmValue("i64", "0", PrimitiveType.LONG);
            }
            String acc = "17";
            for (FieldSymbol field : fields) {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String fv = fn.nextTemp("fv");
                fn.emit(fv + " = extractvalue " + comp.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
                LlvmValue fh = emitHashCode(new LlvmValue(fLlvm, fv, field.type()), fn);
                String mul = fn.nextTemp("hm");
                String add = fn.nextTemp("ha");
                fn.emit(mul + " = mul i64 " + acc + ", 31");
                fn.emit(add + " = add i64 " + mul + ", " + fh.operand());
                acc = add;
            }
            return new LlvmValue("i64", acc, PrimitiveType.LONG);
        }
        if (type == StringSemanticType.INSTANCE) {
            runtime.requireStrHash();
            String res = fn.nextTemp("strhash");
            fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.STR_HASH_FN + "(" + val.typed() + ")");
            return new LlvmValue("i64", res, PrimitiveType.LONG);
        }
        if (type instanceof PrimitiveType p) {
            if (p.isBoolean()) {
                String res = fn.nextTemp("bhash");
                fn.emit(res + " = select i1 " + val.operand() + ", i64 1231, i64 1237");
                return new LlvmValue("i64", res, PrimitiveType.LONG);
            }
            if (p.isInteger() || p.isChar()) {
                int bits = LlvmTypeMapper.intBitWidth(p);
                String raw64;
                if (bits < 64) {
                    raw64 = fn.nextTemp("h64");
                    String ext = p.isSignedInteger() ? "sext" : "zext";
                    fn.emit(raw64 + " = " + ext + " " + val.typed() + " to i64");
                } else if (bits == 64) {
                    raw64 = val.operand();
                } else {
                    raw64 = fold128To64(val.operand(), fn);
                }
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
            if (p.isFloating()) {
                if (p == PrimitiveType.DECIMAL) {
                    String b128 = fn.nextTemp("fb128");
                    String abs128 = fn.nextTemp("fabs128");
                    String isZ = fn.nextTemp("fzero");
                    String canon128 = fn.nextTemp("fcan128");
                    fn.emit(b128 + " = bitcast fp128 " + val.operand() + " to i128");
                    fn.emit(abs128 + " = and i128 " + b128 + ", 170141183460469231731687303715884105727");
                    fn.emit(isZ + " = icmp eq i128 " + abs128 + ", 0");
                    fn.emit(canon128 + " = select i1 " + isZ + ", i128 0, i128 " + b128);
                    return new LlvmValue("i64", emitMix64(fold128To64(canon128, fn), fn), PrimitiveType.LONG);
                }
                String zero = LlvmTypeMapper.zeroValue(p);
                String isZero = fn.nextTemp("fzero");
                String canon = fn.nextTemp("fcanon");
                fn.emit(isZero + " = fcmp oeq " + val.typed() + ", " + zero);
                fn.emit(canon + " = select i1 " + isZero + ", " + val.llvmType() + " " + zero + ", " + val.typed());

                String raw64 = switch (p) {
                    case HALF, BHALF -> {
                        String b16 = fn.nextTemp("fb16");
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b16 + " = bitcast " + val.llvmType() + " " + canon + " to i16");
                        fn.emit(b64 + " = zext i16 " + b16 + " to i64");
                        yield b64;
                    }
                    case FLOAT -> {
                        String b32 = fn.nextTemp("fb32");
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b32 + " = bitcast float " + canon + " to i32");
                        fn.emit(b64 + " = zext i32 " + b32 + " to i64");
                        yield b64;
                    }
                    case DOUBLE -> {
                        String b64 = fn.nextTemp("fb64");
                        fn.emit(b64 + " = bitcast double " + canon + " to i64");
                        yield b64;
                    }
                    case DECIMAL -> {
                        String b128 = fn.nextTemp("fb128");
                        fn.emit(b128 + " = bitcast fp128 " + canon + " to i128");
                        yield fold128To64(b128, fn);
                    }
                    default -> throw new IllegalStateException();
                };
                return new LlvmValue("i64", emitMix64(raw64, fn), PrimitiveType.LONG);
            }
        }
        if (type instanceof SliceSemanticType) {
            String p = fn.nextTemp("sp");
            String len = fn.nextTemp("slen");
            String pi = fn.nextTemp("spi");
            String mixed = fn.nextTemp("shash");
            fn.emit(p + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(pi + " = ptrtoint ptr " + p + " to i64");
            fn.emit(mixed + " = xor i64 " + emitMix64(pi, fn) + ", " + emitMix64(len, fn));
            return new LlvmValue("i64", mixed, PrimitiveType.LONG);
        }
        if (TypeCompatibility.isDelegateType(type)) {
            String f = fn.nextTemp("df");
            String e = fn.nextTemp("de");
            String fi = fn.nextTemp("dfi");
            String ei = fn.nextTemp("dei");
            String mixed = fn.nextTemp("dhash");
            fn.emit(f + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(e + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(fi + " = ptrtoint ptr " + f + " to i64");
            fn.emit(ei + " = ptrtoint ptr " + e + " to i64");
            fn.emit(mixed + " = xor i64 " + emitMix64(fi, fn) + ", " + emitMix64(ei, fn));
            return new LlvmValue("i64", mixed, PrimitiveType.LONG);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)) {
            String isNull = fn.nextTemp("rh.isnull");
            String nonNullLbl = fn.nextLabel("rh.nonnull");
            String doneLbl = fn.nextLabel("rh.done");
            String startBlock = fn.currentBlock();
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

            fn.startBlock(nonNullLbl);
            LlvmValue loaded = loadSlot(val.operand(), target, "rh.val", fn);
            LlvmValue innerHash = emitHashCode(loaded, fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("rh");
            fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + innerHash.operand() + ", %" + endBlock + " ]");
            return new LlvmValue("i64", phi, PrimitiveType.LONG);
        }
        String pi = fn.nextTemp("pi");
        fn.emit(pi + " = ptrtoint ptr " + val.operand() + " to i64");
        return new LlvmValue("i64", emitMix64(pi, fn), PrimitiveType.LONG);
    }

    private String fold128To64(String i128Operand, FunctionBuilder fn) {
        String lo = fn.nextTemp("lo64");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi64");
        String folded = fn.nextTemp("f64");
        fn.emit(lo + " = trunc i128 " + i128Operand + " to i64");
        fn.emit(hi128 + " = lshr i128 " + i128Operand + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(folded + " = xor i64 " + lo + ", " + hi);
        return folded;
    }

    private String emitMix64(String i64Val, FunctionBuilder fn) {
        String s1 = fn.nextTemp("mx");
        String x1 = fn.nextTemp("mx");
        String m1 = fn.nextTemp("mx");
        String s2 = fn.nextTemp("mx");
        String x2 = fn.nextTemp("mx");
        fn.emit(s1 + " = lshr i64 " + i64Val + ", 30");
        fn.emit(x1 + " = xor i64 " + i64Val + ", " + s1);
        fn.emit(m1 + " = mul i64 " + x1 + ", " + 0xbf58476d1ce4e5b9L);
        fn.emit(s2 + " = lshr i64 " + m1 + ", 27");
        fn.emit(x2 + " = xor i64 " + m1 + ", " + s2);
        return x2;
    }

    private LlvmValue emitToString(LlvmValue val, FunctionBuilder fn) {
        SemanticType type = val.semanticType();
        if (type == NullType.INSTANCE) {
            return LlvmRuntimeEmitter.buildConstantStringValue(module.internString("null"), fn);
        }
        if (type == DynamicValueType.INSTANCE) {
            runtime.requireDynValToStr();
            String res = fn.nextTemp("dvstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DYN_VAL_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp && comp.isReferenceType()) {
            if (comp.isInterface()) {
                Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                        .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
                if (customStr.isPresent()) {
                    StringGlobal nul = module.internString("null");
                    String isNull = emitIsNull(val, fn);
                    String nullLbl = fn.nextLabel("is.null");
                    String nonNullLbl = fn.nextLabel("is.nonnull");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nullLbl);
                    LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = emitInterfaceMethodCall(comp, customStr.get(), val, List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("istr");
                    fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                            + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
                }
            }
            if (comp.isClass()) {
                Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                        .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
                if (customStr.isPresent()) {
                    StringGlobal nul = module.internString("null");
                    String isNull = fn.nextTemp("cs.isnull");
                    String nullLbl = fn.nextLabel("cs.null");
                    String nonNullLbl = fn.nextLabel("cs.nonnull");
                    String doneLbl = fn.nextLabel("cs.done");
                    fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                    fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

                    fn.startBlock(nullLbl);
                    LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(nonNullLbl);
                    LlvmValue res = emitClassMethodCall(comp, customStr.get(), val.operand(), List.of(), null, fn);
                    String endBlock = fn.currentBlock();
                    fn.emitTerminator("br label %" + doneLbl);

                    fn.startBlock(doneLbl);
                    String phi = fn.nextTemp("cstr");
                    fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                            + " ], [ " + res.operand() + ", %" + endBlock + " ]");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
                }
            }
            runtime.requirePtrToStr();
            String objPtr = extractNullablePtr(val, fn);
            String res = fn.nextTemp("opstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + objPtr + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof CompositeSemanticType comp) {
            if (comp.isEnum()) {
                FunctionSymbol toStrTarget = comp.findExactInstanceMethod("toString", List.of())
                        .orElseGet(() -> comp.synthesizedToString().orElseThrow());
                ensureMemberFunctionDeclared(comp, toStrTarget, false, false);
                String slot = spillToTempSlot(val, fn);
                String res = fn.nextTemp("estr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @"
                        + NameMangler.mangleMemberFunction(comp, toStrTarget, false, false) + "(ptr " + slot + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            Optional<FunctionSymbol> customStr = comp.findExactInstanceMethod("toString", List.of())
                    .filter(m -> m.signature().returnType() == StringSemanticType.INSTANCE);
            if (customStr.isPresent()) {
                String slot = spillToTempSlot(val, fn);
                FunctionSymbol target = customStr.get();
                ensureFunctionDeclared(target);
                String res = fn.nextTemp("cstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (comp.isUnion()) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString("union length: " + comp.sizeBytes()), fn);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return LlvmRuntimeEmitter.buildConstantStringValue(module.internString(comp.name() + "{}"), fn);
            }
            runtime.requireStrConcat();
            LlvmValue acc = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(comp.name() + "{"), fn);
            for (int i = 0; i < fields.size(); i++) {
                FieldSymbol field = fields.get(i);
                String dispName = field.name().startsWith("$field$") ? field.name().substring(7) : field.name();
                LlvmValue lbl = LlvmRuntimeEmitter.buildConstantStringValue(
                        module.internString((i == 0 ? "" : ", ") + dispName + "="), fn
                );
                String p1 = fn.nextTemp("st.p");
                fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                        + "(" + acc.typed() + ", " + lbl.typed() + ")");
                String fLlvm = LlvmTypeMapper.map(field.type());
                String fv = fn.nextTemp("st.fv");
                fn.emit(fv + " = extractvalue " + comp.llvmTypeName() + " " + val.operand() + ", " + field.fieldIndex());
                LlvmValue fStr = emitToString(new LlvmValue(fLlvm, fv, field.type()), fn);
                String p2 = fn.nextTemp("st.v");
                fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                        + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + fStr.typed() + ")");
                acc = new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, p2, StringSemanticType.INSTANCE);
            }
            LlvmValue close = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("}"), fn);
            String done = fn.nextTemp("st.end");
            fn.emit(done + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + acc.typed() + ", " + close.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, done, StringSemanticType.INSTANCE);
        }
        if (type == StringSemanticType.INSTANCE) {
            return val;
        }
        if (type instanceof PrimitiveType p) {
            if (p.isBoolean()) {
                StringGlobal t = module.internString("true");
                StringGlobal f = module.internString("false");
                String ptr = fn.nextTemp("bstr.p");
                String len = fn.nextTemp("bstr.l");
                fn.emit(ptr + " = select i1 " + val.operand() + ", ptr " + t.globalName() + ", ptr " + f.globalName());
                fn.emit(len + " = select i1 " + val.operand() + ", i64 4, i64 5");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, LlvmRuntimeEmitter.packSlice(fn, ptr, len, "bstr"), StringSemanticType.INSTANCE);
            }
            if (p.isChar()) {
                runtime.requireCharToStr();
                String res = fn.nextTemp("chstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.CHAR_TO_STR_FN + "(i32 " + val.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
            if (p.isInteger()) {
                int bits = LlvmTypeMapper.intBitWidth(p);
                boolean signed = p.isSignedInteger();
                if (bits <= 64) {
                    LlvmValue w = convertValue(val, signed ? PrimitiveType.LONG : PrimitiveType.ULONG, fn);
                    String helper = signed ? LlvmRuntimeEmitter.I64_TO_STR_FN : LlvmRuntimeEmitter.U64_TO_STR_FN;
                    if (signed) runtime.requireI64ToStr();
                    else runtime.requireU64ToStr();
                    String res = fn.nextTemp("istr");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i64 " + w.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                } else {
                    String helper = signed ? LlvmRuntimeEmitter.I128_TO_STR_FN : LlvmRuntimeEmitter.U128_TO_STR_FN;
                    if (signed) runtime.requireI128ToStr();
                    else runtime.requireU128ToStr();
                    String res = fn.nextTemp("i128str");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + helper + "(i128 " + val.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
            }
            if (p.isFloating()) {
                if (p == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToStr();
                    String res = fn.nextTemp("qstr");
                    fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.F128_TO_STR_FN + "(fp128 " + val.operand() + ")");
                    return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
                }
                runtime.requireF64ToStr();
                LlvmValue d = convertValue(val, PrimitiveType.DOUBLE, fn);
                String res = fn.nextTemp("fstr");
                fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.F64_TO_STR_FN + "(double " + d.operand() + ")");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
            }
        }
        if (type instanceof SliceSemanticType) {
            runtime.requireSliceToStr();
            String res = fn.nextTemp("slstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.SLICE_TO_STR_FN + "(" + val.typed() + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (TypeCompatibility.isDelegateType(type)) {
            runtime.requirePtrToStr();
            String f = fn.nextTemp("df");
            fn.emit(f + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
            String res = fn.nextTemp("dstr");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + f + ")");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)) {
            StringGlobal nul = module.internString("null");
            String isNull = fn.nextTemp("rs.isnull");
            String nullLbl = fn.nextLabel("rs.null");
            String nonNullLbl = fn.nextLabel("rs.nonnull");
            String doneLbl = fn.nextLabel("rs.done");

            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nonNullLbl);

            fn.startBlock(nullLbl);
            LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(nonNullLbl);
            LlvmValue loaded = loadSlot(val.operand(), target, "rs.val", fn);
            LlvmValue innerStr = emitToString(loaded, fn);
            String endBlock = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("rstr");
            fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                    + " ], [ " + innerStr.operand() + ", %" + endBlock + " ]");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
        }
        runtime.requirePtrToStr();
        String res = fn.nextTemp("pstr");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.PTR_TO_STR_FN + "(ptr " + val.operand() + ")");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE);
    }

    // ==================== Function, Method, Virtual & Interface Dispatch ====================

    private LlvmValue emitDirectFunctionCall(
            FunctionSymbol target,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        ensureFunctionDeclared(target);
        FunctionSemanticType sig = target.signature();
        String mangled = NameMangler.mangleFunction(target, model);
        String retLlvm = LlvmTypeMapper.map(sig.returnType());

        Optional<CVariadicCallInfo> cVarOpt = callNode != null ? model.getCVariadicCall(callNode) : Optional.empty();
        if (cVarOpt.isPresent()) {
            CVariadicCallInfo info = cVarOpt.get();
            String sigTypes = formatCVariadicSignatureTypes(sig);
            StringBuilder formattedArgs = new StringBuilder();
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    formattedArgs.append(", ");
                }
                formattedArgs.append(convertValue(args.get(i), info.promotedArgumentTypes().get(i), fn).typed());
            }

            if (sig.returnType().isVoid()) {
                fn.emit("call void (" + sigTypes + ") @" + mangled + "(" + formattedArgs + ")");
                return LlvmValue.VOID;
            }
            String res = fn.nextTemp("call");
            fn.emit(res + " = call " + retLlvm + " (" + sigTypes + ") @" + mangled + "(" + formattedArgs + ")");
            return new LlvmValue(retLlvm, res, sig.returnType());
        }

        List<LlvmValue> finalArgs = new ArrayList<>();
        appendMarCallArgs(finalArgs, sig, args, callNode, fn);
        return emitCallInstruction(mangled, sig.returnType(), finalArgs, "call", fn);
    }

    private LlvmValue emitValueMethodCall(
            CompositeSemanticType valueOwner,
            FunctionSymbol target,
            String thisPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(valueOwner);
        if (valueOwner != null && valueOwner.isEnum() && declOwner != null && declOwner.isInterface()) {
            if (valueOwner.hasVariantOverrideFor(target)) {
                return emitInstanceMethodCall(valueOwner, target, thisPtr, args, callNode, fn);
            }
            return emitInterfaceDefaultDirectCall(valueOwner, declOwner, target, thisPtr, args, callNode, fn);
        }
        if (declOwner != null && declOwner.isInterface()) {
            return emitInterfaceDefaultDirectCall(valueOwner, declOwner, target, thisPtr, args, callNode, fn);
        }
        return emitInstanceMethodCall(declOwner, target, thisPtr, args, callNode, fn);
    }

    private LlvmValue emitInterfaceDefaultDirectCall(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol target,
            String thisPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        ensureItableDeclared(concreteOwner, ifaceOwner);
        ensureMemberFunctionDeclared(ifaceOwner, target, false, false);
        String ifacePacked = LlvmRuntimeEmitter.packInterface(
                fn, thisPtr, "@" + NameMangler.mangleItable(concreteOwner, ifaceOwner), "idef"
        );
        List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
        finalArgs.add(new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, ifacePacked, ifaceOwner));
        appendMarCallArgs(finalArgs, target.signature(), args, callNode, fn);
        String mangled = NameMangler.mangleMemberFunction(ifaceOwner, target, false, false);
        return emitCallInstruction(mangled, target.signature().returnType(), finalArgs, "idcall", fn);
    }

    private LlvmValue emitClassMethodCall(
            CompositeSemanticType receiverClass,
            FunctionSymbol target,
            String objPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        // Private methods are non-virtual -> direct call.
        if (target.modifiers().contains(TokenType.KW_PRIVATE)) {
            CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(receiverClass);
            return emitInstanceMethodCall(declOwner, target, objPtr, args, callNode, fn);
        }

        List<OoLayoutBuilder.VtableSlot> slots = OoLayoutBuilder.computeClassVtable(receiverClass);
        int slotIdx = OoLayoutBuilder.findClassVtableSlotIndex(receiverClass, target);
        if (slotIdx < 0) {
            CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(receiverClass);
            if (declOwner.isInterface()) {
                return emitInterfaceDefaultDirectCall(receiverClass, declOwner, target, objPtr, args, callNode, fn);
            }
            return emitInstanceMethodCall(declOwner, target, objPtr, args, callNode, fn);
        }

        OoLayoutBuilder.VtableSlot slot = slots.get(slotIdx - 1);
        FunctionSemanticType slotSig = slot.slotSignature().signature();
        SemanticType expectedCallerRet = target.signature().returnType();

        String vtablePtr = fn.nextTemp("vt");
        String slotPtr = fn.nextTemp("vt.slot");
        String fnPtr = fn.nextTemp("vt.fn");
        fn.emit(vtablePtr + " = load ptr, ptr " + objPtr);
        fn.emit(slotPtr + " = getelementptr ptr, ptr " + vtablePtr + ", i64 " + slotIdx);
        fn.emit(fnPtr + " = load ptr, ptr " + slotPtr);

        List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
        finalArgs.add(new LlvmValue("ptr", objPtr, TypeCompatibility.VOID_POINTER_TYPE));
        appendMarCallArgs(finalArgs, target.signature(), args, callNode, fn);

        LlvmValue rawResult = emitIndirectPointerCall(fnPtr, slotSig.returnType(), finalArgs, "vcall", fn);
        return adaptCovariantReturn(rawResult, expectedCallerRet, fn);
    }

    private LlvmValue emitInterfaceMethodCall(
            CompositeSemanticType receiverIface,
            FunctionSymbol target,
            LlvmValue ifaceVal,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        // Private interface helpers and monomorphized generic interface methods are non-virtual -> direct call passing { ptr, ptr } %this.
        if (target.modifiers().contains(TokenType.KW_PRIVATE)
                || model.getFunctionSpecialization(target).isPresent()) {
            CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(receiverIface);
            ensureMemberFunctionDeclared(declOwner, target, false, false);
            List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
            finalArgs.add(ifaceVal);
            appendMarCallArgs(finalArgs, target.signature(), args, callNode, fn);
            return emitCallInstruction(
                    NameMangler.mangleMemberFunction(declOwner, target, false, false),
                    target.signature().returnType(),
                    finalArgs,
                    "ipcall",
                    fn
            );
        }

        List<FunctionSymbol> slots = OoLayoutBuilder.computeInterfaceSlots(receiverIface);
        int slotIdx = OoLayoutBuilder.findInterfaceSlotIndex(receiverIface, target);
        if (slotIdx < 0) {
            throw new IllegalStateException("Interface '" + receiverIface.name() + "' has no itable slot for '" + target.name() + "'.");
        }
        FunctionSymbol slotSigFn = slots.get(slotIdx - 1);

        String objPtr = fn.nextTemp("if.obj");
        String itablePtr = fn.nextTemp("if.it");
        String slotPtr = fn.nextTemp("if.slot");
        String fnPtr = fn.nextTemp("if.fn");
        fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifaceVal.operand() + ", 0");
        fn.emit(itablePtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifaceVal.operand() + ", 1");
        fn.emit(slotPtr + " = getelementptr ptr, ptr " + itablePtr + ", i64 " + slotIdx);
        fn.emit(fnPtr + " = load ptr, ptr " + slotPtr);

        List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
        finalArgs.add(new LlvmValue("ptr", objPtr, TypeCompatibility.VOID_POINTER_TYPE));
        appendMarCallArgs(finalArgs, target.signature(), args, callNode, fn);

        LlvmValue rawResult = emitIndirectPointerCall(fnPtr, slotSigFn.signature().returnType(), finalArgs, "ifcall", fn);
        return adaptCovariantReturn(rawResult, target.signature().returnType(), fn);
    }

    private LlvmValue adaptCovariantReturn(LlvmValue rawResult, SemanticType expectedReturn, FunctionBuilder fn) {
        if (expectedReturn.isVoid() || rawResult.semanticType().equals(expectedReturn)) {
            return rawResult;
        }
        String rawLlvm = rawResult.llvmType();
        String expectedLlvm = LlvmTypeMapper.map(expectedReturn);
        if (rawLlvm.equals(expectedLlvm)) {
            return new LlvmValue(expectedLlvm, rawResult.operand(), expectedReturn);
        }
        // Interface slot returning { ptr, ptr } overridden by a Class returning ptr: extract slot 0 directly.
        if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(rawLlvm) && "ptr".equals(expectedLlvm)) {
            String obj = fn.nextTemp("cov.obj");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawResult.operand() + ", 0");
            return new LlvmValue("ptr", obj, expectedReturn);
        }
        return convertValue(rawResult, expectedReturn, fn);
    }

    private LlvmValue emitInstanceMethodCall(
            CompositeSemanticType owner,
            FunctionSymbol target,
            String thisPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        boolean isCtor = model.isConstructor(target) || owner.constructors().contains(target);
        ensureMemberFunctionDeclared(owner, target, isCtor, false);
        FunctionSemanticType sig = target.signature();
        String mangled = NameMangler.mangleMemberFunction(owner, target, isCtor, false);

        List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
        finalArgs.add(new LlvmValue("ptr", thisPtr, TypeCompatibility.VOID_POINTER_TYPE));
        appendMarCallArgs(finalArgs, sig, args, callNode, fn);
        return emitCallInstruction(mangled, sig.returnType(), finalArgs, "mcall", fn);
    }

    private void appendMarCallArgs(
            List<LlvmValue> dest,
            FunctionSemanticType sig,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        Optional<MarVariadicCallInfo> marVarOpt = callNode != null ? model.getMarVariadicCall(callNode) : Optional.empty();
        if (marVarOpt.isEmpty()) {
            for (int i = 0; i < args.size(); i++) {
                dest.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            return;
        }

        MarVariadicCallInfo info = marVarOpt.get();
        for (int i = 0; i < info.variadicStartIndex(); i++) {
            dest.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
        }

        SliceSemanticType sliceType = new SliceSemanticType(info.elementType());
        if (info.passSliceDirectly()) {
            dest.add(convertValue(args.getLast(), sliceType, fn));
            return;
        }

        int count = args.size() - info.variadicStartIndex();
        if (count == 0) {
            dest.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, "zeroinitializer", sliceType));
            return;
        }

        String elemLlvm = LlvmTypeMapper.map(info.elementType());
        String arrPtr = fn.emitEntryAlloca("[" + count + " x " + elemLlvm + "]", "varargs");
        for (int i = 0; i < count; i++) {
            LlvmValue elemVal = convertValue(args.get(info.variadicStartIndex() + i), info.elementType(), fn);
            String elemPtr = fn.nextTemp("va.elem");
            fn.emit(elemPtr + " = getelementptr " + elemLlvm + ", ptr " + arrPtr + ", i64 " + i);
            fn.emit("store " + elemLlvm + " " + elemVal.operand() + ", ptr " + elemPtr);
        }
        String packed = LlvmRuntimeEmitter.packSlice(fn, arrPtr, Integer.toString(count), "va");
        dest.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType));
    }

    private LlvmValue emitCallInstruction(
            String mangledName,
            SemanticType returnType,
            List<LlvmValue> finalArgs,
            String tempHint,
            FunctionBuilder fn
    ) {
        String formattedArgs = formatTypedArgs(finalArgs);
        if (returnType.isVoid()) {
            fn.emit("call void @" + mangledName + "(" + formattedArgs + ")");
            return LlvmValue.VOID;
        }
        String retLlvm = LlvmTypeMapper.map(returnType);
        String res = fn.nextTemp(tempHint);
        fn.emit(res + " = call " + retLlvm + " @" + mangledName + "(" + formattedArgs + ")");
        return new LlvmValue(retLlvm, res, returnType);
    }

    private LlvmValue emitIndirectPointerCall(
            String fnPtrOperand,
            SemanticType returnType,
            List<LlvmValue> finalArgs,
            String tempHint,
            FunctionBuilder fn
    ) {
        String formattedArgs = formatTypedArgs(finalArgs);
        if (returnType.isVoid()) {
            fn.emit("call void " + fnPtrOperand + "(" + formattedArgs + ")");
            return LlvmValue.VOID;
        }
        String retLlvm = LlvmTypeMapper.map(returnType);
        String res = fn.nextTemp(tempHint);
        fn.emit(res + " = call " + retLlvm + " " + fnPtrOperand + "(" + formattedArgs + ")");
        return new LlvmValue(retLlvm, res, returnType);
    }

    private LlvmValue emitIndirectFunctionCall(LlvmValue calleeVal, List<LlvmValue> args, FunctionBuilder fn) {
        if (calleeVal.semanticType() instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType sig) {
            String fnPtr = fn.nextTemp("del.fn");
            String envPtr = fn.nextTemp("del.env");
            fn.emit(fnPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + calleeVal.operand() + ", 0");
            fn.emit(envPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + calleeVal.operand() + ", 1");
            List<LlvmValue> finalArgs = new ArrayList<>(1 + args.size());
            finalArgs.add(new LlvmValue("ptr", envPtr, TypeCompatibility.VOID_POINTER_TYPE));
            for (int i = 0; i < args.size(); i++) {
                finalArgs.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            return emitIndirectPointerCall(fnPtr, sig.returnType(), finalArgs, "dcall", fn);
        }
        FunctionSemanticType sig = (FunctionSemanticType) calleeVal.semanticType();
        List<LlvmValue> converted = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            converted.add(convertValue(args.get(i), sig.parameterTypes().get(i), fn));
        }
        return emitIndirectPointerCall(calleeVal.operand(), sig.returnType(), converted, "icall", fn);
    }

    // ==================== Operators & Comparisons ====================

    private LlvmValue emitShortCircuitLogical(BinaryExpression expr, boolean isAnd, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue lhs = eval(expr.left(), ctx);
        String startBlock = fn.currentBlock();
        String rhsLbl = fn.nextLabel(isAnd ? "and.rhs" : "or.rhs");
        String mergeLbl = fn.nextLabel(isAnd ? "and.end" : "or.end");

        if (isAnd) {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + rhsLbl + ", label %" + mergeLbl);
        } else {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + mergeLbl + ", label %" + rhsLbl);
        }

        fn.startBlock(rhsLbl);
        LlvmValue rhs = eval(expr.right(), ctx);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp(isAnd ? "and" : "or");
        String shortVal = isAnd ? "false" : "true";
        fn.emit(phi + " = phi i1 [ " + shortVal + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitNullCoalescing(BinaryExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = exprType(expr);
        String resLlvm = LlvmTypeMapper.map(resultType);
        LlvmValue lhs = convertValue(eval(expr.left(), ctx), resultType, fn);
        String startBlock = fn.currentBlock();
        String isNull = emitIsNull(lhs, fn);
        String rhsLbl = fn.nextLabel("coalesce.rhs");
        String mergeLbl = fn.nextLabel("coalesce.end");

        fn.emitTerminator("br i1 " + isNull + ", label %" + rhsLbl + ", label %" + mergeLbl);

        fn.startBlock(rhsLbl);
        LlvmValue rhs = convertValue(eval(expr.right(), ctx), resultType, fn);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp("coalesce");
        fn.emit(phi + " = phi " + resLlvm + " [ " + lhs.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue(resLlvm, phi, resultType);
    }

    private LlvmValue emitBinaryOp(
            TokenType op,
            LlvmValue left,
            LlvmValue right,
            SemanticType resultType,
            FunctionBuilder fn
    ) {
        if (op == TokenType.PLUS && resultType == StringSemanticType.INSTANCE) {
            LlvmValue leftStr = left.semanticType() == StringSemanticType.INSTANCE ? left : emitToString(left, fn);
            LlvmValue rightStr = right.semanticType() == StringSemanticType.INSTANCE ? right : emitToString(right, fn);
            return concatStringValues(leftStr, rightStr, fn);
        }

        if (op == TokenType.PLUS && left.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.PLUS && right.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(left, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + right.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType ptr && right.semanticType().isInteger()) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String neg = fn.nextTemp("negidx");
            String res = fn.nextTemp("psub");
            fn.emit(neg + " = sub i64 0, " + idx.operand());
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + neg);
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType(SemanticType pointee) && right.semanticType() instanceof PointerSemanticType) {
            long elemSize = model.layout().sizeOf(pointee).orElseThrow();
            String li = fn.nextTemp("p1");
            String ri = fn.nextTemp("p2");
            String diff = fn.nextTemp("pdiff");
            String scaled = fn.nextTemp("pscaled");
            fn.emit(li + " = ptrtoint ptr " + left.operand() + " to i64");
            fn.emit(ri + " = ptrtoint ptr " + right.operand() + " to i64");
            fn.emit(diff + " = sub i64 " + li + ", " + ri);
            fn.emit(scaled + " = sdiv exact i64 " + diff + ", " + elemSize);
            return new LlvmValue("i64", scaled, PrimitiveType.LONG);
        }

        if (op == TokenType.STRICT_EQ || op == TokenType.STRICT_DIFF) {
            String pred = (op == TokenType.STRICT_DIFF) ? "ne" : "eq";
            String lp = extractNullablePtr(left, fn);
            String rp = extractNullablePtr(right, fn);
            String res = fn.nextTemp("ideq");
            fn.emit(res + " = icmp " + pred + " ptr " + lp + ", " + rp);
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }
        if (op == TokenType.EQ || op == TokenType.DIFF) {
            return emitEqualityComparison(left, right, op == TokenType.DIFF, fn);
        }
        if (op == TokenType.LT || op == TokenType.LE || op == TokenType.GT || op == TokenType.GE) {
            return emitRelationalComparison(op, left, right, fn);
        }
        if (op == TokenType.BIT_LSHIFT || op == TokenType.BIT_RSHIFT) {
            LlvmValue rConv = convertValue(right, left.semanticType(), fn);
            String inst = op == TokenType.BIT_LSHIFT ? "shl"
                    : (left.semanticType().isSignedInteger() ? "ashr" : "lshr");
            String res = fn.nextTemp("sh");
            fn.emit(res + " = " + inst + " " + left.llvmType() + " " + left.operand() + ", " + rConv.operand());
            return new LlvmValue(left.llvmType(), res, left.semanticType());
        }

        LlvmValue lConv = convertValue(left, resultType, fn);
        LlvmValue rConv = convertValue(right, resultType, fn);
        boolean isFloat = resultType.isFloating();
        boolean isSigned = resultType.isSignedInteger();

        String inst = switch (op) {
            case PLUS -> isFloat ? "fadd" : "add";
            case DASH -> isFloat ? "fsub" : "sub";
            case STAR -> isFloat ? "fmul" : "mul";
            case SLASH -> isFloat ? "fdiv" : (isSigned ? "sdiv" : "udiv");
            case PERCENT -> isFloat ? "frem" : (isSigned ? "srem" : "urem");
            case AMPERSAND -> "and";
            case BAR -> "or";
            case XOR -> "xor";
            default -> throw new UnsupportedOperationException("Unsupported binary operator: " + op);
        };

        String res = fn.nextTemp("bin");
        fn.emit(res + " = " + inst + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        return new LlvmValue(lConv.llvmType(), res, resultType);
    }

    private LlvmValue emitEqualityComparison(LlvmValue left, LlvmValue right, boolean negate, FunctionBuilder fn) {
        // OO reference types (class, interface, object)
        if (left.semanticType() instanceof CompositeSemanticType lc && lc.isClass()
                && right.semanticType() instanceof CompositeSemanticType rc && rc.isClass()) {
            Optional<FunctionSymbol> customEq = findCustomClassEquals(lc, rc);
            if (customEq.isPresent()) {
                return emitNullSafeClassEquals(lc, customEq.get(), left, right, negate, fn);
            }
            String pred = negate ? "ne" : "eq";
            String res = fn.nextTemp("clseq");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        // Value composites (struct / union / enum)
        if (left.semanticType() instanceof CompositeSemanticType comp && comp.isValueType()
                && right.semanticType().equals(comp)) {
            if (comp.isEnum()) {
                String res = fn.nextTemp("eeq");
                fn.emit(res + " = icmp " + (negate ? "ne " : "eq ")
                        + left.llvmType() + " " + left.operand() + ", " + right.operand());
                return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            Optional<FunctionSymbol> customEq = comp.findExactInstanceMethod("equals", List.of(comp))
                    .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
            if (customEq.isPresent()) {
                String slot = spillToTempSlot(left, fn);
                FunctionSymbol target = customEq.get();
                ensureFunctionDeclared(target);
                String eq = fn.nextTemp("ceq");
                fn.emit(eq + " = call i1 @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ", " + right.typed() + ")");
                return negateBooleanIfNeeded(eq, negate, "cne", fn);
            }
            if (comp.isUnion()) {
                runtime.declareMemcmp();
                String lSlot = spillToTempSlot(left, fn);
                String rSlot = spillToTempSlot(right, fn);
                String cmp = fn.nextTemp("ucmp");
                String res = fn.nextTemp("ueq");
                fn.emit(cmp + " = call i32 @memcmp(ptr " + lSlot + ", ptr " + rSlot + ", i64 " + comp.sizeBytes() + ")");
                fn.emit(res + " = icmp " + (negate ? "ne" : "eq") + " i32 " + cmp + ", 0");
                return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return new LlvmValue("i1", negate ? "false" : "true", PrimitiveType.BOOLEAN);
            }
            String acc = null;
            for (FieldSymbol field : fields) {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String lf = fn.nextTemp("lf");
                String rf = fn.nextTemp("rf");
                fn.emit(lf + " = extractvalue " + comp.llvmTypeName() + " " + left.operand() + ", " + field.fieldIndex());
                fn.emit(rf + " = extractvalue " + comp.llvmTypeName() + " " + right.operand() + ", " + field.fieldIndex());
                LlvmValue feq = emitEqualityComparison(
                        new LlvmValue(fLlvm, lf, field.type()),
                        new LlvmValue(fLlvm, rf, field.type()),
                        false,
                        fn
                );
                if (acc == null) {
                    acc = feq.operand();
                } else {
                    String combined = fn.nextTemp("seq");
                    fn.emit(combined + " = and i1 " + acc + ", " + feq.operand());
                    acc = combined;
                }
            }
            return negateBooleanIfNeeded(acc, negate, "sne", fn);
        }

        if (left.semanticType() == StringSemanticType.INSTANCE && right.semanticType() == StringSemanticType.INSTANCE) {
            runtime.requireStrEq();
            String eq = fn.nextTemp("streq");
            fn.emit(eq + " = call i1 @" + LlvmRuntimeEmitter.STR_EQ_FN + "(" + left.typed() + ", " + right.typed() + ")");
            return negateBooleanIfNeeded(eq, negate, "strne", fn);
        }

        if (left.semanticType() instanceof SliceSemanticType && right.semanticType() instanceof SliceSemanticType) {
            String lp = fn.nextTemp("lp"), ll = fn.nextTemp("ll");
            String rp = fn.nextTemp("rp"), rl = fn.nextTemp("rl");
            String peq = fn.nextTemp("peq"), leq = fn.nextTemp("leq"), both = fn.nextTemp("seq");
            fn.emit(lp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(ll + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(rl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(peq + " = icmp eq ptr " + lp + ", " + rp);
            fn.emit(leq + " = icmp eq i64 " + ll + ", " + rl);
            fn.emit(both + " = and i1 " + peq + ", " + leq);
            return negateBooleanIfNeeded(both, negate, "sne", fn);
        }

        if (TypeCompatibility.isDelegateType(left.semanticType())
                && TypeCompatibility.isDelegateType(right.semanticType())) {
            String lf = fn.nextTemp("dlf"), le = fn.nextTemp("dle");
            String rf = fn.nextTemp("drf"), re = fn.nextTemp("dre");
            String feq = fn.nextTemp("dfeq"), eeq = fn.nextTemp("deeq"), both = fn.nextTemp("deq");
            fn.emit(lf + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(le + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rf + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(re + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(feq + " = icmp eq ptr " + lf + ", " + rf);
            fn.emit(eeq + " = icmp eq ptr " + le + ", " + re);
            fn.emit(both + " = and i1 " + feq + ", " + eeq);
            return negateBooleanIfNeeded(both, negate, "dne", fn);
        }
        if (left.semanticType() instanceof ManagedRefSemanticType(SemanticType target)
                && right.semanticType() instanceof ManagedRefSemanticType(SemanticType target1)) {
            String aNullLbl = fn.nextLabel("refeq.anull");
            String aNonNullLbl = fn.nextLabel("refeq.anonnull");
            String derefLbl = fn.nextLabel("refeq.deref");
            String doneLbl = fn.nextLabel("refeq.done");

            String aIsNull = fn.nextTemp("a.isnull");
            fn.emit(aIsNull + " = icmp eq ptr " + left.operand() + ", null");
            fn.emitTerminator("br i1 " + aIsNull + ", label %" + aNullLbl + ", label %" + aNonNullLbl);

            fn.startBlock(aNullLbl);
            String bIsNull1 = fn.nextTemp("b.isnull1");
            fn.emit(bIsNull1 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(aNonNullLbl);
            String bIsNull2 = fn.nextTemp("b.isnull2");
            fn.emit(bIsNull2 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br i1 " + bIsNull2 + ", label %" + doneLbl + ", label %" + derefLbl);

            fn.startBlock(derefLbl);
            LlvmValue av = loadSlot(left.operand(), target, "a.val", fn);
            LlvmValue bv = loadSlot(right.operand(), target1, "b.val", fn);
            LlvmValue eqVal = emitEqualityComparison(av, bv, false, fn);
            String derefEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("refeq");
            fn.emit(phi + " = phi i1 [ " + bIsNull1 + ", %" + aNullLbl + " ], [ false, %"
                    + aNonNullLbl + " ], [ " + eqVal.operand() + ", %" + derefEnd + " ]");
            return negateBooleanIfNeeded(phi, negate, "refne", fn);
        }

        if (left.semanticType() == DynamicValueType.INSTANCE && right.semanticType() == NullType.INSTANCE) {
            return negateBooleanIfNeeded(emitIsNull(left, fn), negate, "dne", fn);
        }
        if (right.semanticType() == DynamicValueType.INSTANCE && left.semanticType() == NullType.INSTANCE) {
            return negateBooleanIfNeeded(emitIsNull(right, fn), negate, "dne", fn);
        }
        if (left.semanticType().isNullable() || right.semanticType().isNullable()) {
            String pred = negate ? "ne" : "eq";
            String lp = extractNullablePtr(left, fn);
            String rp = extractNullablePtr(right, fn);
            String res = fn.nextTemp("peq");
            fn.emit(res + " = icmp " + pred + " ptr " + lp + ", " + rp);
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        if (isMixedSignedUnsigned(left.semanticType(), right.semanticType())) {
            return emitMixedSignedUnsignedComparison(negate ? TokenType.DIFF : TokenType.EQ, left, right, fn);
        }

        SemanticType common = resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");
        if (common == PrimitiveType.DECIMAL) {
            runtime.requireF128Cmp();
            String ord = fn.nextTemp("qcmp");
            fn.emit(ord + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + lConv.operand() + ", fp128 " + rConv.operand() + ")");
            fn.emit(res + " = icmp " + (negate ? "ne " : "eq ") + "i32 " + ord + ", 0");
        } else if (common.isFloating()) {
            fn.emit(res + " = fcmp " + (negate ? "one " : "oeq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            fn.emit(res + " = icmp " + (negate ? "ne " : "eq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private Optional<FunctionSymbol> findCustomClassEquals(CompositeSemanticType left, CompositeSemanticType right) {
        if (left.equals(right)) {
            Optional<FunctionSymbol> exact = left.findExactInstanceMethod("equals", List.of(left))
                    .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
            if (exact.isPresent()) {
                return exact;
            }
        }
        return left.findExactInstanceMethod("equals", List.of(ObjectSemanticType.INSTANCE))
                .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitNullSafeClassEquals(
            CompositeSemanticType leftClass,
            FunctionSymbol eqMethod,
            LlvmValue left,
            LlvmValue right,
            boolean negate,
            FunctionBuilder fn
    ) {
        String aNullLbl = fn.nextLabel("clseq.anull");
        String aNonNullLbl = fn.nextLabel("clseq.anonnull");
        String callLbl = fn.nextLabel("clseq.call");
        String doneLbl = fn.nextLabel("clseq.done");

        String aIsNull = fn.nextTemp("a.isnull");
        fn.emit(aIsNull + " = icmp eq ptr " + left.operand() + ", null");
        fn.emitTerminator("br i1 " + aIsNull + ", label %" + aNullLbl + ", label %" + aNonNullLbl);

        fn.startBlock(aNullLbl);
        String bIsNull1 = fn.nextTemp("b.isnull1");
        fn.emit(bIsNull1 + " = icmp eq ptr " + right.operand() + ", null");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(aNonNullLbl);
        String bIsNull2 = fn.nextTemp("b.isnull2");
        fn.emit(bIsNull2 + " = icmp eq ptr " + right.operand() + ", null");
        fn.emitTerminator("br i1 " + bIsNull2 + ", label %" + doneLbl + ", label %" + callLbl);

        fn.startBlock(callLbl);
        LlvmValue eqRes = emitClassMethodCall(leftClass, eqMethod, left.operand(), List.of(right), null, fn);
        String callEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String phi = fn.nextTemp("clseq");
        fn.emit(phi + " = phi i1 [ " + bIsNull1 + ", %" + aNullLbl + " ], [ false, %"
                + aNonNullLbl + " ], [ " + eqRes.operand() + ", %" + callEnd + " ]");
        return negateBooleanIfNeeded(phi, negate, "clsne", fn);
    }

    private LlvmValue emitRelationalComparison(TokenType op, LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        if (left.semanticType() instanceof PointerSemanticType) {
            String pred = switch (op) {
                case LT -> "ult";
                case LE -> "ule";
                case GT -> "ugt";
                case GE -> "uge";
                default -> throw new IllegalStateException();
            };
            String res = fn.nextTemp("pcmp");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        if (isMixedSignedUnsigned(left.semanticType(), right.semanticType())) {
            return emitMixedSignedUnsignedComparison(op, left, right, fn);
        }

        SemanticType common = resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");

        if (common == PrimitiveType.DECIMAL) {
            runtime.requireF128Cmp();
            String ord = fn.nextTemp("qcmp");
            fn.emit(ord + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + lConv.operand() + ", fp128 " + rConv.operand() + ")");
            switch (op) {
                case LT -> fn.emit(res + " = icmp eq i32 " + ord + ", -1");
                case LE -> {
                    String le = fn.nextTemp("qle");
                    fn.emit(le + " = icmp sle i32 " + ord + ", 0");
                    fn.emit(res + " = and i1 " + le + ", true");
                }
                case GT -> fn.emit(res + " = icmp eq i32 " + ord + ", 1");
                case GE -> {
                    String ge = fn.nextTemp("qge");
                    String notU = fn.nextTemp("qnu");
                    fn.emit(ge + " = icmp sge i32 " + ord + ", 0");
                    fn.emit(notU + " = icmp ne i32 " + ord + ", 2");
                    fn.emit(res + " = and i1 " + ge + ", " + notU);
                }
                default -> throw new IllegalStateException();
            }
        } else if (common.isFloating()) {
            String pred = switch (op) {
                case LT -> "olt";
                case LE -> "ole";
                case GT -> "ogt";
                case GE -> "oge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = fcmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            boolean signed = common.isSignedInteger();
            String pred = switch (op) {
                case LT -> signed ? "slt" : "ult";
                case LE -> signed ? "sle" : "ule";
                case GT -> signed ? "sgt" : "ugt";
                case GE -> signed ? "sge" : "uge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = icmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private boolean isMixedSignedUnsigned(SemanticType left, SemanticType right) {
        return left instanceof PrimitiveType lp && right instanceof PrimitiveType rp
                && lp.isInteger() && rp.isInteger()
                && lp.isSignedInteger() != rp.isSignedInteger();
    }

    private LlvmValue emitMixedSignedUnsignedComparison(
            TokenType op,
            LlvmValue left,
            LlvmValue right,
            FunctionBuilder fn
    ) {
        boolean leftSigned = left.semanticType().isSignedInteger();
        LlvmValue signedVal = leftSigned ? left : right;
        LlvmValue unsignedVal = leftSigned ? right : left;
        TokenType normalizedOp = leftSigned ? op : switch (op) {
            case LT -> TokenType.GT;
            case LE -> TokenType.GE;
            case GT -> TokenType.LT;
            case GE -> TokenType.LE;
            case EQ, DIFF -> op;
            default -> throw new IllegalStateException("Unexpected comparison op: " + op);
        };

        int sBits = LlvmTypeMapper.intBitWidth((PrimitiveType) signedVal.semanticType());
        int uBits = LlvmTypeMapper.intBitWidth((PrimitiveType) unsignedVal.semanticType());
        int wideBits = Math.max(sBits, uBits);
        String wideType = "i" + wideBits;

        String isNeg = fn.nextTemp("sneg");
        fn.emit(isNeg + " = icmp slt " + signedVal.typed() + ", 0");

        String sWide = widenInteger(signedVal.operand(), sBits, wideBits, true, fn);
        String uWide = widenInteger(unsignedVal.operand(), uBits, wideBits, false, fn);

        String pred = switch (normalizedOp) {
            case EQ -> "eq";
            case DIFF -> "ne";
            case LT -> "ult";
            case LE -> "ule";
            case GT -> "ugt";
            case GE -> "uge";
            default -> throw new IllegalStateException("Unexpected comparison op: " + normalizedOp);
        };
        boolean resultWhenNeg = (normalizedOp == TokenType.DIFF || normalizedOp == TokenType.LT || normalizedOp == TokenType.LE);

        String magCmp = fn.nextTemp("sucmp");
        String res = fn.nextTemp("sures");
        fn.emit(magCmp + " = icmp " + pred + " " + wideType + " " + sWide + ", " + uWide);
        fn.emit(res + " = select i1 " + isNeg + ", i1 " + resultWhenNeg + ", i1 " + magCmp);
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    // ==================== Composites, Globals & Startup ====================

    private void emitStaticFieldDeclarations(Statement typeDecl) {
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        boolean isLinkonceOwner = isLinkonceType(owner);
        for (FieldSymbol field : owner.staticFields()) {
            String rawName = NameMangler.mangleStaticField(owner, field);
            String llvmName = "@" + rawName;
            String llvmType = LlvmTypeMapper.map(field.type());
            staticFieldAddresses.put(field, llvmName);
            boolean isPriv = field.isPrivate() || owner.modifiers().contains(TokenType.KW_PRIVATE);
            addGlobalDef(rawName, isLinkonceOwner && !isPriv, isPriv, "global " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type()));
        }
        if (owner.isEnum()) {
            for (CompositeSemanticType.EnumVariantInfo variant : owner.enumVariants()) {
                for (FieldSymbol field : variant.fields()) {
                    String llvmName = "@" + NameMangler.mangleEnumVariantField(owner, variant, field);
                    String llvmType = LlvmTypeMapper.map(field.type());
                    staticFieldAddresses.put(field, llvmName);
                    module.addGlobalDefinition(llvmName + " = internal global " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type()));
                }
            }
        }
    }

    private void emitGlobalInitializerFunction(
            List<VariableDeclarationStatement> globalDecls,
            List<Statement> typeDecls
    ) {
        boolean anyGlobalInit = globalDecls.stream()
                .flatMap(d -> d.declarators().stream())
                .anyMatch(d -> d.initializer() != null);
        boolean anyStaticFieldInit = typeDecls.stream()
                .flatMap(d -> getCompositeMembers(d).stream())
                .anyMatch(m -> {
                    if (m instanceof VariableDeclarationStatement v) {
                        return v.declarators().stream().anyMatch(dec -> dec.initializer() != null
                                && model.getFieldDeclaration(dec).map(FieldSymbol::isStatic).orElse(false));
                    }
                    if (m instanceof PropertyDeclarationStatement p && p.initializer() != null) {
                        return model.getPropertyDeclaration(p)
                                .map(pi -> pi.isStatic() && pi.hasBackingField())
                                .orElse(false);
                    }
                    return false;
                });
        boolean anyEnumDataInit = typeDecls.stream()
                .filter(EnumDeclarationStatement.class::isInstance)
                .anyMatch(d -> {
                    CompositeSemanticType e = getCompositeOwner(d);
                    boolean hasEnumFields = !e.instanceFields().isEmpty() && !e.enumVariants().isEmpty();
                    boolean hasVariantFields = e.enumVariants().stream().anyMatch(v -> !v.fields().isEmpty());
                    return hasEnumFields || hasVariantFields;
                });

        if (!anyGlobalInit && !anyStaticFieldInit && !anyEnumDataInit) {
            return;
        }

        hasGlobalInitializer = true;
        String initFnName = currentGlobalInitFnName();
        model.setModuleInitFunctionName(initFnName);
        String linkage = model.moduleId().isAnonymous() ? "internal " : "";
        FunctionBuilder fn = new FunctionBuilder("define " + linkage + "void @" + initFnName + "()");
        CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID);

        for (Statement typeDecl : typeDecls) {
            CompositeSemanticType owner = getCompositeOwner(typeDecl);
            CodegenContext typeCtx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, null, owner);
            for (Statement member : getCompositeMembers(typeDecl)) {
                if (member instanceof VariableDeclarationStatement fieldDecl) {
                    for (VariableDeclarator declarator : fieldDecl.declarators()) {
                        if (declarator.initializer() == null) {
                            continue;
                        }
                        FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                        if (field.isStatic()) {
                            emitStaticFieldInitOnceIfGeneric(field, declarator.initializer(), typeCtx);
                        }
                    }
                } else if (member instanceof PropertyDeclarationStatement propDecl && propDecl.initializer() != null) {
                    Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getPropertyDeclaration(propDecl);
                    if (propOpt.isPresent() && propOpt.get().isStatic() && propOpt.get().hasBackingField()) {
                        FieldSymbol bf = propOpt.get().backingField().orElseThrow();
                        emitStaticFieldInitOnceIfGeneric(bf, propDecl.initializer(), typeCtx);
                    }
                }
            }
            if (typeDecl instanceof EnumDeclarationStatement enumDecl) {
                emitEnumDataInitialization(enumDecl, fn);
            }
        }

        for (VariableDeclarationStatement decl : globalDecls) {
            for (VariableDeclarator declarator : decl.declarators()) {
                if (declarator.initializer() == null) {
                    continue;
                }
                VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow();
                storeInitializedSlot(declarator.initializer(), sym.type(), globalAddresses.get(sym), ctx);
            }
        }

        if (!fn.isTerminated()) {
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    private void emitStaticFieldInitOnceIfGeneric(FieldSymbol field, Expression init, CodegenContext typeCtx) {
        if (!isLinkonceType(field.owner()) || field.isPrivate()) {
            storeInitializedSlot(init, field.type(), resolveStaticFieldAddress(field), typeCtx);
            return;
        }
        FunctionBuilder fn = typeCtx.fn();
        String guardRaw = "__mar_sinit_once_" + NameMangler.mangleStaticField(field.owner(), field);
        addGlobalDef(guardRaw, true, false, "global i1 false");
        String done = fn.nextTemp("sinit.done");
        String doLbl = fn.nextLabel("sinit.do");
        String skipLbl = fn.nextLabel("sinit.skip");
        fn.emit(done + " = load i1, ptr @" + guardRaw);
        fn.emitTerminator("br i1 " + done + ", label %" + skipLbl + ", label %" + doLbl);

        fn.startBlock(doLbl);
        fn.emit("store i1 true, ptr @" + guardRaw);
        storeInitializedSlot(init, field.type(), resolveStaticFieldAddress(field), typeCtx);
        fn.emitTerminator("br label %" + skipLbl);

        fn.startBlock(skipLbl);
    }

    private void emitCompositeMembers(Statement typeDecl) {
        if (typeDecl instanceof EnumDeclarationStatement enumDecl) {
            emitEnumMembers(enumDecl);
            return;
        }
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        List<Statement> members = getCompositeMembers(typeDecl);

        if (!owner.isInterface()) {
            emitCompositeFieldInitializer(owner, members);
        }

        for (Statement member : members) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                FunctionSymbol sym = (FunctionSymbol) model.getSymbol(ctor).orElseThrow();
                boolean priv = sym.modifiers().contains(TokenType.KW_PRIVATE) || owner.modifiers().contains(TokenType.KW_PRIVATE);
                emitCallableDefinition(
                        owner, sym, NameMangler.mangleFunction(sym, model),
                        ctor.parameters(), ctor.body(), true, priv, false,
                        owner.isClass() ? ctor : null
                );
            } else if (member instanceof FunctionDeclarationStatement method
                    && !method.isGeneric()
                    && method.body() != null
                    && model.getSymbol(method).isPresent()) {
                FunctionSymbol sym = getFunctionSymbol(method);
                boolean priv = sym.modifiers().contains(TokenType.KW_PRIVATE) || owner.modifiers().contains(TokenType.KW_PRIVATE);
                emitCallableDefinition(
                        owner, sym, NameMangler.mangleFunction(sym, model),
                        method.parameters(), method.body(), !model.isStaticMethod(sym), priv, false, null
                );
            } else if (member instanceof PropertyDeclarationStatement propDecl) {
                emitPropertyAccessors(owner, propDecl);
            }
        }

        if (owner.isRecord()) {
            emitSynthesizedRecordMembers(owner);
        }
    }

    private void emitSynthesizedRecordMembers(CompositeSemanticType owner) {
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
        owner.synthesizedCanonicalConstructor().ifPresent(ctor -> emitSynthesizedRecordConstructor(owner, ctor, ownerPrivate));
        for (var entry : owner.synthesizedAccessors().entrySet()) {
            FunctionSymbol accessor = entry.getKey();
            FieldSymbol field = entry.getValue();
            boolean priv = ownerPrivate || accessor.modifiers().contains(TokenType.KW_PRIVATE);
            emitSynthesizedRecordAccessor(owner, accessor, field, priv);
        }
        owner.synthesizedEquals().ifPresent(eq -> emitSynthesizedRecordEquals(owner, eq, ownerPrivate));
        owner.synthesizedHashCode().ifPresent(hc -> emitSynthesizedRecordHashCode(owner, hc, ownerPrivate));
        owner.synthesizedToString().ifPresent(ts -> emitSynthesizedRecordToString(owner, ts, ownerPrivate));
    }

    private void emitSynthesizedRecordConstructor(
            CompositeSemanticType owner,
            FunctionSymbol ctor,
            boolean internalLinkage
    ) {
        String mangled = NameMangler.mangleMemberFunction(owner, ctor, true, false);
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        List<FieldSymbol> fields = owner.instanceFields();

        StringBuilder params = new StringBuilder("ptr %this");
        for (int i = 0; i < fields.size(); i++) {
            params.append(", ").append(LlvmTypeMapper.map(fields.get(i).type())).append(" %arg.").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("void", mangled, params.toString(), internalLinkage, linkonce, false));
        for (int i = 0; i < fields.size(); i++) {
            FieldSymbol field = fields.get(i);
            String fPtr = emitFieldPtr("%this", owner, field, fn);
            emitStore(LlvmTypeMapper.map(field.type()), "%arg." + i, fPtr, owner.isPacked(), fn);
        }
        fn.emitTerminator("ret void");
        module.addFunction(fn);
    }

    private void emitSynthesizedRecordAccessor(
            CompositeSemanticType owner,
            FunctionSymbol accessor,
            FieldSymbol field,
            boolean internalLinkage
    ) {
        String mangled = NameMangler.mangleMemberFunction(owner, accessor, false, false);
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        String retLlvm = LlvmTypeMapper.map(field.type());

        FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader(retLlvm, mangled, "ptr %this", internalLinkage, linkonce, false));
        String fPtr = emitFieldPtr("%this", owner, field, fn);
        LlvmValue loaded = loadSlot(fPtr, field.type(), field.name(), owner.isPacked(), fn);
        fn.emitTerminator("ret " + loaded.typed());
        module.addFunction(fn);
    }

    private void emitSynthesizedRecordEquals(
            CompositeSemanticType owner,
            FunctionSymbol eqMethod,
            boolean internalLinkage
    ) {
        String mangled = NameMangler.mangleMemberFunction(owner, eqMethod, false, false);
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        String otherLlvm = LlvmTypeMapper.map(owner);
        List<FieldSymbol> fields = owner.instanceFields();

        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader("i1", mangled, "ptr %this, " + otherLlvm + " %other", internalLinkage, linkonce, false)
        );

        String falseLbl = fn.nextLabel("req.false");
        if (owner.isClass()) {
            String sameLbl = fn.nextLabel("req.same");
            String checkNullLbl = fn.nextLabel("req.chknull");
            String compareLbl = fn.nextLabel("req.cmp");

            String samePtr = fn.nextTemp("same");
            fn.emit(samePtr + " = icmp eq ptr %this, %other");
            fn.emitTerminator("br i1 " + samePtr + ", label %" + sameLbl + ", label %" + checkNullLbl);

            fn.startBlock(sameLbl);
            fn.emitTerminator("ret i1 true");

            fn.startBlock(checkNullLbl);
            String isNull = fn.nextTemp("isnull");
            fn.emit(isNull + " = icmp eq ptr %other, null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + falseLbl + ", label %" + compareLbl);

            fn.startBlock(compareLbl);
        }

        if (fields.isEmpty()) {
            fn.emitTerminator("ret i1 true");
            if (owner.isClass()) {
                fn.startBlock(falseLbl);
                fn.emitTerminator("ret i1 false");
            }
            module.addFunction(fn);
            return;
        }

        for (FieldSymbol field : fields) {
            LlvmValue lf = loadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), "l." + field.name(), fn);
            LlvmValue rf;
            if (owner.isClass()) {
                rf = loadSlot(emitFieldPtr("%other", owner, field, fn), field.type(), "r." + field.name(), fn);
            } else {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String rv = fn.nextTemp("r." + sanitizeHint(field.name()));
                fn.emit(rv + " = extractvalue " + owner.llvmTypeName() + " %other, " + field.fieldIndex());
                rf = new LlvmValue(fLlvm, rv, field.type());
            }
            LlvmValue feq = emitEqualityComparison(lf, rf, false, fn);
            String nextLbl = fn.nextLabel("req.next");
            fn.emitTerminator("br i1 " + feq.operand() + ", label %" + nextLbl + ", label %" + falseLbl);
            fn.startBlock(nextLbl);
        }

        fn.emitTerminator("ret i1 true");
        fn.startBlock(falseLbl);
        fn.emitTerminator("ret i1 false");
        module.addFunction(fn);
    }

    private void emitSynthesizedRecordHashCode(
            CompositeSemanticType owner,
            FunctionSymbol hashMethod,
            boolean internalLinkage
    ) {
        String mangled = NameMangler.mangleMemberFunction(owner, hashMethod, false, false);
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        List<FieldSymbol> fields = owner.instanceFields();

        FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("i64", mangled, "ptr %this", internalLinkage, linkonce, false));
        if (fields.isEmpty()) {
            fn.emitTerminator("ret i64 0");
            module.addFunction(fn);
            return;
        }

        String acc = "17";
        for (FieldSymbol field : fields) {
            LlvmValue fv = loadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), field.name(), fn);
            LlvmValue fh = emitHashCode(fv, fn);
            String mul = fn.nextTemp("hm");
            String add = fn.nextTemp("ha");
            fn.emit(mul + " = mul i64 " + acc + ", 31");
            fn.emit(add + " = add i64 " + mul + ", " + fh.operand());
            acc = add;
        }
        fn.emitTerminator("ret i64 " + acc);
        module.addFunction(fn);
    }

    private void emitSynthesizedRecordToString(
            CompositeSemanticType owner,
            FunctionSymbol strMethod,
            boolean internalLinkage
    ) {
        String mangled = NameMangler.mangleMemberFunction(owner, strMethod, false, false);
        boolean linkonce = isLinkonceType(owner) && !internalLinkage;
        List<FieldSymbol> fields = owner.instanceFields();

        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader(LlvmTypeMapper.SLICE_LLVM_TYPE, mangled, "ptr %this", internalLinkage, linkonce, false)
        );
        if (fields.isEmpty()) {
            LlvmValue empty = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(owner.name() + "{}"), fn);
            fn.emitTerminator("ret " + empty.typed());
            module.addFunction(fn);
            return;
        }

        runtime.requireStrConcat();
        LlvmValue acc = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(owner.name() + "{"), fn);
        for (int i = 0; i < fields.size(); i++) {
            FieldSymbol field = fields.get(i);
            LlvmValue lbl = LlvmRuntimeEmitter.buildConstantStringValue(
                    module.internString((i == 0 ? "" : ", ") + field.name() + "="), fn
            );
            String p1 = fn.nextTemp("st.p");
            fn.emit(p1 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + acc.typed() + ", " + lbl.typed() + ")");
            LlvmValue fv = loadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), field.name(), fn);
            LlvmValue fStr = emitToString(fv, fn);
            String p2 = fn.nextTemp("st.v");
            fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + fStr.typed() + ")");
            acc = new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, p2, StringSemanticType.INSTANCE);
        }
        LlvmValue close = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("}"), fn);
        String done = fn.nextTemp("st.end");
        fn.emit(done + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + acc.typed() + ", " + close.typed() + ")");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + done);
        module.addFunction(fn);
    }

    private LlvmValue emitNullableRefMethodCall(
            LlvmValue recv,
            FunctionSymbol target,
            FunctionBuilder fn,
            Supplier<LlvmValue> nonNullDispatch
    ) {
        if (target.signature().parameterTypes().isEmpty() && !target.isVariadic()) {
            if ("toString".equals(target.name()) && target.signature().returnType() == StringSemanticType.INSTANCE) {
                StringGlobal nul = module.internString("null");
                String isNull = emitIsNull(recv, fn);
                String nullLbl = fn.nextLabel("ns.null");
                String callLbl = fn.nextLabel("ns.call");
                String doneLbl = fn.nextLabel("ns.done");
                fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + callLbl);

                fn.startBlock(nullLbl);
                LlvmValue nulStr = LlvmRuntimeEmitter.buildConstantStringValue(nul, fn);
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(callLbl);
                LlvmValue res = nonNullDispatch.get();
                String callEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("ns.str");
                fn.emit(phi + " = phi " + LlvmTypeMapper.SLICE_LLVM_TYPE + " [ " + nulStr.operand() + ", %" + nullLbl
                        + " ], [ " + res.operand() + ", %" + callEnd + " ]");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, phi, StringSemanticType.INSTANCE);
            }
            if ("hashCode".equals(target.name()) && target.signature().returnType() == PrimitiveType.LONG) {
                String isNull = emitIsNull(recv, fn);
                String callLbl = fn.nextLabel("nh.call");
                String doneLbl = fn.nextLabel("nh.done");
                String startBlock = fn.currentBlock();
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + callLbl);

                fn.startBlock(callLbl);
                LlvmValue res = nonNullDispatch.get();
                String callEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("nh.val");
                fn.emit(phi + " = phi i64 [ 0, %" + startBlock + " ], [ " + res.operand() + ", %" + callEnd + " ]");
                return new LlvmValue("i64", phi, PrimitiveType.LONG);
            }
        }
        return nonNullDispatch.get();
    }


    // ==================== Property Codegen ====================

    private record PropertyReceiver(
            CompositeSemanticType recvOwner,
            boolean isSuper,
            boolean isStatic,
            LlvmValue ifaceVal,
            String ptrVal
    ) {
    }

    private void emitPropertyAccessors(CompositeSemanticType owner, PropertyDeclarationStatement propDecl) {
        Optional<CompositeSemanticType.PropertyInfo> infoOpt = model.getPropertyDeclaration(propDecl);
        if (infoOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType.PropertyInfo info = infoOpt.get();
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);

        for (PropertyAccessor acc : propDecl.accessors()) {
            if (acc.isGetter()) {
                Optional<FunctionSymbol> getterOpt = info.getter();
                if (getterOpt.isEmpty()) continue;
                FunctionSymbol sym = getterOpt.get();
                if (sym.modifiers().contains(TokenType.KW_ABSTRACT)) continue;

                boolean priv = ownerPrivate || sym.modifiers().contains(TokenType.KW_PRIVATE);
                boolean linkonce = isLinkonceType(owner) && !priv;
                String mangled = NameMangler.mangleMemberFunction(owner, sym, false, info.isStatic());
                String retLlvm = LlvmTypeMapper.map(info.type());
                String thisParam = info.isStatic() ? "" : (owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE + " %this" : "ptr %this");

                if (!acc.hasBody()) {
                    FieldSymbol bf = info.backingField().orElseThrow();
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader(retLlvm, mangled, thisParam, priv, linkonce, false));
                    String addr = info.isStatic()
                            ? resolveStaticFieldAddress(bf)
                            : emitFieldPtr("%this", owner, bf, fn);
                    LlvmValue loaded = loadSlot(addr, bf.type(), info.name(), fn);
                    fn.emitTerminator("ret " + loaded.typed());
                    module.addFunction(fn);
                } else if (acc.expressionBody() != null) {
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader(retLlvm, mangled, thisParam, priv, linkonce, false));
                    CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), info.type(), info.isStatic() ? null : "%this", owner);
                    LlvmValue val = convertValue(eval(acc.expressionBody(), ctx), info.type(), fn);
                    fn.emitTerminator("ret " + val.typed());
                    module.addFunction(fn);
                } else if (acc.blockBody() != null) {
                    emitCallableDefinition(
                            owner, sym, mangled, List.of(), acc.blockBody(),
                            !info.isStatic(), priv, false, null, false
                    );
                }
            } else {
                Optional<FunctionSymbol> setterOpt = info.setter();
                if (setterOpt.isEmpty()) continue;
                FunctionSymbol sym = setterOpt.get();
                if (sym.modifiers().contains(TokenType.KW_ABSTRACT)) continue;

                boolean priv = ownerPrivate || sym.modifiers().contains(TokenType.KW_PRIVATE);
                boolean linkonce = isLinkonceType(owner) && !priv;
                String mangled = NameMangler.mangleMemberFunction(owner, sym, false, info.isStatic());
                String valLlvm = LlvmTypeMapper.map(info.type());
                String params = info.isStatic()
                        ? valLlvm + " %arg.value"
                        : (owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr") + " %this, " + valLlvm + " %arg.value";

                if (!acc.hasBody()) {
                    FieldSymbol bf = info.backingField().orElseThrow();
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("void", mangled, params, priv, linkonce, false));
                    String addr = info.isStatic()
                            ? resolveStaticFieldAddress(bf)
                            : emitFieldPtr("%this", owner, bf, fn);
                    fn.emit("store " + valLlvm + " %arg.value, ptr " + addr);
                    fn.emitTerminator("ret void");
                    module.addFunction(fn);
                } else {
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("void", mangled, params, priv, linkonce, false));
                    Map<VariableSymbol, String> locals = new IdentityHashMap<>();
                    VariableSymbol valueSym = model.getSetterValueParameter(acc).orElseThrow();
                    String valSlot = fn.emitEntryAlloca(valLlvm, "value");
                    fn.emit("store " + valLlvm + " %arg.value, ptr " + valSlot);
                    locals.put(valueSym, valSlot);

                    CodegenContext ctx = new CodegenContext(fn, locals, PrimitiveType.VOID, info.isStatic() ? null : "%this", owner);
                    if (acc.expressionBody() != null) {
                        eval(acc.expressionBody(), ctx);
                    } else if (acc.blockBody() != null) {
                        emitStatementList(acc.blockBody().statements(), ctx);
                    }
                    if (!fn.isTerminated()) {
                        fn.emitTerminator("ret void");
                    }
                    module.addFunction(fn);
                }
            }
        }
    }

    private PropertyReceiver evalPropertyReceiver(
            Expression targetExpr,
            CompositeSemanticType.PropertyInfo prop,
            CodegenContext ctx
    ) {
        if (prop.isStatic()) {
            if (targetExpr instanceof MemberAccessExpression mem
                    && !(model.getSymbol(mem.object()).orElse(null) instanceof TypeSymbol)) {
                eval(mem.object(), ctx);
            }
            return new PropertyReceiver(prop.owner(), false, true, null, null);
        }

        if (targetExpr instanceof IdentifierExpression) {
            if (ctx.currentType != null && ctx.currentType.isInterface()) {
                return new PropertyReceiver(
                        ctx.currentType, false, false,
                        new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, ctx.thisPtr, ctx.currentType), null
                );
            }
            return new PropertyReceiver(ctx.currentType, false, false, null, ctx.thisPtr);
        }

        MemberAccessExpression mem = (MemberAccessExpression) targetExpr;
        if (mem.object() instanceof SuperExpression) {
            return new PropertyReceiver(ctx.currentType.superClass().orElseThrow(), true, false, null, ctx.thisPtr);
        }

        ResolvedMember member = model.getResolvedMember(mem).orElseThrow();
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        CompositeSemanticType recvOwner = extractCompositeOwner(rawObjType);
        if (recvOwner.isInterface()) {
            LlvmValue ifaceVal = emitInterfaceReceiver(mem.object(), member.autoDereferenced(), recvOwner, ctx);
            return new PropertyReceiver(recvOwner, false, false, ifaceVal, null);
        }
        if (recvOwner.isClass()) {
            String clsPtr = emitClassReceiverPtr(mem.object(), member.autoDereferenced(), ctx);
            return new PropertyReceiver(recvOwner, false, false, null, clsPtr);
        }
        String valPtr = (recvOwner.isEnum() && mem.object() instanceof ThisExpression)
                ? ctx.thisPtr
                : emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
        return new PropertyReceiver(recvOwner, false, false, null, valPtr);
    }

    private PropertyReceiver receiverFromEvaluatedObject(
            CompositeSemanticType recvOwner,
            LlvmValue obj,
            boolean autoDeref,
            FunctionBuilder fn
    ) {
        if (recvOwner.isInterface()) {
            LlvmValue ifaceVal = autoDeref ? loadSlot(obj.operand(), recvOwner, "iface.deref", fn) : obj;
            return new PropertyReceiver(recvOwner, false, false, ifaceVal, null);
        }
        if (recvOwner.isClass()) {
            String clsPtr = autoDeref ? loadPtr(obj.operand(), fn) : obj.operand();
            return new PropertyReceiver(recvOwner, false, false, null, clsPtr);
        }
        String valPtr = autoDeref ? obj.operand() : spillToTempSlot(obj, fn);
        return new PropertyReceiver(recvOwner, false, false, null, valPtr);
    }

    private LlvmValue emitPropertyGetWithReceiver(
            CompositeSemanticType.PropertyInfo prop,
            PropertyReceiver recv,
            FunctionBuilder fn
    ) {
        FunctionSymbol getter = prop.getter().orElseThrow(
                () -> new IllegalStateException("Missing getter for property '" + prop.name() + "'")
        );
        if (recv.isStatic()) {
            return emitDirectFunctionCall(getter, List.of(), null, fn);
        }
        if (recv.isSuper()) {
            CompositeSemanticType declOwner = model.getMemberOwner(getter).orElse(recv.recvOwner());
            if (declOwner.isInterface()) {
                return emitInterfaceDefaultDirectCall(recv.recvOwner(), declOwner, getter, recv.ptrVal(), List.of(), null, fn);
            }
            return emitInstanceMethodCall(declOwner, getter, recv.ptrVal(), List.of(), null, fn);
        }
        if (recv.recvOwner().isInterface()) {
            return emitInterfaceMethodCall(recv.recvOwner(), getter, recv.ifaceVal(), List.of(), null, fn);
        }
        if (recv.recvOwner().isClass()) {
            return emitClassMethodCall(recv.recvOwner(), getter, recv.ptrVal(), List.of(), null, fn);
        }
        return emitValueMethodCall(recv.recvOwner(), getter, recv.ptrVal(), List.of(), null, fn);
    }

    private void emitPropertySetWithReceiver(
            CompositeSemanticType.PropertyInfo prop,
            PropertyReceiver recv,
            LlvmValue value,
            FunctionBuilder fn
    ) {
        FunctionSymbol setter = prop.setter().orElseThrow(
                () -> new IllegalStateException("Missing setter for property '" + prop.name() + "'")
        );
        List<LlvmValue> args = List.of(value);
        if (recv.isStatic()) {
            emitDirectFunctionCall(setter, args, null, fn);
            return;
        }
        if (recv.isSuper()) {
            CompositeSemanticType declOwner = model.getMemberOwner(setter).orElse(recv.recvOwner());
            if (declOwner.isInterface()) {
                emitInterfaceDefaultDirectCall(recv.recvOwner(), declOwner, setter, recv.ptrVal(), args, null, fn);
            } else {
                emitInstanceMethodCall(declOwner, setter, recv.ptrVal(), args, null, fn);
            }
            return;
        }
        if (recv.recvOwner().isInterface()) {
            emitInterfaceMethodCall(recv.recvOwner(), setter, recv.ifaceVal(), args, null, fn);
            return;
        }
        if (recv.recvOwner().isClass()) {
            emitClassMethodCall(recv.recvOwner(), setter, recv.ptrVal(), args, null, fn);
            return;
        }
        emitValueMethodCall(recv.recvOwner(), setter, recv.ptrVal(), args, null, fn);
    }

    private LlvmValue emitPropertyAssignment(
            AssignmentExpression expr,
            CompositeSemanticType.PropertyInfo prop,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = prop.type();
        String targetLlvm = LlvmTypeMapper.map(targetType);
        PropertyReceiver recv = evalPropertyReceiver(expr.target(), prop, ctx);

        if (op == TokenType.ASSIGN) {
            LlvmValue val = (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value()))
                    ? new LlvmValue(targetLlvm, LlvmTypeMapper.zeroValue(targetType), targetType)
                    : convertValue(eval(expr.value(), ctx), targetType, fn);
            emitPropertySetWithReceiver(prop, recv, val, fn);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = emitPropertyGetWithReceiver(prop, recv, fn);
            String isNull = emitIsNull(cur, fn);
            String assignLbl = fn.nextLabel("pcoal.assign");
            String doneLbl = fn.nextLabel("pcoal.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = convertValue(eval(expr.value(), ctx), targetType, fn);
            emitPropertySetWithReceiver(prop, recv, rhs, fn);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("pcoal");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            LlvmValue cur = emitPropertyGetWithReceiver(prop, recv, fn);
            String rhsLbl = fn.nextLabel("plog.rhs");
            String doneLbl = fn.nextLabel("plog.done");
            String startBlock = fn.currentBlock();
            if (isAnd) {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = eval(expr.value(), ctx);
            emitPropertySetWithReceiver(prop, recv, rhs, fn);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("plog");
            fn.emit(phi + " = phi i1 [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue cur = emitPropertyGetWithReceiver(prop, recv, fn);
        LlvmValue rhs = eval(expr.value(), ctx);
        TokenType binOp = switch (op) {
            case PLUS_EQ -> TokenType.PLUS;
            case DASH_EQ -> TokenType.DASH;
            case STAR_EQ -> TokenType.STAR;
            case SLASH_EQ -> TokenType.SLASH;
            case PERCENT_EQ -> TokenType.PERCENT;
            case AMPERSAND_EQ -> TokenType.AMPERSAND;
            case BAR_EQ -> TokenType.BAR;
            case XOR_EQ -> TokenType.XOR;
            case BIT_LSHIFT_EQ -> TokenType.BIT_LSHIFT;
            case BIT_RSHIFT_EQ -> TokenType.BIT_RSHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + op);
        };
        LlvmValue converted = convertValue(emitBinaryOp(binOp, cur, rhs, targetType, fn), targetType, fn);
        emitPropertySetWithReceiver(prop, recv, converted, fn);
        return converted;
    }

    // ==================== Dynamic & Static 'has' / 'has set' & Delegate Codegen ====================

    private record AttrTableRef(int count, String ptrOperand) {
    }

    private record HasQuerySpec(
            String queryTagGlobal,
            int queryKind,
            String queryTargetOperand,
            String targetIfaceIdForConv
    ) {
    }

    private static final int ATTR_FLAG_READABLE = 1;
    private static final int ATTR_FLAG_WRITABLE = 2;
    private static final int ATTR_FLAG_EXPOSED = 4;
    private static final int ATTR_FLAG_IS_REF = 8;
    private static final int ATTR_FLAG_IS_RAW_FN = 16;

    private static int accessKindOf(Set<TokenType> mods) {
        if (mods.contains(TokenType.KW_PRIVATE)) return 1;
        if (mods.contains(TokenType.KW_INTERNAL)) return 2;
        if (mods.contains(TokenType.KW_PROTECTED)) return 3;
        if (mods.contains(TokenType.KW_FAMILY)) return 4;
        return 0; // public (explicit or default)
    }

    private static String directoryOf(ModuleId id) {
        if (id.isAnonymous()) {
            return "";
        }
        String q = id.qualifiedName();
        int dot = q.lastIndexOf('.');
        return dot < 0 ? "" : q.substring(0, dot);
    }

    private static boolean isAttrRefType(SemanticType type) {
        return type == ObjectSemanticType.INSTANCE
                || (type instanceof CompositeSemanticType c && c.isReferenceType());
    }

    private AttrTableRef emitAttrEntriesForType(CompositeSemanticType owner) {
        List<String> entryLiterals = new ArrayList<>();
        int nextIdx = 0;

        // 1. Instance fields (including inherited fields for classes, excluding '$field$...' property backing fields).
        for (FieldSymbol field : owner.allInstanceFields()) {
            if (field.name().startsWith("$field$")) {
                continue;
            }
            if (field.type().isError() || field.type().isVoid()) {
                continue;
            }
            if (owner.isRecord()) {
                Optional<FunctionSymbol> accOpt = owner.findExactInstanceMethod(field.name(), List.of());
                if (accOpt.isEmpty()) continue;
                FunctionSymbol accessor = accOpt.get();
                int idx = nextIdx++;
                String getterName = emitRecordAccessorAttrGetterThunk(owner, accessor, field.type(), idx);
                int accKind = accessKindOf(owner.recordComponentAccessorModifiers(field));
                boolean exposed = owner.isExposedField(field) || owner.isExposedMethod(accessor);
                int flags = ATTR_FLAG_READABLE
                        | (exposed ? ATTR_FLAG_EXPOSED : 0)
                        | (isAttrRefType(field.type()) ? ATTR_FLAG_IS_REF : 0)
                        | (field.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
                entryLiterals.add(buildAttrEntryLiteral(
                        field.type(), flags, accKind, owner, "@" + getterName, "null"
                ));
                continue;
            }

            int idx = nextIdx++;
            boolean writable = !field.isConst();
            String getterName = emitFieldAttrGetterThunk(owner, field, idx);
            String setterName = writable ? "@" + emitFieldAttrSetterThunk(owner, field, idx) : "null";
            int accKind = accessKindOf(field.modifiers());
            int packedAccess = (accKind << 16) | accKind;
            boolean exposed = field.owner().isExposedField(field);
            int flags = ATTR_FLAG_READABLE
                    | (writable ? ATTR_FLAG_WRITABLE : 0)
                    | (exposed ? ATTR_FLAG_EXPOSED : 0)
                    | (isAttrRefType(field.type()) ? ATTR_FLAG_IS_REF : 0)
                    | (field.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
            entryLiterals.add(buildAttrEntryLiteral(
                    field.type(), flags, packedAccess, field.owner(), "@" + getterName, setterName
            ));
        }

        // 2. Instance properties (deduplicated across owner, superclass chain, and superinterfaces).
        Set<String> propNames = new LinkedHashSet<>();
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (CompositeSemanticType.PropertyInfo p : cur.allDeclaredProperties()) {
                if (!p.isStatic()) propNames.add(p.name());
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (CompositeSemanticType.PropertyInfo p : iface.allDeclaredProperties()) {
                if (!p.isStatic() && !p.modifiers().contains(TokenType.KW_PRIVATE)) propNames.add(p.name());
            }
        }

        for (String propName : propNames) {
            Optional<CompositeSemanticType.PropertyInfo> propOpt = owner.resolvePropertyInHierarchy(propName);
            if (propOpt.isEmpty()) continue;
            CompositeSemanticType.PropertyInfo prop = propOpt.get();
            if (prop.isStatic() || prop.type().isError() || prop.type().isVoid()) continue;

            FunctionSymbol getterSym = prop.getter().orElse(null);
            if (getterSym != null && isCrossModulePrivateMethod(getterSym)) {
                getterSym = null;
            }
            FunctionSymbol setterSym = prop.setter().orElse(null);
            if (setterSym != null && isCrossModulePrivateMethod(setterSym)) {
                setterSym = null;
            }
            if (getterSym == null && setterSym == null) continue;

            int idx = nextIdx++;
            String getterPtr = getterSym != null
                    ? "@" + emitPropertyAttrGetterThunk(owner, prop, getterSym, idx)
                    : "null";
            String setterPtr = setterSym != null
                    ? "@" + emitPropertyAttrSetterThunk(owner, prop, setterSym, idx)
                    : "null";

            int getAcc = getterSym != null ? accessKindOf(getterSym.modifiers()) : 1;
            int setAcc = setterSym != null ? accessKindOf(setterSym.modifiers()) : 1;
            int packedAccess = (setAcc << 16) | getAcc;
            boolean exposed = isPropertyExposedInHierarchy(owner, propName);
            int flags = (getterSym != null ? ATTR_FLAG_READABLE : 0)
                    | (setterSym != null ? ATTR_FLAG_WRITABLE : 0)
                    | (exposed ? ATTR_FLAG_EXPOSED : 0)
                    | (isAttrRefType(prop.type()) ? ATTR_FLAG_IS_REF : 0)
                    | (prop.type() instanceof FunctionSemanticType ? ATTR_FLAG_IS_RAW_FN : 0);
            CompositeSemanticType propDeclOwner = getterSym != null
                    ? model.getMemberOwner(getterSym).orElse(prop.owner())
                    : model.getMemberOwner(setterSym).orElse(prop.owner());
            entryLiterals.add(buildAttrEntryLiteral(
                    prop.type(), flags, packedAccess, propDeclOwner, getterPtr, setterPtr
            ));
        }

        // 3. Concrete instance methods (exposed as read-only managed delegates Ret(P...)^).
        Set<String> methodNames = new LinkedHashSet<>();
        cur = owner;
        visited.clear();
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.allDeclaredInstanceMethods()) methodNames.add(m.name());
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) methodNames.add(m.name());
            }
        }
        for (String mName : methodNames) {
            if (mName.startsWith("$get$") || mName.startsWith("$set$")) continue;
            if ("toString".equals(mName) || "hashCode".equals(mName) || "equals".equals(mName)) continue;
            for (FunctionSymbol m : owner.resolveInstanceMethodsInHierarchy(mName)) {
                if (m.modifiers().contains(TokenType.KW_ABSTRACT) || m.isVariadic()) continue;
                if (isCrossModulePrivateMethod(m)) continue;
                if (hasErrorInSignature(m.signature())) continue;

                CompositeSemanticType declOwner = model.getMemberOwner(m).orElse(owner);
                SemanticType delType = new ManagedRefSemanticType(m.signature());
                int idx = nextIdx++;
                String getterName = emitMethodAttrGetterThunk(owner, m, idx);
                int accKind = accessKindOf(m.modifiers());
                boolean exposed = isMethodExposedInHierarchy(owner, m);
                int flags = ATTR_FLAG_READABLE | (exposed ? ATTR_FLAG_EXPOSED : 0);
                entryLiterals.add(buildAttrEntryLiteral(
                        delType, flags, accKind, declOwner, "@" + getterName, "null"
                ));
            }
        }

        if (entryLiterals.isEmpty()) {
            return new AttrTableRef(0, "null");
        }
        String tableName = "@" + NameMangler.mangleAttrEntries(owner);
        module.addGlobalDefinition(
                tableName + " = internal constant [" + entryLiterals.size() + " x "
                        + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + "] [ "
                        + String.join(", ", entryLiterals) + " ]"
        );
        return new AttrTableRef(entryLiterals.size(), tableName);
    }

    private boolean isCrossModulePrivateMethod(FunctionSymbol sym) {
        if (!sym.modifiers().contains(TokenType.KW_PRIVATE)) {
            return false;
        }
        CompositeSemanticType declOwner = model.getMemberOwner(sym).orElse(null);
        return declOwner != null && !isDefinedInThisModule(declOwner);
    }

    private boolean hasErrorInSignature(FunctionSemanticType sig) {
        if (sig.returnType().isError()) return true;
        for (SemanticType p : sig.parameterTypes()) {
            if (p.isError()) return true;
        }
        return false;
    }

    private boolean isPropertyExposedInHierarchy(CompositeSemanticType owner, String propName) {
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            Optional<CompositeSemanticType.PropertyInfo> p = cur.resolveProperty(propName);
            if (p.isPresent() && cur.isExposedProperty(p.get())) {
                return true;
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            Optional<CompositeSemanticType.PropertyInfo> p = iface.resolveProperty(propName);
            if (p.isPresent() && iface.isExposedProperty(p.get())) {
                return true;
            }
        }
        return false;
    }

    private boolean isMethodExposedInHierarchy(CompositeSemanticType owner, FunctionSymbol sigMethod) {
        CompositeSemanticType cur = owner;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            for (FunctionSymbol m : cur.resolveInstanceMethods(sigMethod.name())) {
                if (m.hasSameParameterSignature(sigMethod) && cur.isExposedMethod(m)) {
                    return true;
                }
            }
            cur = cur.superClass().orElse(null);
        }
        for (CompositeSemanticType iface : owner.allSuperInterfaces()) {
            for (FunctionSymbol m : iface.resolveInstanceMethods(sigMethod.name())) {
                if (m.hasSameParameterSignature(sigMethod) && iface.isExposedMethod(m)) {
                    return true;
                }
            }
        }
        return false;
    }

    private String buildAttrEntryLiteral(
            SemanticType attrType,
            int flags,
            int packedAccess,
            CompositeSemanticType declOwner,
            String getterPtr,
            String setterPtr
    ) {
        StringGlobal tagStr = module.internString(NameMangler.encodeType(attrType));

        String attrTiPtr = "null";
        String attrIfaceIdPtr = "null";
        if (attrType instanceof CompositeSemanticType comp && !comp.isAnnotation()) {
            ensureTypeInfoDeclared(comp);
            attrTiPtr = "@" + NameMangler.mangleTypeInfo(comp);
            if (comp.isInterface()) {
                ensureIfaceIdDeclared(comp);
                attrIfaceIdPtr = "@" + NameMangler.mangleIfaceId(comp);
            }
        } else if (attrType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType()) {
            ensureTypeInfoDeclared(comp);
            attrTiPtr = "@" + NameMangler.mangleTypeInfo(comp);
        }

        ensureTypeInfoDeclared(declOwner);
        String ownerTiPtr = "@" + NameMangler.mangleTypeInfo(declOwner);
        StringGlobal ownerDirStr = module.internString(directoryOf(declOwner.ownerModule()));

        return LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + " { "
                + "ptr " + tagStr.globalName()
                + ", ptr " + attrTiPtr
                + ", ptr " + attrIfaceIdPtr
                + ", i32 " + flags
                + ", i32 " + packedAccess
                + ", ptr " + ownerTiPtr
                + ", ptr " + ownerDirStr.globalName()
                + ", ptr " + getterPtr
                + ", ptr " + setterPtr + " }";
    }

    private String emitFieldAttrGetterThunk(CompositeSemanticType owner, FieldSymbol field, int idx) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        String fieldPtr = emitFieldPtr("%obj", owner, field, fn);
        LlvmValue val = loadSlot(fieldPtr, field.type(), field.name(), owner.isPacked(), fn);
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitRecordAccessorAttrGetterThunk(
            CompositeSemanticType owner,
            FunctionSymbol accessor,
            SemanticType fieldType,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        LlvmValue val = owner.isClass()
                ? emitClassMethodCall(owner, accessor, "%obj", List.of(), null, fn)
                : emitValueMethodCall(owner, accessor, "%obj", List.of(), null, fn);
        val = convertValue(val, fieldType, fn);
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitPropertyAttrGetterThunk(
            CompositeSemanticType owner,
            CompositeSemanticType.PropertyInfo prop,
            FunctionSymbol getterSym,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        LlvmValue val = owner.isClass()
                ? emitClassMethodCall(owner, getterSym, "%obj", List.of(), null, fn)
                : emitValueMethodCall(owner, getterSym, "%obj", List.of(), null, fn);
        val = convertValue(val, prop.type(), fn);
        emitAttrGetterStoreConverted(val, "%outBuf", "%convMode", "%targetIfaceId", fn);
        module.addFunction(fn);
        return thunkName;
    }

    private String emitMethodAttrGetterThunk(CompositeSemanticType owner, FunctionSymbol method, int idx) {
        String thunkName = NameMangler.mangleAttrGetterThunk(owner, idx);
        String tramp = emitMethodDelegateTrampoline(owner, method);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %outBuf, i32 %convMode, ptr %targetIfaceId)"
        );
        String packed = LlvmRuntimeEmitter.packDelegate(fn, "@" + tramp, "%obj", "del");
        fn.emit("store " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + packed + ", ptr %outBuf");
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    /**
     * Stores an attribute value into %outBuf applying dynamic conversion mode:
     * 0 = exact (bit-identical or class upcast ptr), 1 = to object (ptr), 2 = to interface ({ ptr, ptr }), 3 = raw fn -> delegate ({ ptr, ptr }).
     */
    private void emitAttrGetterStoreConverted(
            LlvmValue val,
            String outBuf,
            String convMode,
            String targetIfaceId,
            FunctionBuilder fn
    ) {
        SemanticType mType = val.semanticType();

        // Class -> 0/1: store ptr; 2: dyn_to_iface
        if (mType instanceof CompositeSemanticType comp && comp.isClass()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoDynToIface();
            String ifVal = fn.nextTemp("hg.ifv");
            fn.emit(ifVal + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + val.operand() + ", ptr " + targetIfaceId + ")");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifVal + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Interface -> 0: store { ptr, ptr }; 1: extract obj ptr; 2: iface_cast
        if (mType instanceof CompositeSemanticType comp && comp.isInterface()) {
            String directLbl = fn.nextLabel("hg.direct");
            String objLbl = fn.nextLabel("hg.obj");
            String ifaceLbl = fn.nextLabel("hg.iface");
            fn.emitTerminator("switch i32 " + convMode + ", label %" + directLbl
                    + " [ i32 1, label %" + objLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(directLbl);
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(objLbl);
            String objPtr = fn.nextTemp("hg.objp");
            fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit("store ptr " + objPtr + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(ifaceLbl);
            runtime.requireOoIfaceCast();
            String castVal = fn.nextTemp("hg.castv");
            fn.emit(castVal + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                    + "(" + val.typed() + ", ptr " + targetIfaceId + ")");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + castVal + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Value type implementing interfaces -> 0: store value; 2: box/enumData + lookup_itable
        if (mType instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoLookupItable();
            ensureTypeInfoDeclared(comp);
            String dataPtr;
            if (comp.isEnum()) {
                dataPtr = emitEnumDataEntryPtr(comp, val.operand(), fn);
            } else {
                runtime.declareMalloc();
                dataPtr = fn.nextTemp("hg.box");
                fn.emit(dataPtr + " = call ptr @malloc(i64 " + comp.sizeBytes() + ")");
                fn.emit("store " + val.typed() + ", ptr " + dataPtr);
            }
            String itable = fn.nextTemp("hg.it");
            fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_LOOKUP_ITABLE_FN
                    + "(ptr @" + NameMangler.mangleTypeInfo(comp) + ", ptr " + targetIfaceId + ")");
            String packed = LlvmRuntimeEmitter.packInterface(fn, dataPtr, itable, "hg.if");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store " + val.typed() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // ManagedRef(ValueType implementing interfaces) -> 0: store ptr; 2: pack { ptr, lookup_itable }
        if (mType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("cm.if");
            String ifaceLbl = fn.nextLabel("hg.iface");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isIface + " = icmp eq i32 " + convMode + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + directLbl);

            fn.startBlock(ifaceLbl);
            String isNull = fn.nextTemp("hg.isnull");
            String nullLbl = fn.nextLabel("hg.null");
            String nnLbl = fn.nextLabel("hg.nn");
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + nnLbl);

            fn.startBlock(nullLbl);
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " zeroinitializer, ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(nnLbl);
            runtime.requireOoLookupItable();
            ensureTypeInfoDeclared(comp);
            String objPtr = val.operand();
            if (comp.isEnum()) {
                LlvmValue enumVal = loadSlot(val.operand(), comp, "hg.enum", fn);
                objPtr = emitEnumDataEntryPtr(comp, enumVal.operand(), fn);
            }
            String itable = fn.nextTemp("hg.it");
            fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_LOOKUP_ITABLE_FN
                    + "(ptr @" + NameMangler.mangleTypeInfo(comp) + ", ptr " + targetIfaceId + ")");
            String packed = LlvmRuntimeEmitter.packInterface(fn, objPtr, itable, "hg.if");
            fn.emit("store " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + packed + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Raw function pointer -> 0: store ptr; 3: promote to delegate { ptr @rawTramp, ptr val }
        if (mType instanceof FunctionSemanticType fnSig) {
            String isDel = fn.nextTemp("cm.del");
            String delLbl = fn.nextLabel("hg.del");
            String directLbl = fn.nextLabel("hg.direct");
            fn.emit(isDel + " = icmp eq i32 " + convMode + ", 3");
            fn.emitTerminator("br i1 " + isDel + ", label %" + delLbl + ", label %" + directLbl);

            fn.startBlock(delLbl);
            LlvmValue delVal = convertValue(val, new ManagedRefSemanticType(fnSig), fn);
            fn.emit("store " + delVal.typed() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");

            fn.startBlock(directLbl);
            fn.emit("store ptr " + val.operand() + ", ptr " + outBuf);
            fn.emitTerminator("ret void");
            return;
        }

        // Exact-only types
        fn.emit("store " + val.typed() + ", ptr " + outBuf);
        fn.emitTerminator("ret void");
    }

    private String emitFieldAttrSetterThunk(CompositeSemanticType owner, FieldSymbol field, int idx) {
        String thunkName = NameMangler.mangleAttrSetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %inBuf, i32 %srcKind)"
        );
        LlvmValue val = emitAttrSetterLoadChecked(field.type(), "%inBuf", "%srcKind", fn);
        String fieldPtr = emitFieldPtr("%obj", owner, field, fn);
        emitStore(val.llvmType(), val.operand(), fieldPtr, owner.isPacked(), fn);
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    private String emitPropertyAttrSetterThunk(
            CompositeSemanticType owner,
            CompositeSemanticType.PropertyInfo prop,
            FunctionSymbol setterSym,
            int idx
    ) {
        String thunkName = NameMangler.mangleAttrSetterThunk(owner, idx);
        FunctionBuilder fn = new FunctionBuilder(
                "define internal void @" + thunkName + "(ptr %obj, ptr %inBuf, i32 %srcKind)"
        );
        LlvmValue val = emitAttrSetterLoadChecked(prop.type(), "%inBuf", "%srcKind", fn);
        if (owner.isClass()) {
            emitClassMethodCall(owner, setterSym, "%obj", List.of(val), null, fn);
        } else {
            emitValueMethodCall(owner, setterSym, "%obj", List.of(val), null, fn);
        }
        fn.emitTerminator("ret void");
        module.addFunction(fn);
        return thunkName;
    }

    /**
     * Loads and runtime-checks a value from %inBuf before writing to a member of type mType:
     * srcKind: 0 = exact, 1 = ptr (SuperClass or object), 2 = interface ({ ptr, ptr }).
     */
    private LlvmValue emitAttrSetterLoadChecked(
            SemanticType mType,
            String inBuf,
            String srcKind,
            FunctionBuilder fn
    ) {
        String mLlvm = LlvmTypeMapper.map(mType);

        if (mType instanceof CompositeSemanticType comp && comp.isClass()) {
            String exactLbl = fn.nextLabel("hs.exact");
            String ptrLbl = fn.nextLabel("hs.ptr");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emitTerminator("switch i32 " + srcKind + ", label %" + exactLbl
                    + " [ i32 1, label %" + ptrLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load ptr, ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ptrLbl);
            runtime.requireOoCheckClassCast();
            ensureTypeInfoDeclared(comp);
            String rawPtr = fn.nextTemp("rptr");
            String v1 = fn.nextTemp("v1");
            fn.emit(rawPtr + " = load ptr, ptr " + inBuf);
            fn.emit(v1 + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + rawPtr + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String iObj = fn.nextTemp("ic.obj");
            String iIt = fn.nextTemp("ic.it");
            String iNull = fn.nextTemp("ic.isnull");
            String iChkLbl = fn.nextLabel("ic.chk");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(iObj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(iIt + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(iNull + " = icmp eq ptr " + iObj + ", null");
            fn.emitTerminator("br i1 " + iNull + ", label %" + doneLbl + ", label %" + iChkLbl);

            fn.startBlock(iChkLbl);
            String actualTi = fn.nextTemp("ic.ti");
            fn.emit(actualTi + " = load ptr, ptr " + iIt);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi ptr [ " + v0 + ", %" + exactLbl + " ], [ " + v1 + ", %" + ptrLbl
                    + " ], [ null, %" + ifaceLbl + " ], [ " + iObj + ", %" + iChkLbl + " ]");
            return new LlvmValue("ptr", phi, comp);
        }

        if (mType instanceof CompositeSemanticType comp && comp.isInterface()) {
            String exactLbl = fn.nextLabel("hs.exact");
            String ptrLbl = fn.nextLabel("hs.ptr");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emitTerminator("switch i32 " + srcKind + ", label %" + exactLbl
                    + " [ i32 1, label %" + ptrLbl + " i32 2, label %" + ifaceLbl + " ]");

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ptrLbl);
            runtime.requireOoDynToIface();
            ensureIfaceIdDeclared(comp);
            String rawPtr = fn.nextTemp("rptr");
            String v1 = fn.nextTemp("v1");
            fn.emit(rawPtr + " = load ptr, ptr " + inBuf);
            fn.emit(v1 + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + rawPtr + ", ptr @" + NameMangler.mangleIfaceId(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoIfaceCast();
            ensureIfaceIdDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String v2 = fn.nextTemp("v2");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(v2 + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                    + "(" + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", ptr @" + NameMangler.mangleIfaceId(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi " + LlvmTypeMapper.IFACE_LLVM_TYPE + " [ " + v0 + ", %" + exactLbl
                    + " ], [ " + v1 + ", %" + ptrLbl + " ], [ " + v2 + ", %" + ifaceLbl + " ]");
            return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, phi, comp);
        }

        if (mType instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("sk.if");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String exactLbl = fn.nextLabel("hs.exact");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emit(isIface + " = icmp eq i32 " + srcKind + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + exactLbl);

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load " + mLlvm + ", ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            runtime.declareAbort();
            ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String trapLbl = fn.nextLabel("ub.trap");
            String okLbl = fn.nextLabel("ub.ok");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

            fn.startBlock(trapLbl);
            fn.emit("call void @abort()");
            fn.emitTerminator("unreachable");

            fn.startBlock(okLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            LlvmValue unboxed = loadSlot(obj, comp, "ub.val", fn);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi " + mLlvm + " [ " + v0 + ", %" + exactLbl + " ], [ " + unboxed.operand() + ", %" + okLbl + " ]");
            return new LlvmValue(mLlvm, phi, comp);
        }

        if (mType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof CompositeSemanticType comp && comp.isValueType() && !comp.allSuperInterfaces().isEmpty()) {
            String isIface = fn.nextTemp("sk.if");
            String ifaceLbl = fn.nextLabel("hs.iface");
            String exactLbl = fn.nextLabel("hs.exact");
            String doneLbl = fn.nextLabel("hs.done");
            fn.emit(isIface + " = icmp eq i32 " + srcKind + ", 2");
            fn.emitTerminator("br i1 " + isIface + ", label %" + ifaceLbl + ", label %" + exactLbl);

            fn.startBlock(exactLbl);
            String v0 = fn.nextTemp("v0");
            fn.emit(v0 + " = load ptr, ptr " + inBuf);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(ifaceLbl);
            runtime.requireOoCheckTypeInfo();
            ensureTypeInfoDeclared(comp);
            String rawIf = fn.nextTemp("rif");
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String chkLbl = fn.nextLabel("ub.chk");
            fn.emit(rawIf + " = load " + LlvmTypeMapper.IFACE_LLVM_TYPE + ", ptr " + inBuf);
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + rawIf + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + chkLbl);

            fn.startBlock(chkLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(comp) + ")");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("val");
            fn.emit(phi + " = phi ptr [ " + v0 + ", %" + exactLbl + " ], [ null, %" + ifaceLbl + " ], [ " + obj + ", %" + chkLbl + " ]");
            return new LlvmValue("ptr", phi, mType);
        }

        return loadSlot(inBuf, mType, "sval", fn);
    }

    private String emitRawFnDelegateTrampoline(FunctionSemanticType sig) {
        String trampName = NameMangler.mangleRawFnDelegateTrampoline(sig);
        if (!emittedThunks.add(trampName)) {
            return trampName;
        }
        String retLlvm = LlvmTypeMapper.map(sig.returnType());
        StringBuilder headerParams = new StringBuilder("ptr %rawFn");
        StringBuilder callArgs = new StringBuilder();
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            if (i > 0) callArgs.append(", ");
            callArgs.append(pType).append(" %p").append(i);
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + retLlvm + " @" + trampName + "(" + headerParams + ")"
        );
        if (sig.returnType().isVoid()) {
            fn.emit("call void %rawFn(" + callArgs + ")");
            fn.emitTerminator("ret void");
        } else {
            String res = fn.nextTemp("r");
            fn.emit(res + " = call " + retLlvm + " %rawFn(" + callArgs + ")");
            fn.emitTerminator("ret " + retLlvm + " " + res);
        }
        module.addFunction(fn);
        return trampName;
    }

    private String emitMethodDelegateTrampoline(CompositeSemanticType owner, FunctionSymbol method) {
        String trampName = NameMangler.mangleMethodDelegateTrampoline(owner, method);
        if (!emittedThunks.add(trampName)) {
            return trampName;
        }
        FunctionSemanticType sig = method.signature();
        String retLlvm = LlvmTypeMapper.map(sig.returnType());
        StringBuilder headerParams = new StringBuilder("ptr %this");
        List<String> paramLlvmTypes = llvmParamTypes(sig);
        List<LlvmValue> paramVals = new ArrayList<>(paramLlvmTypes.size());
        for (int i = 0; i < paramLlvmTypes.size(); i++) {
            String pType = paramLlvmTypes.get(i);
            headerParams.append(", ").append(pType).append(" %p").append(i);
            paramVals.add(new LlvmValue(pType, "%p" + i, sig.parameterTypes().get(i)));
        }

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + retLlvm + " @" + trampName + "(" + headerParams + ")"
        );
        LlvmValue res = owner.isClass()
                ? emitClassMethodCall(owner, method, "%this", paramVals, null, fn)
                : emitValueMethodCall(owner, method, "%this", paramVals, null, fn);
        if (sig.returnType().isVoid()) {
            fn.emitTerminator("ret void");
        } else {
            LlvmValue conv = convertValue(res, sig.returnType(), fn);
            fn.emitTerminator("ret " + conv.typed());
        }
        module.addFunction(fn);
        return trampName;
    }

    private HasQuerySpec buildHasQuerySpec(SemanticType attrType) {
        StringGlobal tagStr = module.internString(NameMangler.encodeType(attrType));
        if (attrType == ObjectSemanticType.INSTANCE) {
            return new HasQuerySpec(tagStr.globalName(), 1, "null", "null");
        }
        if (attrType instanceof CompositeSemanticType comp) {
            if (comp.isClass()) {
                ensureTypeInfoDeclared(comp);
                return new HasQuerySpec(tagStr.globalName(), 2, "@" + NameMangler.mangleTypeInfo(comp), "null");
            }
            if (comp.isInterface()) {
                ensureIfaceIdDeclared(comp);
                String ifId = "@" + NameMangler.mangleIfaceId(comp);
                return new HasQuerySpec(tagStr.globalName(), 3, ifId, ifId);
            }
        }
        if (attrType instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType fnSig) {
            StringGlobal rawFnTag = module.internString(NameMangler.encodeType(fnSig));
            return new HasQuerySpec(tagStr.globalName(), 4, rawFnTag.globalName(), "null");
        }
        return new HasQuerySpec(tagStr.globalName(), 0, "null", "null");
    }

    private LlvmValue emitStaticHasCheck(
            HasCheckExpression expr,
            HasResolution res,
            SemanticType attrType,
            String bindingSlot,
            HasSetBinding hsBinding,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        CompositeSemanticType owner = res.resolvedOwner();
        SemanticType rawRecvType = exprType(expr.expression());
        boolean isPtrOrRef = rawRecvType instanceof PointerSemanticType
                || rawRecvType instanceof ManagedRefSemanticType
                || (rawRecvType instanceof CompositeSemanticType c && c.isClass());

        String recvPtr;
        if (isPtrOrRef) {
            recvPtr = eval(expr.expression(), ctx).operand();
        } else if (owner.isEnum()) {
            LlvmValue enumVal = eval(expr.expression(), ctx);
            recvPtr = emitEnumDataEntryPtr(owner, enumVal.operand(), fn);
        } else if (expr.expression() instanceof AsBindingExpression asExpr) {
            eval(asExpr, ctx);
            VariableSymbol sym = model.getPatternBinding(asExpr).orElseThrow();
            recvPtr = ctx.localAddresses.get(sym);
        } else if (isAddressableForCodegen(expr.expression())) {
            recvPtr = emitLValueAddress(expr.expression(), ctx);
        } else {
            recvPtr = spillToTempSlot(eval(expr.expression(), ctx), fn);
        }

        String matchedOperand = "true";
        String doneLbl = null;
        if (res.needsNullCheck()) {
            String isNull = fn.nextTemp("sh.isnull");
            matchedOperand = fn.nextTemp("sh.ok");
            fn.emit(isNull + " = icmp eq ptr " + recvPtr + ", null");
            fn.emit(matchedOperand + " = xor i1 " + isNull + ", true");
            if (bindingSlot != null || hsBinding != null) {
                String bindLbl = fn.nextLabel("sh.bind");
                doneLbl = fn.nextLabel("sh.done");
                fn.emitTerminator("br i1 " + matchedOperand + ", label %" + bindLbl + ", label %" + doneLbl);
                fn.startBlock(bindLbl);
            }
        }

        // For Enum* / Enum^, recvPtr points to the scalar backing integer, not %enum_data.<E>.
        // After the null guard above, load the scalar and map it to the static per-variant table entry.
        String effectiveRecvPtr = recvPtr;
        if (owner.isEnum() && isPtrOrRef && (bindingSlot != null || hsBinding != null)) {
            LlvmValue enumVal = loadSlot(recvPtr, owner, "sh.enum", fn);
            effectiveRecvPtr = emitEnumDataEntryPtr(owner, enumVal.operand(), fn);
        }

        if (hsBinding != null) {
            String recvSlot = ctx.localAddresses.computeIfAbsent(
                    hsBinding.handleReceiverSlot(),
                    s -> fn.emitEntryAlloca("ptr", sanitizeHint(s.name()))
            );
            fn.emit("store ptr " + effectiveRecvPtr + ", ptr " + recvSlot);
        }

        if (bindingSlot != null) {
            LlvmValue rawVal = switch (res.kind()) {
                case STATIC_FIELD -> {
                    String fPtr = emitFieldPtr(effectiveRecvPtr, owner, res.field(), fn);
                    yield loadSlot(fPtr, res.field().type(), res.field().name(), fn);
                }
                case STATIC_PROPERTY -> {
                    PropertyReceiver propRecv = new PropertyReceiver(owner, false, false, null, effectiveRecvPtr);
                    yield emitPropertyGetWithReceiver(res.property(), propRecv, fn);
                }
                case STATIC_RECORD_ACCESSOR -> owner.isClass()
                        ? emitClassMethodCall(owner, res.method(), effectiveRecvPtr, List.of(), null, fn)
                        : emitValueMethodCall(owner, res.method(), effectiveRecvPtr, List.of(), null, fn);
                case STATIC_METHOD -> {
                    String tramp = emitMethodDelegateTrampoline(owner, res.method());
                    String boundPtr = effectiveRecvPtr;
                    if (owner.isValueType() && !owner.isEnum() && !(rawRecvType instanceof ManagedRefSemanticType)) {
                        runtime.declareMalloc();
                        LlvmValue copy = loadSlot(effectiveRecvPtr, owner, "del.copy", fn);
                        boundPtr = fn.nextTemp("del.box");
                        fn.emit(boundPtr + " = call ptr @malloc(i64 " + owner.sizeBytes() + ")");
                        fn.emit("store " + copy.typed() + ", ptr " + boundPtr);
                    }
                    yield new LlvmValue(
                            LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                            LlvmRuntimeEmitter.packDelegate(fn, "@" + tramp, boundPtr, "del"),
                            attrType
                    );
                }
                default -> throw new IllegalStateException("Unexpected static HasResolution kind: " + res.kind());
            };
            LlvmValue conv = convertValue(rawVal, attrType, fn);
            fn.emit("store " + conv.typed() + ", ptr " + bindingSlot);
        }

        if (doneLbl != null) {
            fn.emitTerminator("br label %" + doneLbl);
            fn.startBlock(doneLbl);
        }

        return new LlvmValue("i1", matchedOperand, PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitDynamicHasCheck(
            HasCheckExpression expr,
            SemanticType attrType,
            String bindingSlot,
            HasSetBinding hsBinding,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireHasLookup();

        LlvmValue rawVal = eval(expr.expression(), ctx);
        SemanticType rawType = rawVal.semanticType();

        // Unwrap pointer or managed ref to class/interface/object if needed, checking null at each step
        String objPtrSlot = fn.emitEntryAlloca("ptr", "dh.obj");
        String tiPtrSlot = fn.emitEntryAlloca("ptr", "dh.ti");
        fn.emit("store ptr null, ptr " + objPtrSlot);
        fn.emit("store ptr null, ptr " + tiPtrSlot);

        String doLookupLbl = fn.nextLabel("dh.lookup");
        String afterExtractLbl = fn.nextLabel("dh.after");

        SemanticType innerType = rawType;
        LlvmValue innerVal = rawVal;
        if (rawType instanceof PointerSemanticType(SemanticType pointee)) {
            String outerNull = fn.nextTemp("dh.onull");
            String derefLbl = fn.nextLabel("dh.deref");
            fn.emit(outerNull + " = icmp eq ptr " + rawVal.operand() + ", null");
            fn.emitTerminator("br i1 " + outerNull + ", label %" + afterExtractLbl + ", label %" + derefLbl);
            fn.startBlock(derefLbl);
            innerVal = loadSlot(rawVal.operand(), pointee, "dh.val", fn);
            innerType = pointee;
        } else if (rawType instanceof ManagedRefSemanticType(SemanticType target) && !TypeCompatibility.isDelegateType(rawType)) {
            String outerNull = fn.nextTemp("dh.onull");
            String derefLbl = fn.nextLabel("dh.deref");
            fn.emit(outerNull + " = icmp eq ptr " + rawVal.operand() + ", null");
            fn.emitTerminator("br i1 " + outerNull + ", label %" + afterExtractLbl + ", label %" + derefLbl);
            fn.startBlock(derefLbl);
            innerVal = loadSlot(rawVal.operand(), target, "dh.val", fn);
            innerType = target;
        }

        if (innerType instanceof CompositeSemanticType ic && ic.isInterface()) {
            String obj = fn.nextTemp("dh.iobj");
            String it = fn.nextTemp("dh.iit");
            String isNull = fn.nextTemp("dh.inull");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + innerVal.operand() + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + innerVal.operand() + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + afterExtractLbl + ", label %" + doLookupLbl);

            fn.startBlock(doLookupLbl);
            String ti = fn.nextTemp("dh.iti");
            fn.emit(ti + " = load ptr, ptr " + it);
            fn.emit("store ptr " + obj + ", ptr " + objPtrSlot);
            fn.emit("store ptr " + ti + ", ptr " + tiPtrSlot);
            fn.emitTerminator("br label %" + afterExtractLbl);
        } else {
            String isNull = fn.nextTemp("dh.cnull");
            fn.emit(isNull + " = icmp eq ptr " + innerVal.operand() + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + afterExtractLbl + ", label %" + doLookupLbl);

            fn.startBlock(doLookupLbl);
            String vt = fn.nextTemp("dh.vt");
            String ti = fn.nextTemp("dh.cti");
            fn.emit(vt + " = load ptr, ptr " + innerVal.operand());
            fn.emit(ti + " = load ptr, ptr " + vt);
            fn.emit("store ptr " + innerVal.operand() + ", ptr " + objPtrSlot);
            fn.emit("store ptr " + ti + ", ptr " + tiPtrSlot);
            fn.emitTerminator("br label %" + afterExtractLbl);
        }

        fn.startBlock(afterExtractLbl);
        String actualObj = fn.nextTemp("dh.aobj");
        String actualTi = fn.nextTemp("dh.ati");
        fn.emit(actualObj + " = load ptr, ptr " + objPtrSlot);
        fn.emit(actualTi + " = load ptr, ptr " + tiPtrSlot);

        HasQuerySpec q = buildHasQuerySpec(attrType);
        boolean needRead = !expr.writable() || expr.hasBinding();
        int needFlags = (needRead ? 1 : 0) | (expr.writable() ? 2 : 0);

        String callerTi = "null";
        if (ctx.currentType != null && !ctx.currentType.isAnnotation()) {
            ensureTypeInfoDeclared(ctx.currentType);
            callerTi = "@" + NameMangler.mangleTypeInfo(ctx.currentType);
        }
        StringGlobal callerDir = module.internString(directoryOf(model.moduleId()));

        String entryPtr = fn.nextTemp("dh.ent");
        String matched = fn.nextTemp("dh.ok");
        fn.emit(entryPtr + " = call ptr @" + LlvmRuntimeEmitter.HAS_LOOKUP_FN
                + "(ptr " + actualTi
                + ", ptr " + q.queryTagGlobal()
                + ", i32 " + q.queryKind()
                + ", ptr " + q.queryTargetOperand()
                + ", i32 " + needFlags
                + ", ptr " + callerTi
                + ", ptr " + callerDir.globalName() + ")");
        fn.emit(matched + " = icmp ne ptr " + entryPtr + ", null");

        if (bindingSlot != null || hsBinding != null) {
            String bindLbl = fn.nextLabel("dh.bind");
            String doneLbl = fn.nextLabel("dh.done");
            fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);

            fn.startBlock(bindLbl);
            if (hsBinding != null) {
                String entrySlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleEntrySlot(),
                        s -> fn.emitEntryAlloca("ptr", sanitizeHint(s.name()))
                );
                String recvSlot = ctx.localAddresses.computeIfAbsent(
                        hsBinding.handleReceiverSlot(),
                        s -> fn.emitEntryAlloca("ptr", sanitizeHint(s.name()))
                );
                fn.emit("store ptr " + entryPtr + ", ptr " + entrySlot);
                fn.emit("store ptr " + actualObj + ", ptr " + recvSlot);
            }
            if (bindingSlot != null) {
                emitInvokeDynamicHasGetter(entryPtr, actualObj, bindingSlot, attrType, q, fn);
            }
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
        }

        return new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
    }

    private void emitInvokeDynamicHasGetter(
            String entryPtr,
            String objPtr,
            String outBuf,
            SemanticType queryType,
            HasQuerySpec q,
            FunctionBuilder fn
    ) {
        runtime.requireCstrEq();
        String getterPtrAddr = fn.nextTemp("dg.gp");
        String getterFn = fn.nextTemp("dg.fn");
        fn.emit(getterPtrAddr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 7");
        fn.emit(getterFn + " = load ptr, ptr " + getterPtrAddr);

        int nonExactConvMode = switch (q.queryKind()) {
            case 1 -> 1; // object
            case 3 -> 2; // Interface
            case 4 -> 3; // raw fn -> Delegate
            default -> 0;
        };

        String convModeOperand;
        if (nonExactConvMode == 0) {
            convModeOperand = "0";
        } else {
            String tagPtr = fn.nextTemp("dg.tp");
            String entTag = fn.nextTemp("dg.tag");
            String isExact = fn.nextTemp("dg.ex");
            convModeOperand = fn.nextTemp("dg.cm");
            fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
            fn.emit(entTag + " = load ptr, ptr " + tagPtr);
            fn.emit(isExact + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + entTag + ", ptr " + q.queryTagGlobal() + ")");
            fn.emit(convModeOperand + " = select i1 " + isExact + ", i32 0, i32 " + nonExactConvMode);
        }

        fn.emit("call void " + getterFn + "(ptr " + objPtr + ", ptr " + outBuf
                + ", i32 " + convModeOperand + ", ptr " + q.targetIfaceIdForConv() + ")");
    }

    private LlvmValue emitHasSetGet(HasSetBinding hs, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = model.getHasResolution(hs.originExpr()).orElseThrow();
        SemanticType attrType = hs.attributeType();
        String recvSlot = ctx.localAddresses.get(hs.handleReceiverSlot());
        String recvPtr = loadPtr(recvSlot, fn);

        if (res.kind() == HasResolution.Kind.STATIC_FIELD) {
            String fPtr = emitFieldPtr(recvPtr, res.resolvedOwner(), res.field(), fn);
            LlvmValue raw = loadSlot(fPtr, res.field().type(), res.field().name(), fn);
            return convertValue(raw, attrType, fn);
        }
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY) {
            PropertyReceiver propRecv = new PropertyReceiver(res.resolvedOwner(), false, false, null, recvPtr);
            LlvmValue raw = emitPropertyGetWithReceiver(res.property(), propRecv, fn);
            return convertValue(raw, attrType, fn);
        }

        String entrySlot = ctx.localAddresses.get(hs.handleEntrySlot());
        String entryPtr = loadPtr(entrySlot, fn);
        String outBuf = fn.emitEntryAlloca(LlvmTypeMapper.map(attrType), "hs.get");
        HasQuerySpec q = buildHasQuerySpec(attrType);
        emitInvokeDynamicHasGetter(entryPtr, recvPtr, outBuf, attrType, q, fn);
        return loadSlot(outBuf, attrType, "hs.val", fn);
    }

    private void emitHasSetSet(HasSetBinding hs, LlvmValue val, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        HasResolution res = model.getHasResolution(hs.originExpr()).orElseThrow();
        SemanticType attrType = hs.attributeType();
        LlvmValue typedVal = convertValue(val, attrType, fn);
        String recvSlot = ctx.localAddresses.get(hs.handleReceiverSlot());
        String recvPtr = loadPtr(recvSlot, fn);

        if (res.kind() == HasResolution.Kind.STATIC_FIELD) {
            LlvmValue checked = typedVal.semanticType().equals(res.field().type())
                    ? typedVal
                    : emitPolymorphicOrRefCast(typedVal, res.field().type(), fn);
            String fPtr = emitFieldPtr(recvPtr, res.resolvedOwner(), res.field(), fn);
            fn.emit("store " + checked.typed() + ", ptr " + fPtr);
            return;
        }
        if (res.kind() == HasResolution.Kind.STATIC_PROPERTY) {
            LlvmValue checked = typedVal.semanticType().equals(res.property().type())
                    ? typedVal
                    : emitPolymorphicOrRefCast(typedVal, res.property().type(), fn);
            PropertyReceiver propRecv = new PropertyReceiver(res.resolvedOwner(), false, false, null, recvPtr);
            emitPropertySetWithReceiver(res.property(), propRecv, checked, fn);
            return;
        }

        runtime.requireCstrEq();
        String entrySlot = ctx.localAddresses.get(hs.handleEntrySlot());
        String entryPtr = loadPtr(entrySlot, fn);
        String setterPtrAddr = fn.nextTemp("ds.sp");
        String setterFn = fn.nextTemp("ds.fn");
        fn.emit(setterPtrAddr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 8");
        fn.emit(setterFn + " = load ptr, ptr " + setterPtrAddr);

        String inBuf = spillToTempSlot(typedVal, fn);
        HasQuerySpec q = buildHasQuerySpec(attrType);
        int nonExactSrcKind = switch (q.queryKind()) {
            case 1, 2 -> 1; // object or Class ptr
            case 3 -> 2;    // Interface { ptr, ptr }
            default -> 0;
        };

        String srcKindOperand;
        if (nonExactSrcKind == 0) {
            srcKindOperand = "0";
        } else {
            String tagPtr = fn.nextTemp("ds.tp");
            String entTag = fn.nextTemp("ds.tag");
            String isExact = fn.nextTemp("ds.ex");
            srcKindOperand = fn.nextTemp("ds.sk");
            fn.emit(tagPtr + " = getelementptr " + LlvmTypeMapper.ATTR_ENTRY_LLVM_TYPE + ", ptr " + entryPtr + ", i32 0, i32 0");
            fn.emit(entTag + " = load ptr, ptr " + tagPtr);
            fn.emit(isExact + " = call i1 @" + LlvmRuntimeEmitter.CSTR_EQ_FN + "(ptr " + entTag + ", ptr " + q.queryTagGlobal() + ")");
            fn.emit(srcKindOperand + " = select i1 " + isExact + ", i32 0, i32 " + nonExactSrcKind);
        }

        fn.emit("call void " + setterFn + "(ptr " + recvPtr + ", ptr " + inBuf + ", i32 " + srcKindOperand + ")");
    }

    private LlvmValue emitHasSetAssignment(AssignmentExpression expr, HasSetBinding hs, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = hs.attributeType();
        String targetLlvm = LlvmTypeMapper.map(targetType);

        if (op == TokenType.ASSIGN) {
            LlvmValue val = (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value()))
                    ? new LlvmValue(targetLlvm, LlvmTypeMapper.zeroValue(targetType), targetType)
                    : convertValue(eval(expr.value(), ctx), targetType, fn);
            emitHasSetSet(hs, val, ctx);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = emitHasSetGet(hs, ctx);
            String isNull = emitIsNull(cur, fn);
            String assignLbl = fn.nextLabel("hcoal.assign");
            String doneLbl = fn.nextLabel("hcoal.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = convertValue(eval(expr.value(), ctx), targetType, fn);
            emitHasSetSet(hs, rhs, ctx);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("hcoal");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            LlvmValue cur = emitHasSetGet(hs, ctx);
            String rhsLbl = fn.nextLabel("hlog.rhs");
            String doneLbl = fn.nextLabel("hlog.done");
            String startBlock = fn.currentBlock();
            if (isAnd) {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = eval(expr.value(), ctx);
            emitHasSetSet(hs, rhs, ctx);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("hlog");
            fn.emit(phi + " = phi i1 [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue cur = emitHasSetGet(hs, ctx);
        LlvmValue rhs = eval(expr.value(), ctx);
        TokenType binOp = switch (op) {
            case PLUS_EQ -> TokenType.PLUS;
            case DASH_EQ -> TokenType.DASH;
            case STAR_EQ -> TokenType.STAR;
            case SLASH_EQ -> TokenType.SLASH;
            case PERCENT_EQ -> TokenType.PERCENT;
            case AMPERSAND_EQ -> TokenType.AMPERSAND;
            case BAR_EQ -> TokenType.BAR;
            case XOR_EQ -> TokenType.XOR;
            case BIT_LSHIFT_EQ -> TokenType.BIT_LSHIFT;
            case BIT_RSHIFT_EQ -> TokenType.BIT_RSHIFT;
            default -> throw new UnsupportedOperationException("Unsupported compound assignment: " + op);
        };
        LlvmValue converted = convertValue(emitBinaryOp(binOp, cur, rhs, targetType, fn), targetType, fn);
        emitHasSetSet(hs, converted, ctx);
        return converted;
    }

    // ==================== Enum Codegen ====================

    private void emitEnumDataInitialization(EnumDeclarationStatement enumDecl, FunctionBuilder fn) {
        CompositeSemanticType owner = getCompositeOwner(enumDecl);
        CodegenContext evalCtx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, null, owner);

        if (!owner.instanceFields().isEmpty() && !owner.enumVariants().isEmpty()) {
            String dataGlobal = "@" + NameMangler.mangleEnumData(owner);
            String dataType = owner.enumDataLlvmTypeName();
            String backingLlvm = LlvmTypeMapper.map(owner.enumBackingType());

            for (EnumVariant variantAst : enumDecl.variants()) {
                CompositeSemanticType.EnumVariantInfo vInfo = owner.resolveEnumVariant(variantAst.name().lexeme()).orElseThrow();
                String elemPtr = fn.nextTemp("einit." + sanitizeHint(vInfo.name()));
                String valSlot = fn.nextTemp("eval." + sanitizeHint(vInfo.name()));
                fn.emit(elemPtr + " = getelementptr " + dataType + ", ptr " + dataGlobal + ", i64 " + vInfo.ordinal());
                fn.emit(valSlot + " = getelementptr " + dataType + ", ptr " + elemPtr + ", i32 0, i32 0");
                fn.emit("store " + backingLlvm + " " + vInfo.value() + ", ptr " + valSlot);

                if (owner.hasInstanceFieldInitializers()) {
                    emitFieldInitializerCall(owner, elemPtr, fn);
                }
                Optional<FunctionSymbol> ctorOpt = model.getVariantConstructor(variantAst);
                if (ctorOpt.isPresent()) {
                    List<LlvmValue> args = evalArgs(variantAst.arguments(), evalCtx);
                    emitInstanceMethodCall(owner, ctorOpt.get(), elemPtr, args, null, fn);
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
                        storeInitializedSlot(declarator.initializer(), field.type(), staticFieldAddresses.get(field), evalCtx);
                    }
                }
            }
        }
    }

    private void emitEnumMembers(EnumDeclarationStatement enumDecl) {
        CompositeSemanticType owner = getCompositeOwner(enumDecl);
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE);
        String linkage = ownerPrivate ? "internal " : "";
        List<CompositeSemanticType.EnumVariantInfo> variants = owner.enumVariants();
        String backingLlvm = LlvmTypeMapper.map(owner.enumBackingType());

        // 1. Emit static global tables: values, names, and per-variant data.
        emitEnumGlobalTables(owner, variants, backingLlvm, linkage);

        // 2. Emit ordinal lookup helper @__mar_enum_ord_<E>(<backing> %v) -> i32.
        emitEnumOrdHelper(owner, variants, backingLlvm, linkage);

        // 3. Emit field initializer if instance fields have default expressions.
        emitCompositeFieldInitializer(owner, enumDecl.members());

        // 4. Emit constructors (with isEnumStorageThis = true so this.field writes to %enum_data.<E>).
        for (Statement member : enumDecl.members()) {
            if (member instanceof ConstructorDeclarationStatement ctor) {
                FunctionSymbol sym = (FunctionSymbol) model.getSymbol(ctor).orElseThrow();
                emitCallableDefinition(
                        owner, sym, NameMangler.mangleFunction(sym, model),
                        ctor.parameters(), ctor.body(), true, true, false, null, true
                );
            }
        }

        // 5. Emit per-variant method override bodies.
        for (EnumVariant variantAst : enumDecl.variants()) {
            for (Statement vm : variantAst.members()) {
                if (vm instanceof FunctionDeclarationStatement method && method.body() != null) {
                    FunctionSymbol sym = getFunctionSymbol(method);
                    CompositeSemanticType.EnumVariantInfo vInfo = model.getVariantMethodOwner(method).orElseThrow();
                    String mangled = NameMangler.mangleEnumVariantMethod(owner, vInfo, sym);
                    emitCallableDefinition(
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
                emitPropertyAccessors(owner, propDecl);
            } else if (member instanceof FunctionDeclarationStatement method) {
                FunctionSymbol sym = getFunctionSymbol(method);
                boolean isStatic = model.isStaticMethod(sym);
                boolean isPrivate = sym.modifiers().contains(TokenType.KW_PRIVATE) || ownerPrivate;
                String publicMangled = NameMangler.mangleMemberFunction(owner, sym, false, isStatic);

                if (isStatic || isPrivate || !owner.hasVariantOverrideFor(sym)) {
                    if (method.body() != null) {
                        emitCallableDefinition(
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
                        emitCallableDefinition(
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
                    defaultTarget = "@" + emitInterfaceDefaultBridge(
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
            runtime.declareAbort();
            fn.emit("call void @abort()");
            fn.emitTerminator("unreachable");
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

        runtime.declareAbort();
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
        fn.emit("call void @abort()");
        fn.emitTerminator("unreachable");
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
            LlvmValue h = emitHashCode(new LlvmValue(backingLlvm, lv, owner.enumBackingType()), fn);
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
            runtime.declareAbort();
            String mangled = NameMangler.mangleMemberFunction(owner, sym, false, true);
            FunctionBuilder fn = new FunctionBuilder(
                    "define " + linkage + backingLlvm + " @" + mangled + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %name)"
            );
            if (variants.isEmpty()) {
                fn.emit("call void @abort()");
                fn.emitTerminator("unreachable");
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
            fn.emit("call void @abort()");
            fn.emitTerminator("unreachable");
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
        List<String> paramLlvmTypes = llvmParamTypes(sig);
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
                targets.add(new VariantTarget(v, ovOpt.get(), fn.nextLabel("ev." + sanitizeHint(v.name()))));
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
                LlvmValue conv = convertValue(new LlvmValue(ovRetLlvm, raw, ovRet), retType, fn);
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
            runtime.declareAbort();
            fn.emit("call void @abort()");
            fn.emitTerminator("unreachable");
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

    private String emitEnumDataEntryPtr(CompositeSemanticType enumType, String backingOperand, FunctionBuilder fn) {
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

    private LlvmValue emitEnumFieldLoad(
            CompositeSemanticType enumType,
            LlvmValue enumVal,
            FieldSymbol field,
            FunctionBuilder fn
    ) {
        String dataPtr = emitEnumDataEntryPtr(enumType, enumVal.operand(), fn);
        String fieldPtr = emitFieldPtr(dataPtr, enumType, field, fn);
        return loadSlot(fieldPtr, field.type(), field.name(), fn);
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

    private void emitCompositeFieldInitializer(CompositeSemanticType owner, List<Statement> members) {
        boolean hasInstanceInit = members.stream()
                .anyMatch(m -> {
                    if (m instanceof VariableDeclarationStatement v) {
                        return v.declarators().stream().anyMatch(dec -> dec.initializer() != null
                                && model.getFieldDeclaration(dec).map(f -> !f.isStatic()).orElse(false));
                    }
                    if (m instanceof PropertyDeclarationStatement p && p.initializer() != null) {
                        return model.getPropertyDeclaration(p)
                                .map(pi -> !pi.isStatic() && pi.hasBackingField())
                                .orElse(false);
                    }
                    return false;
                });
        if (!hasInstanceInit) {
            return;
        }

        String fnName = NameMangler.mangleFieldInitializer(owner);
        boolean isPriv = owner.modifiers().contains(TokenType.KW_PRIVATE);
        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader("void", fnName, "ptr %this", isPriv, isLinkonceType(owner), false)
        );
        CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, "%this", owner, owner.isEnum());

        for (Statement member : members) {
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                for (VariableDeclarator declarator : fieldDecl.declarators()) {
                    if (declarator.initializer() == null) {
                        continue;
                    }
                    FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                    if (!field.isStatic()) {
                        storeInitializedSlot(declarator.initializer(), field.type(), emitFieldPtr("%this", owner, field, fn), owner.isPacked(), ctx);
                    }
                }
            } else if (member instanceof PropertyDeclarationStatement propDecl && propDecl.initializer() != null) {
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getPropertyDeclaration(propDecl);
                if (propOpt.isPresent() && !propOpt.get().isStatic() && propOpt.get().hasBackingField()) {
                    FieldSymbol bf = propOpt.get().backingField().orElseThrow();
                    storeInitializedSlot(propDecl.initializer(), bf.type(), emitFieldPtr("%this", owner, bf, fn), owner.isPacked(), ctx);
                }
            }
        }

        if (!fn.isTerminated()) {
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    private void emitFieldInitializerCall(CompositeSemanticType owner, String targetPtr, FunctionBuilder fn) {
        String initFn = NameMangler.mangleFieldInitializer(owner);
        if (!isDefinedInThisModule(owner)) {
            module.declareExtern(initFn, "declare void @" + initFn + "(ptr)");
        }
        fn.emit("call void @" + initFn + "(ptr " + targetPtr + ")");
    }

    private void emitImplicitSuperChainInit(CompositeSemanticType cls, String thisPtr, FunctionBuilder fn) {
        Optional<FunctionSymbol> zeroArgCtor = cls.constructors().stream()
                .filter(c -> c.signature().parameterTypes().isEmpty() && !c.isVariadic())
                .findFirst();
        if (zeroArgCtor.isPresent()) {
            emitInstanceMethodCall(cls, zeroArgCtor.get(), thisPtr, List.of(), null, fn);
            return;
        }
        if (cls.superClass().isPresent()) {
            emitImplicitSuperChainInit(cls.superClass().get(), thisPtr, fn);
        }
        if (cls.hasInstanceFieldInitializers()) {
            emitFieldInitializerCall(cls, thisPtr, fn);
        }
    }

    private void emitValueObjectConstruction(
            ASTNode node,
            CompositeSemanticType owner,
            List<Expression> rawArgs,
            String targetPtr,
            CodegenContext ctx
    ) {
        if (owner.hasInstanceFieldInitializers()) {
            emitFieldInitializerCall(owner, targetPtr, ctx.fn());
        }
        Optional<FunctionSymbol> ctorOpt = model.getResolvedConstructor(node);
        if (ctorOpt.isPresent()) {
            List<LlvmValue> args = evalArgs(rawArgs, ctx);
            CallExpression callNode = (node instanceof CallExpression c) ? c : null;
            emitInstanceMethodCall(owner, ctorOpt.get(), targetPtr, args, callNode, ctx.fn());
        }
    }

    // ==================== LValues, Conversions, Casts & Low-Level Utilities ====================

    private String emitLValueAddress(Expression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        return switch (expr) {
            case IdentifierExpression id -> switch (model.getSymbol(id).orElseThrow()) {
                case VariableSymbol sym -> resolveVariableAddress(sym, ctx);
                case FieldSymbol field -> field.isStatic()
                        ? resolveStaticFieldAddress(field)
                        : emitFieldPtr(ctx.thisPtr, field.owner(), field, fn);
                default -> throw new IllegalStateException("Identifier is not an addressable lvalue: " + id.token().lexeme());
            };
            case UnaryExpression unary when unary.operator().type() == TokenType.STAR ->
                    eval(unary.operand(), ctx).operand();
            case IndexExpression idx -> {
                LlvmValue target = eval(idx.target(), ctx);
                LlvmValue index = convertValue(eval(idx.index(), ctx), PrimitiveType.LONG, fn);
                String basePtr;
                SemanticType elemType;
                if (target.semanticType() instanceof SliceSemanticType(SemanticType elementType)) {
                    basePtr = fn.nextTemp("idx.base");
                    fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
                    elemType = elementType;
                } else {
                    basePtr = target.operand();
                    elemType = ((PointerSemanticType) target.semanticType()).pointee();
                }
                String elemAddr = fn.nextTemp("idx.ptr");
                fn.emit(elemAddr + " = getelementptr " + LlvmTypeMapper.map(elemType) + ", ptr " + basePtr + ", i64 " + index.operand());
                yield elemAddr;
            }
            case MemberAccessExpression mem -> {
                Optional<ResolvedMember> rm = model.getResolvedMember(mem);
                if (rm.map(m -> m.kind() == MemberKind.MODULE_VARIABLE).orElse(false)) {
                    VariableSymbol sym = (VariableSymbol) model.getSymbol(mem).orElseThrow();
                    yield resolveVariableAddress(sym, ctx);
                }
                FieldSymbol field = model.getResolvedField(mem).orElseThrow();
                if (field.isStatic()) {
                    yield resolveStaticFieldAddress(field);
                }
                ResolvedMember member = rm.orElseThrow();
                if (member.kind() == MemberKind.CLASS_FIELD) {
                    String clsPtr = emitClassReceiverPtr(mem.object(), member.autoDereferenced(), ctx);
                    yield emitFieldPtr(clsPtr, field.owner(), field, fn);
                }
                if (member.kind() == MemberKind.ENUM_FIELD) {
                    yield emitFieldPtr(ctx.thisPtr, field.owner(), field, fn);
                }
                String basePtr = member.autoDereferenced()
                        ? eval(mem.object(), ctx).operand()
                        : emitLValueAddress(mem.object(), ctx);
                yield emitFieldPtr(basePtr, field.owner(), field, fn);
            }
            default -> throw new IllegalStateException("Expression is not an addressable lvalue: " + expr.getClass().getSimpleName());
        };
    }

    private boolean isAddressableForCodegen(Expression expr) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(s -> s instanceof VariableSymbol || s instanceof FieldSymbol)
                    .orElse(false);
            case UnaryExpression u -> u.operator().type() == TokenType.STAR;
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty();
            case MemberAccessExpression mem -> {
                Optional<ResolvedMember> rm = model.getResolvedMember(mem);
                if (rm.isPresent() && (rm.get().kind() == MemberKind.MODULE_VARIABLE
                        || rm.get().kind() == MemberKind.CLASS_FIELD)) {
                    yield true;
                }
                yield model.getResolvedField(mem).isPresent()
                        && (model.getResolvedField(mem).get().isStatic()
                        || rm.map(ResolvedMember::autoDereferenced).orElse(false)
                        || isAddressableForCodegen(mem.object()));
            }
            default -> false;
        };
    }

    private String emitClassReceiverPtr(Expression objExpr, boolean autoDeref, CodegenContext ctx) {
        LlvmValue val = eval(objExpr, ctx);
        if (autoDeref) {
            return loadPtr(val.operand(), ctx.fn());
        }
        return val.operand();
    }

    private LlvmValue emitInterfaceReceiver(
            Expression objExpr,
            boolean autoDeref,
            CompositeSemanticType ifaceType,
            CodegenContext ctx
    ) {
        LlvmValue val = eval(objExpr, ctx);
        if (autoDeref) {
            return loadSlot(val.operand(), ifaceType, "iface.deref", ctx.fn());
        }
        return val;
    }

    private String loadPtr(String ptrSlot, FunctionBuilder fn) {
        String tmp = fn.nextTemp("ptr.deref");
        fn.emit(tmp + " = load ptr, ptr " + ptrSlot);
        return tmp;
    }

    private String emitCompositeAddress(Expression expr, boolean autoDeref, CodegenContext ctx) {
        if (autoDeref) {
            return eval(expr, ctx).operand();
        }
        if (isAddressableForCodegen(expr)) {
            return emitLValueAddress(expr, ctx);
        }
        return spillToTempSlot(eval(expr, ctx), ctx.fn());
    }

    private LlvmValue emitStackArrayAllocation(
            SemanticType elemType,
            SliceSemanticType sliceType,
            Expression sizeExpr,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        String elemLlvm = LlvmTypeMapper.map(elemType);
        LlvmValue size = convertValue(eval(sizeExpr, ctx), PrimitiveType.ULONG, fn);
        String buf = fn.nextTemp("stack.arr");
        fn.emit(buf + " = alloca " + elemLlvm + ", i64 " + size.operand());
        String packed = LlvmRuntimeEmitter.packSlice(fn, buf, size.operand(), "slice");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType);
    }

    private String emitIsNull(LlvmValue val, FunctionBuilder fn) {
        if (val.semanticType() == DynamicValueType.INSTANCE) {
            runtime.declareDummyTypes();
            String tag = fn.nextTemp("dtag");
            String isNull = fn.nextTemp("disnull");
            fn.emit(tag + " = extractvalue " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(isNull + " = icmp eq i32 " + tag + ", 0");
            return isNull;
        }
        String ptr = extractNullablePtr(val, fn);
        String isNull = fn.nextTemp("isnull");
        fn.emit(isNull + " = icmp eq ptr " + ptr + ", null");
        return isNull;
    }

    private String extractNullablePtr(LlvmValue val, FunctionBuilder fn) {
        if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(val.llvmType())) {
            String obj = fn.nextTemp("if.ptr");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            return obj;
        }
        return val.operand();
    }

    private LlvmValue emitSafeNullGuard(
            LlvmValue receiver,
            SemanticType resultType,
            String nonNullLabelHint,
            FunctionBuilder fn,
            Supplier<LlvmValue> nonNullAction
    ) {
        String isNull = emitIsNull(receiver, fn);
        String nonNullLbl = fn.nextLabel(nonNullLabelHint);
        String doneLbl = fn.nextLabel("safe.done");
        String startBlock = fn.currentBlock();

        fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

        fn.startBlock(nonNullLbl);
        LlvmValue result = nonNullAction.get();
        String nonNullEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String resLlvm = LlvmTypeMapper.map(resultType);
        String zero = LlvmTypeMapper.zeroValue(resultType);
        String phi = fn.nextTemp("safe.val");
        fn.emit(phi + " = phi " + resLlvm + " [ " + zero + ", %" + startBlock + " ], [ " + result.operand() + ", %" + nonNullEnd + " ]");
        return new LlvmValue(resLlvm, phi, resultType);
    }

    private static boolean isPackedValueType(SemanticType type) {
        return type instanceof CompositeSemanticType c && c.isValueType() && c.isPacked();
    }

    private boolean isPackedLValue(Expression expr) {
        if (isPackedValueType(exprType(expr))) {
            return true;
        }
        if (expr instanceof MemberAccessExpression mem) {
            return model.getResolvedField(mem).map(f -> !f.isStatic() && f.owner().isPacked()).orElse(false);
        }
        if (expr instanceof IdentifierExpression id) {
            return model.getSymbol(id).orElse(null) instanceof FieldSymbol f && !f.isStatic() && f.owner().isPacked();
        }
        return false;
    }

    private LlvmValue loadSlot(String ptr, SemanticType type, String hint, FunctionBuilder fn) {
        return loadSlot(ptr, type, hint, isPackedValueType(type), fn);
    }

    private LlvmValue loadSlot(String ptr, SemanticType type, String hint, boolean unaligned, FunctionBuilder fn) {
        String llvmType = LlvmTypeMapper.map(type);
        String val = fn.nextTemp(sanitizeHint(hint));
        String alignSuffix = (unaligned || isPackedValueType(type)) ? ", align 1" : "";
        fn.emit(val + " = load " + llvmType + ", ptr " + ptr + alignSuffix);
        return new LlvmValue(llvmType, val, type);
    }

    private void emitStore(String llvmType, String operand, String ptr, boolean unaligned, FunctionBuilder fn) {
        String alignSuffix = unaligned ? ", align 1" : "";
        fn.emit("store " + llvmType + " " + operand + ", ptr " + ptr + alignSuffix);
    }

    private void storeInitializedSlot(Expression init, SemanticType targetType, String slotPtr, CodegenContext ctx) {
        storeInitializedSlot(init, targetType, slotPtr, isPackedValueType(targetType), ctx);
    }

    private void storeInitializedSlot(Expression init, SemanticType targetType, String slotPtr, boolean unaligned, CodegenContext ctx) {
        String llvmType = LlvmTypeMapper.map(targetType);
        boolean unal = unaligned || isPackedValueType(targetType);
        if (model.isZeroInitialized(init)) {
            emitStore(llvmType, LlvmTypeMapper.zeroValue(targetType), slotPtr, unal, ctx.fn());
        } else {
            LlvmValue val = convertValue(eval(init, ctx), targetType, ctx.fn());
            emitStore(llvmType, val.operand(), slotPtr, unal, ctx.fn());
        }
    }

    private void emitStatementList(List<Statement> statements, CodegenContext ctx) {
        for (Statement stmt : statements) {
            if (ctx.fn().isTerminated()) {
                break;
            }
            stmt.accept(this, ctx);
        }
    }

    private void withLoopTargets(
            CodegenContext ctx,
            String label,
            String breakLabel,
            String continueLabel,
            Runnable bodyEmitter
    ) {
        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(breakLabel);
        CodegenContext.JumpTarget contTarget = new CodegenContext.JumpTarget(continueLabel);
        ctx.breakTargets.push(breakTarget);
        ctx.continueTargets.push(contTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
            ctx.labeledContinueTargets.put(label, contTarget);
        }
        try {
            bodyEmitter.run();
        } finally {
            ctx.breakTargets.pop();
            ctx.continueTargets.pop();
            if (label != null) {
                ctx.labeledBreakTargets.remove(label);
                ctx.labeledContinueTargets.remove(label);
            }
        }
    }

    private LlvmValue negateBooleanIfNeeded(String i1Operand, boolean negate, String hint, FunctionBuilder fn) {
        if (!negate) {
            return new LlvmValue("i1", i1Operand, PrimitiveType.BOOLEAN);
        }
        String ne = fn.nextTemp(hint);
        fn.emit(ne + " = xor i1 " + i1Operand + ", true");
        return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
    }

    private SemanticType resolveCommonComparisonType(SemanticType left, SemanticType right) {
        if (left.equals(right)) {
            return left;
        }
        Optional<PrimitiveType> common = TypeCompatibility.commonNumericType(left, right);
        if (common.isPresent()) {
            return common.get();
        }
        if (left instanceof PrimitiveType lp && right instanceof PrimitiveType rp) {
            if (lp.isUnsignedInteger() && rp.isSignedInteger()) {
                return lp.rank() >= rp.rank() ? lp : rp;
            }
            if (rp.isUnsignedInteger() && lp.isSignedInteger()) {
                return rp.rank() >= lp.rank() ? rp : lp;
            }
        }
        return left;
    }

    private LlvmValue emitPolymorphicOrRefCast(LlvmValue src, SemanticType targetType, FunctionBuilder fn) {
        SemanticType srcType = src.semanticType();
        if (srcType == NullType.INSTANCE) {
            return new LlvmValue(LlvmTypeMapper.map(targetType), LlvmTypeMapper.zeroValue(targetType), targetType);
        }
        if (srcType instanceof ManagedRefSemanticType && targetType instanceof ManagedRefSemanticType) {
            return new LlvmValue(LlvmTypeMapper.map(targetType), src.operand(), targetType);
        }
        if (TypeCompatibility.isAssignable(targetType, srcType, null, false)) {
            return convertValue(src, targetType, fn);
        }

        // Downcast / cross-cast to Class
        if (targetType instanceof CompositeSemanticType tc && tc.isClass()) {
            ensureTypeInfoDeclared(tc);
            String targetTi = "@" + NameMangler.mangleTypeInfo(tc);
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoCheckTypeInfo();
                String obj = fn.nextTemp("ic.obj");
                String it = fn.nextTemp("ic.it");
                String isNull = fn.nextTemp("ic.isnull");
                String checkLbl = fn.nextLabel("ic.check");
                String doneLbl = fn.nextLabel("ic.done");
                fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 1");
                fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + checkLbl);

                fn.startBlock(checkLbl);
                String actualTi = fn.nextTemp("ic.ti");
                fn.emit(actualTi + " = load ptr, ptr " + it);
                fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN + "(ptr " + actualTi + ", ptr " + targetTi + ")");
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                return new LlvmValue("ptr", obj, tc);
            }
            runtime.requireOoCheckClassCast();
            String checked = fn.nextTemp("cc");
            fn.emit(checked + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + src.operand() + ", ptr " + targetTi + ")");
            return new LlvmValue("ptr", checked, tc);
        }

        // Dynamic cast to Interface
        if (targetType instanceof CompositeSemanticType tc && tc.isInterface()) {
            ensureIfaceIdDeclared(tc);
            String ifaceId = "@" + NameMangler.mangleIfaceId(tc);
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoIfaceCast();
                String res = fn.nextTemp("ifcast");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                        + "(" + src.typed() + ", ptr " + ifaceId + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
            runtime.requireOoDynToIface();
            String res = fn.nextTemp("d2i");
            fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + src.operand() + ", ptr " + ifaceId + ")");
            return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
        }

        // Unbox Interface -> Struct / Union value type
        if (targetType instanceof CompositeSemanticType tc && tc.isValueType()
                && srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
            runtime.requireOoCheckTypeInfo();
            runtime.declareAbort();
            ensureTypeInfoDeclared(tc);
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String trapLbl = fn.nextLabel("ub.trap");
            String okLbl = fn.nextLabel("ub.ok");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

            fn.startBlock(trapLbl);
            fn.emit("call void @abort()");
            fn.emitTerminator("unreachable");

            fn.startBlock(okLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(tc) + ")");
            return loadSlot(obj, tc, "unbox", fn);
        }

        return convertValue(src, targetType, fn);
    }

    private LlvmValue convertValue(LlvmValue val, SemanticType targetType, FunctionBuilder fn) {
        SemanticType srcType = val.semanticType();
        if (srcType.equals(targetType)) {
            return val;
        }
        String dstLlvm = LlvmTypeMapper.map(targetType);
        if (targetType == DynamicValueType.INSTANCE) {
            return emitBoxDynamicValue(val, srcType, fn);
        }
        if (srcType == DynamicValueType.INSTANCE) {
            return emitUnboxDynamicValue(val, targetType, false, fn);
        }
        if (targetType == DummySemanticType.INSTANCE && srcType instanceof CompositeSemanticType sc && sc.isDummy()) {
            return emitPromoteStaticDummyToDynamic(val, sc, fn);
        }
        if (targetType instanceof StructuralDummyType sd) {
            return emitConvertToStructuralDummy(val, sd, fn);
        }
        if (srcType == NullType.INSTANCE) {
            return new LlvmValue(dstLlvm, LlvmTypeMapper.zeroValue(targetType), targetType);
        }

        // OO conversions involving Interface / Class / Object / Implementing Struct
        if (targetType instanceof CompositeSemanticType tc && tc.isInterface()) {
            // Class -> Interface (consulta dinâmica via TypeInfo para preservar overrides e tipo real de subclasses)
            if (srcType instanceof CompositeSemanticType sc && sc.isClass() && sc.isSubtypeOf(tc)) {
                runtime.requireOoDynToIface();
                ensureIfaceIdDeclared(tc);
                String res = fn.nextTemp("cls2if");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                        + "(ptr " + val.operand() + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
            // Enum -> Interface (zero-malloc: points directly into static @__mar_enum_data_<E>[ord])
            if (srcType instanceof CompositeSemanticType sc && sc.isEnum() && sc.isSubtypeOf(tc)) {
                ensureItableDeclared(sc, tc);
                String dataPtr = emitEnumDataEntryPtr(sc, val.operand(), fn);
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, dataPtr, "@" + NameMangler.mangleItable(sc, tc), "iface"), tc);
            }
            // Value Struct/Union -> Interface (box on heap)
            if (srcType instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
                runtime.declareMalloc();
                ensureItableDeclared(sc, tc);
                String box = fn.nextTemp("box");
                fn.emit(box + " = call ptr @malloc(i64 " + sc.sizeBytes() + ")");
                fn.emit("store " + val.typed() + ", ptr " + box);
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, box, "@" + NameMangler.mangleItable(sc, tc), "iface"), tc);
            }
            // ManagedRef(Enum) -> Interface (null-safe lookup into static @__mar_enum_data_<E>[ord])
            if (srcType instanceof ManagedRefSemanticType(SemanticType refTarget)
                    && refTarget instanceof CompositeSemanticType sc && sc.isEnum() && sc.isSubtypeOf(tc)) {
                ensureItableDeclared(sc, tc);
                String isNull = fn.nextTemp("up.isnull");
                String nonNullLbl = fn.nextLabel("up.enum.nn");
                String doneLbl = fn.nextLabel("up.enum.done");
                String startBlock = fn.currentBlock();
                fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                fn.startBlock(nonNullLbl);
                LlvmValue enumVal = loadSlot(val.operand(), sc, "up.enum", fn);
                String dataPtr = emitEnumDataEntryPtr(sc, enumVal.operand(), fn);
                String packed = LlvmRuntimeEmitter.packInterface(fn, dataPtr, "@" + NameMangler.mangleItable(sc, tc), "iface");
                String nnEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("up.if");
                fn.emit(phi + " = phi " + LlvmTypeMapper.IFACE_LLVM_TYPE
                        + " [ zeroinitializer, %" + startBlock + " ], [ " + packed + ", %" + nnEnd + " ]");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, phi, tc);
            }
            // ManagedRef(Struct/Union) -> Interface (zero-copy heap pointer)
            if (srcType instanceof ManagedRefSemanticType(SemanticType refTarget)
                    && refTarget instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
                ensureItableDeclared(sc, tc);
                String isNull = fn.nextTemp("up.isnull");
                String itPtr = fn.nextTemp("up.it");
                fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                fn.emit(itPtr + " = select i1 " + isNull + ", ptr null, ptr @" + NameMangler.mangleItable(sc, tc));
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, val.operand(), itPtr, "iface"), tc);
            }
            // SubInterface -> SuperInterface
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoIfaceCast();
                ensureIfaceIdDeclared(tc);
                String res = fn.nextTemp("ifup");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                        + "(" + val.typed() + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
        }

        // Raw function pointer Ret(P...) -> Managed Delegate Ret(P...)^
        if (TypeCompatibility.isDelegateType(targetType) && srcType instanceof FunctionSemanticType fnSig) {
            String tramp = emitRawFnDelegateTrampoline(fnSig);
            String isNull = fn.nextTemp("fn.isnull");
            String fnSlot = fn.nextTemp("del.fn");
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emit(fnSlot + " = select i1 " + isNull + ", ptr null, ptr @" + tramp);
            return new LlvmValue(
                    LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                    LlvmRuntimeEmitter.packDelegate(fn, fnSlot, val.operand(), "del"),
                    targetType
            );
        }

        // Interface -> Object (extract object ptr)
        if (targetType == ObjectSemanticType.INSTANCE
                && srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
            String objPtr = fn.nextTemp("if.to.obj");
            fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            return new LlvmValue("ptr", objPtr, ObjectSemanticType.INSTANCE);
        }

        if ("ptr".equals(val.llvmType()) && "ptr".equals(dstLlvm)) {
            return new LlvmValue("ptr", val.operand(), targetType);
        }

        if (srcType instanceof PrimitiveType sp && targetType instanceof PrimitiveType tp) {
            boolean srcIntLike = sp.isInteger() || sp.isChar() || sp.isBoolean();
            boolean dstIntLike = tp.isInteger() || tp.isChar() || tp.isBoolean();

            if (srcIntLike && dstIntLike) {
                int srcBits = LlvmTypeMapper.intBitWidth(sp);
                int dstBits = LlvmTypeMapper.intBitWidth(tp);
                if (srcBits == dstBits) {
                    return new LlvmValue(dstLlvm, val.operand(), tp);
                }
                String temp = fn.nextTemp("conv");
                if (srcBits < dstBits) {
                    String op = sp.isSignedInteger() ? "sext" : "zext";
                    fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                } else {
                    fn.emit(temp + " = trunc " + val.typed() + " to " + dstLlvm);
                }
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (srcIntLike && tp.isFloating()) {
                int srcBits = LlvmTypeMapper.intBitWidth(sp);
                if (tp == PrimitiveType.DECIMAL) {
                    runtime.requireI128ToF128();
                    LlvmValue w128 = srcBits == 128 ? val : convertValue(val, sp.isSignedInteger() ? PrimitiveType.CENT : PrimitiveType.UCENT, fn);
                    String res = fn.nextTemp("i2q");
                    fn.emit(res + " = call fp128 @" + LlvmRuntimeEmitter.I128_TO_F128_FN
                            + "(i128 " + w128.operand() + ", i1 " + sp.isSignedInteger() + ")");
                    return new LlvmValue("fp128", res, tp);
                }
                if (srcBits == 128) {
                    runtime.requireI128ToIeeeBits();
                    int expB = ieeeExpBits(tp), fracB = ieeeFracBits(tp);
                    String raw64 = fn.nextTemp("i128f");
                    fn.emit(raw64 + " = call i64 @" + LlvmRuntimeEmitter.I128_TO_IEEE_BITS_FN
                            + "(i128 " + val.operand() + ", i1 " + sp.isSignedInteger() + ", i32 " + expB + ", i32 " + fracB + ")");
                    return unpackIeee64ToFloat(raw64, tp, fn);
                }
                String temp = fn.nextTemp("i2f");
                String op = sp.isSignedInteger() ? "sitofp" : "uitofp";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && dstIntLike) {
                int dstBits = LlvmTypeMapper.intBitWidth(tp);
                if (sp == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToI128();
                    String v128 = fn.nextTemp("q2i");
                    fn.emit(v128 + " = call i128 @" + LlvmRuntimeEmitter.F128_TO_I128_FN
                            + "(fp128 " + val.operand() + ", i1 " + tp.isSignedInteger() + ")");
                    if (dstBits == 128) {
                        return new LlvmValue("i128", v128, tp);
                    }
                    String tr = fn.nextTemp("q2it");
                    fn.emit(tr + " = trunc i128 " + v128 + " to " + dstLlvm);
                    return new LlvmValue(dstLlvm, tr, tp);
                }
                if (dstBits == 128) {
                    runtime.requireF64ToF128();
                    runtime.requireF128ToI128();
                    LlvmValue d = sp == PrimitiveType.DOUBLE ? val : convertValue(val, PrimitiveType.DOUBLE, fn);
                    String q = fn.nextTemp("d2q");
                    String v128 = fn.nextTemp("q2i");
                    fn.emit(q + " = call fp128 @" + LlvmRuntimeEmitter.F64_TO_F128_FN + "(double " + d.operand() + ")");
                    fn.emit(v128 + " = call i128 @" + LlvmRuntimeEmitter.F128_TO_I128_FN
                            + "(fp128 " + q + ", i1 " + tp.isSignedInteger() + ")");
                    return new LlvmValue("i128", v128, tp);
                }
                String temp = fn.nextTemp("f2i");
                String op = tp.isSignedInteger() ? "fptosi" : "fptoui";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && tp.isFloating()) {
                if (sp == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToIeeeBits();
                    int expB = ieeeExpBits(tp), fracB = ieeeFracBits(tp);
                    String raw64 = fn.nextTemp("q2f");
                    fn.emit(raw64 + " = call i64 @" + LlvmRuntimeEmitter.F128_TO_IEEE_BITS_FN
                            + "(fp128 " + val.operand() + ", i32 " + expB + ", i32 " + fracB + ")");
                    return unpackIeee64ToFloat(raw64, tp, fn);
                }
                if (tp == PrimitiveType.DECIMAL) {
                    runtime.requireF64ToF128();
                    LlvmValue d = sp == PrimitiveType.DOUBLE ? val : convertValue(val, PrimitiveType.DOUBLE, fn);
                    String res = fn.nextTemp("d2q");
                    fn.emit(res + " = call fp128 @" + LlvmRuntimeEmitter.F64_TO_F128_FN + "(double " + d.operand() + ")");
                    return new LlvmValue("fp128", res, tp);
                }
                int srcRank = LlvmTypeMapper.floatRank(sp);
                int dstRank = LlvmTypeMapper.floatRank(tp);
                if (srcRank == dstRank) {
                    String mid = fn.nextTemp("fmid");
                    String out = fn.nextTemp("fconv");
                    fn.emit(mid + " = fpext " + val.typed() + " to float");
                    fn.emit(out + " = fptrunc float " + mid + " to " + dstLlvm);
                    return new LlvmValue(dstLlvm, out, tp);
                }
                String temp = fn.nextTemp("fconv");
                String op = srcRank < dstRank ? "fpext" : "fptrunc";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }
        }

        return new LlvmValue(dstLlvm, val.operand(), targetType);
    }

    private static int ieeeExpBits(PrimitiveType p) {
        return switch (p) {
            case HALF -> 5;
            case BHALF, FLOAT -> 8;
            case DOUBLE -> 11;
            case DECIMAL -> 15;
            default -> throw new IllegalStateException("Not a floating type: " + p);
        };
    }

    private static int ieeeFracBits(PrimitiveType p) {
        return switch (p) {
            case HALF -> 10;
            case BHALF -> 7;
            case FLOAT -> 23;
            case DOUBLE -> 52;
            case DECIMAL -> 112;
            default -> throw new IllegalStateException("Not a floating type: " + p);
        };
    }

    private static LlvmValue unpackIeee64ToFloat(String raw64, PrimitiveType tp, FunctionBuilder fn) {
        String flTy = LlvmTypeMapper.map(tp);
        return switch (tp) {
            case HALF, BHALF -> {
                String b16 = fn.nextTemp("fb16"), fv = fn.nextTemp("fv");
                fn.emit(b16 + " = trunc i64 " + raw64 + " to i16");
                fn.emit(fv + " = bitcast i16 " + b16 + " to " + flTy);
                yield new LlvmValue(flTy, fv, tp);
            }
            case FLOAT -> {
                String b32 = fn.nextTemp("fb32"), fv = fn.nextTemp("fv");
                fn.emit(b32 + " = trunc i64 " + raw64 + " to i32");
                fn.emit(fv + " = bitcast i32 " + b32 + " to float");
                yield new LlvmValue("float", fv, tp);
            }
            case DOUBLE -> {
                String fv = fn.nextTemp("fv");
                fn.emit(fv + " = bitcast i64 " + raw64 + " to double");
                yield new LlvmValue("double", fv, tp);
            }
            default -> throw new IllegalStateException("Unexpected target float type: " + tp);
        };
    }

    private String widenInteger(String operand, int srcBits, int dstBits, boolean signed, FunctionBuilder fn) {
        if (srcBits == dstBits) {
            return operand;
        }
        String ext = signed ? "sext" : "zext";
        String tmp = fn.nextTemp("wint");
        fn.emit(tmp + " = " + ext + " i" + srcBits + " " + operand + " to i" + dstBits);
        return tmp;
    }

    private LlvmValue eval(Expression expr, CodegenContext ctx) {
        return expr.accept(this, ctx);
    }

    private List<LlvmValue> evalArgs(List<Expression> exprs, CodegenContext ctx) {
        List<LlvmValue> args = new ArrayList<>(exprs.size());
        for (Expression arg : exprs) {
            args.add(eval(arg, ctx));
        }
        return args;
    }

    private SemanticType exprType(Expression expr) {
        return model.getExpressionType(expr).orElseThrow(
                () -> new IllegalStateException("Missing semantic type for expression at " + expr.pos())
        );
    }

    private FunctionSymbol getFunctionSymbol(FunctionDeclarationStatement decl) {
        return (FunctionSymbol) model.getSymbol(decl).orElseThrow(
                () -> new IllegalStateException("Missing FunctionSymbol for '" + decl.name().lexeme() + "'")
        );
    }

    private CompositeSemanticType getCompositeOwner(Statement typeDecl) {
        return ((TypeSymbol) model.getSymbol(typeDecl).orElseThrow()).type();
    }

    private CompositeSemanticType extractCompositeOwner(SemanticType rawType) {
        return switch (rawType) {
            case CompositeSemanticType c -> c;
            case PointerSemanticType(SemanticType pointee) when pointee instanceof CompositeSemanticType c -> c;
            case ManagedRefSemanticType(SemanticType target) when target instanceof CompositeSemanticType c -> c;
            default -> null;
        };
    }

    private List<Statement> getCompositeMembers(Statement typeDecl) {
        return switch (typeDecl) {
            case StructDeclarationStatement s -> s.members();
            case UnionDeclarationStatement u -> u.members();
            case ClassDeclarationStatement c -> c.members();
            case InterfaceDeclarationStatement i -> i.members();
            case EnumDeclarationStatement e -> e.members();
            case DummyDeclarationStatement d -> new ArrayList<>(d.fields());
            default -> List.of();
        };
    }

    private String emitFieldPtr(String basePtr, CompositeSemanticType owner, FieldSymbol field, FunctionBuilder fn) {
        if (owner.isUnion()) {
            return basePtr;
        }
        String structType = owner.isEnum() ? owner.enumDataLlvmTypeName() : owner.llvmTypeName();
        String ptr = fn.nextTemp("f." + sanitizeHint(field.name()));
        fn.emit(ptr + " = getelementptr " + structType + ", ptr " + basePtr + ", i32 0, i32 " + field.fieldIndex());
        return ptr;
    }

    private String spillToTempSlot(LlvmValue val, FunctionBuilder fn) {
        String slot = fn.emitEntryAlloca(val.llvmType(), "tmp.comp");
        fn.emit("store " + val.typed() + ", ptr " + slot);
        return slot;
    }

    private String resolveVariableAddress(VariableSymbol varSym, CodegenContext ctx) {
        String local = ctx.localAddresses.get(varSym);
        if (local != null) {
            return local;
        }
        String global = globalAddresses.get(varSym);
        if (global != null) {
            return global;
        }
        if (!model.getOwnerModule(varSym).equals(model.moduleId()) || model.isExternalSymbol(varSym)) {
            String llvmName = "@" + NameMangler.mangleGlobalVariable(varSym, model);
            module.declareExtern(llvmName, llvmName + " = external global " + LlvmTypeMapper.map(varSym.type()));
            globalAddresses.put(varSym, llvmName);
            return llvmName;
        }
        throw new IllegalStateException("No address registered for variable '" + varSym.name() + "'.");
    }

    private String resolveStaticFieldAddress(FieldSymbol field) {
        String addr = staticFieldAddresses.get(field);
        if (addr != null) {
            return addr;
        }
        String llvmName = "@" + NameMangler.mangleStaticField(field.owner(), field);
        String llvmType = LlvmTypeMapper.map(field.type());
        module.declareExtern(llvmName, llvmName + " = external global " + llvmType);
        staticFieldAddresses.put(field, llvmName);
        return llvmName;
    }

    private void ensureFunctionDeclared(FunctionSymbol target) {
        if (locallyEmittedSpecializedFunctions.contains(target)) {
            return;
        }
        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(target);
        if (ownerOpt.isPresent()) {
            if (isDefinedInThisModule(ownerOpt.get())) {
                return;
            }
            declareFunctionSignature(target);
            return;
        }
        ModuleId ownerMod = model.getOwnerModule(target);
        if (ownerMod.equals(model.moduleId()) && !model.isExternalSymbol(target)) {
            return;
        }
        declareFunctionSignature(target);
    }

    private void ensureMemberFunctionDeclared(
            CompositeSemanticType owner,
            FunctionSymbol target,
            boolean isConstructor,
            boolean isStatic
    ) {
        if (isDefinedInThisModule(owner) || locallyEmittedSpecializedFunctions.contains(target)) {
            return;
        }
        String mangled = NameMangler.mangleMemberFunction(owner, target, isConstructor, isStatic);
        FunctionSemanticType sig = target.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());
        StringBuilder params = new StringBuilder();
        if (!isStatic) {
            params.append(owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
        }
        for (String pType : llvmParamTypes(sig)) {
            if (!params.isEmpty()) params.append(", ");
            params.append(pType);
        }
        module.declareExtern(mangled, "declare " + retType + " @" + mangled + "(" + params + ")");
    }

    private void declareFunctionSignature(FunctionSymbol target) {
        String mangled = NameMangler.mangleFunction(target, model);
        FunctionSemanticType sig = target.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());
        StringBuilder params = new StringBuilder();

        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(target);
        boolean hasThis = ownerOpt.isPresent() && !model.isStaticMethod(target);
        if (hasThis) {
            params.append(ownerOpt.get().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
        }

        if (target.isExtern()) {
            String cParams = formatCVariadicSignatureTypes(sig);
            if (!cParams.isEmpty()) {
                if (!params.isEmpty()) params.append(", ");
                params.append(cParams);
            }
        } else {
            for (String pType : llvmParamTypes(sig)) {
                if (!params.isEmpty()) params.append(", ");
                params.append(pType);
            }
        }
        module.declareExtern(mangled, "declare " + retType + " @" + mangled + "(" + params + ")");
    }

    private String formatCVariadicSignatureTypes(FunctionSemanticType sig) {
        StringBuilder sb = new StringBuilder();
        int fixedCount = sig.minArity();
        for (int i = 0; i < fixedCount; i++) {
            if (i > 0) sb.append(", ");
            sb.append(LlvmTypeMapper.map(sig.parameterTypes().get(i)));
        }
        if (sig.variadic()) {
            if (fixedCount > 0) sb.append(", ");
            sb.append("...");
        }
        return sb.toString();
    }

    private String currentGlobalInitFnName() {
        return model.moduleId().isAnonymous()
                ? GLOBAL_INIT_FN
                : NameMangler.mangleModuleInit(model.moduleId());
    }

    private void emitStartupCalls(FunctionBuilder fn) {
        for (String depInit : model.dependencyInitFunctions()) {
            module.declareExtern(depInit, "declare void @" + depInit + "()");
            fn.emit("call void @" + depInit + "()");
        }
        if (hasGlobalInitializer) {
            fn.emit("call void @" + currentGlobalInitFnName() + "()");
        }
    }

    private boolean isPostfix(UnaryExpression expr) {
        Position opPos = expr.operator().pos();
        Position operandPos = expr.operand().pos();
        return opPos.row() > operandPos.row()
                || (opPos.row() == operandPos.row() && opPos.col() > operandPos.col());
    }

    private String formatTypedArgs(List<LlvmValue> args) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(args.get(i).typed());
        }
        return sb.toString();
    }

    private String sanitizeHint(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? "v" : sb.toString();
    }
}
