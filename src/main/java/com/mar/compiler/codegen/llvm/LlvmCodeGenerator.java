package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.ASTVisitor;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.pass.ConstExpressionEvaluator;
import com.mar.compiler.semantic.pass.DevirtualizationAnalyzer;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.util.*;
import java.util.function.Supplier;

public final class LlvmCodeGenerator implements ASTVisitor<LlvmValue, LlvmCodeGenerator.CodegenContext> {

    private static final String GLOBAL_INIT_FN = "__mar_init_globals";

    public static final class CodegenContext {
        final FunctionBuilder fn;
        final Map<VariableSymbol, String> localAddresses;
        final Map<VariableSymbol, String> boxedLocalPtrSlots = new IdentityHashMap<>();
        private final Deque<JumpTarget> breakTargets = new ArrayDeque<>();
        private final Deque<JumpTarget> continueTargets = new ArrayDeque<>();
        private final Map<String, JumpTarget> labeledBreakTargets = new HashMap<>();
        private final Map<String, JumpTarget> labeledContinueTargets = new HashMap<>();
        private final Deque<YieldTarget> yieldTargets = new ArrayDeque<>();
        private final Deque<CleanupScope> cleanupScopes = new ArrayDeque<>();
        final SemanticType returnType;
        final String thisPtr;
        final CompositeSemanticType currentType;
        final boolean isEnumStorageThis;
        boolean hasFunctionArcMark = false;
        boolean inUnsafe = false;
        String traceLinePtr = null;
        LlvmAsyncCodegen.AsyncStateContext asyncState = null;
        private String pendingLabel;

        boolean isAsyncPoll() {
            return asyncState != null;
        }

        sealed interface CleanupScope permits ExFramePop, FinallyCleanup, ResourceCleanup, ArcScopeCleanup, AsyncHandlerRestore {
        }

        record ExFramePop(String framePtr) implements CleanupScope {
        }

        record FinallyCleanup(BlockStatement finallyBlock) implements CleanupScope {
        }

        record ResourceCleanup(List<LlvmExceptionCodegen.ResourceSlot> resources) implements CleanupScope {
        }

        record ArcScopeCleanup(String savedArcTop) implements CleanupScope {
        }

        record AsyncHandlerRestore(int prevHandlerId) implements CleanupScope {
        }

        public record JumpTarget(String label, int cleanupDepth) {
            public JumpTarget(String label) {
                this(label, 0);
            }
        }

        public record YieldTarget(String slotPtr, SemanticType targetType, String mergeLabel, int cleanupDepth) {
            public YieldTarget(String slotPtr, SemanticType targetType, String mergeLabel) {
                this(slotPtr, targetType, mergeLabel, 0);
            }
        }

        int cleanupDepth() {
            return cleanupScopes.size();
        }

        void pushCleanup(CleanupScope scope) {
            cleanupScopes.push(scope);
        }

        CleanupScope popCleanup() {
            return cleanupScopes.pop();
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

    final SemanticModel model;
    private final TargetPlatform targetPlatform;

    final IrModuleBuilder module;

    final LlvmRuntimeEmitter runtime;

    final LlvmOoMetadataEmitter ooMeta;
    final LlvmHasCodegen hasGen;
    final LlvmDummyCodegen dummyGen;
    final LlvmBuiltInCodegen builtInGen;
    final LlvmEnumCodegen enumGen;
    final LlvmOperatorCodegen opGen;
    final LlvmExceptionCodegen excGen;
    final LlvmArcCodegen arcGen;
    final LlvmAsmCodegen asmGen;
    final LlvmAsyncCodegen asyncGen;
    final LlvmIntrinsicCodegen intrinsicGen;

    TargetPlatform targetPlatform() {
        return targetPlatform;
    }

    private final Map<VariableSymbol, String> globalAddresses = new IdentityHashMap<>();

    final Map<FieldSymbol, String> staticFieldAddresses;

    final Set<String> emittedThunks;

    private final Set<String> emittedComdats;

    boolean currentlyUnsafe = false;

    boolean isCurrentlyUnsafe() {
        return currentlyUnsafe;
    }

    private final Set<CompositeSemanticType> locallyEmittedSpecializedTypes = new HashSet<>();

    private final Set<FunctionSymbol> locallyEmittedSpecializedFunctions =
            Collections.newSetFromMap(new IdentityHashMap<>());

    private final Set<CompositeSemanticType> neededBuiltins;
    private final Set<CompositeSemanticType> emittedBuiltins;
    private final Set<FunctionSymbol> neededBuiltinFunctions;
    private final Set<FunctionSymbol> emittedBuiltinFunctions;
    private final Set<String> emittedTypeNames;
    private final Set<FieldSymbol> constantInitializedStaticFields =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> constantInitializedGlobals =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<VariableSymbol, Expression> globalInitializersBySymbol = new IdentityHashMap<>();
    private LlvmCodeGenerator coreCodeGenerator;

    private boolean hasGlobalInitializer = false;

    void requireBuiltinType(CompositeSemanticType type) {
        if (type == null || !type.isBuiltin() || locallyEmittedSpecializedTypes.contains(type)) {
            return;
        }
        if (emittedBuiltins.contains(type) || neededBuiltins.contains(type)) {
            return;
        }
        if (type == BuiltinTypes.THROWABLE) {
            requireBuiltinType(BuiltinTypes.STACK_TRACE_ELEMENT);
        }
        if (type.superClass().isPresent()) {
            requireBuiltinType(type.superClass().get());
        }
        for (CompositeSemanticType iface : type.interfaces()) {
            requireBuiltinType(iface);
        }
        neededBuiltins.add(type);
    }

    List<CompositeSemanticType> drainPendingBuiltins() {
        if (neededBuiltins.isEmpty()) {
            return List.of();
        }
        List<CompositeSemanticType> batch = new ArrayList<>();
        for (CompositeSemanticType t : neededBuiltins) {
            if (emittedBuiltins.add(t)) {
                batch.add(t);
            }
        }
        neededBuiltins.clear();
        return batch;
    }

    void requireBuiltinFunction(FunctionSymbol fn) {
        if (fn == null || emittedBuiltinFunctions.contains(fn) || neededBuiltinFunctions.contains(fn)) {
            return;
        }
        if (BuiltinTypes.declarationAstOf(fn).isPresent()) {
            neededBuiltinFunctions.add(fn);
        }
    }

    List<FunctionSymbol> drainPendingBuiltinFunctions() {
        if (neededBuiltinFunctions.isEmpty()) {
            return List.of();
        }
        List<FunctionSymbol> batch = new ArrayList<>();
        for (FunctionSymbol fn : neededBuiltinFunctions) {
            if (emittedBuiltinFunctions.add(fn)) {
                batch.add(fn);
            }
        }
        neededBuiltinFunctions.clear();
        return batch;
    }

    void emitCoreBuiltinFunction(FunctionSymbol fn) {
        Optional<FunctionDeclarationStatement> astOpt = BuiltinTypes.declarationAstOf(fn);
        if (astOpt.isEmpty()) {
            return;
        }
        FunctionDeclarationStatement decl = astOpt.get();
        LlvmCodeGenerator coreCg = getOrCreateCoreCodeGenerator();
        String mangled = NameMangler.mangleFunction(fn, coreCg.model);
        coreCg.emitCallableDefinition(
                null, fn, mangled, decl.parameters(), decl.body(),
                false, false, true, false, null, false
        );
    }

    boolean isDefinedInThisModule(CompositeSemanticType type) {
        return type.ownerModule().equals(model.moduleId())
                || locallyEmittedSpecializedTypes.contains(type)
                || (type.isBuiltin() && BuiltinTypes.declarationAstOf(type).isPresent());
    }

    boolean isLinkonceType(CompositeSemanticType owner) {
        return owner != null
                && (owner.isGenericSpecialization() || owner.isBuiltin())
                && !(owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous());
    }

    private String registerComdat(String symbolNameWithoutAt) {
        if (!targetPlatform().supportsComdat()) {
            return "";
        }
        if (emittedComdats.add(symbolNameWithoutAt)) {
            module.addGlobalDefinition("$" + symbolNameWithoutAt + " = comdat any");
        }
        return " comdat";
    }

    void addGlobalDef(String symbolNameWithoutAt, boolean linkonce, boolean isPrivate, String kindAndInit) {
        if (linkonce) {
            String comdat = registerComdat(symbolNameWithoutAt);
            String comdatClause = comdat.isEmpty() ? "" : "," + comdat;
            module.addGlobalDefinition("@" + symbolNameWithoutAt + " = linkonce_odr " + kindAndInit + comdatClause);
        } else {
            String linkage = isPrivate ? "internal " : "";
            module.addGlobalDefinition("@" + symbolNameWithoutAt + " = " + linkage + kindAndInit);
        }
    }

    String buildFunctionHeader(
            String retType,
            String mangled,
            String paramHeader,
            boolean internalLinkage,
            boolean linkonceOdr,
            boolean inlineHint
    ) {
        return buildFunctionHeader(retType, mangled, paramHeader, internalLinkage, linkonceOdr, inlineHint, false);
    }

    String buildFunctionHeader(
            String retType,
            String mangled,
            String paramHeader,
            boolean internalLinkage,
            boolean linkonceOdr,
            boolean inlineHint,
            boolean optNone
    ) {
        return buildFunctionHeader(
                retType,
                mangled,
                paramHeader,
                internalLinkage,
                linkonceOdr,
                inlineHint ? FunctionSymbol.InlineMode.HINT : FunctionSymbol.InlineMode.NONE,
                optNone
        );
    }

    String buildFunctionHeader(
            String retType,
            String mangled,
            String paramHeader,
            boolean internalLinkage,
            boolean linkonceOdr,
            FunctionSymbol.InlineMode inlineMode,
            boolean optNone
    ) {
        String linkage = linkonceOdr ? "linkonce_odr " : (internalLinkage ? "internal " : "");
        String attrs;
        if (optNone) {
            attrs = " noinline optnone";
        } else {
            attrs = switch (inlineMode != null ? inlineMode : FunctionSymbol.InlineMode.NONE) {
                case HINT -> " inlinehint";
                case ALWAYS -> " alwaysinline";
                case NEVER -> " noinline";
                case NONE -> "";
            };
        }
        String comdat = linkonceOdr ? registerComdat(mangled) : "";
        return "define " + linkage + retType + " @" + mangled + "(" + paramHeader + ")" + attrs + comdat;
    }

    public LlvmCodeGenerator(SemanticModel model) {
        this.model = Objects.requireNonNull(model, "model cannot be null");
        this.targetPlatform = model.layout().platform();
        this.module = new IrModuleBuilder();
        this.runtime = new LlvmRuntimeEmitter(this.module, this);
        this.staticFieldAddresses = new IdentityHashMap<>();
        this.emittedThunks = new HashSet<>();
        this.emittedComdats = new HashSet<>();
        this.neededBuiltins = new LinkedHashSet<>();
        this.emittedBuiltins = new HashSet<>();
        this.neededBuiltinFunctions = new LinkedHashSet<>();
        this.emittedBuiltinFunctions = Collections.newSetFromMap(new IdentityHashMap<>());
        this.emittedTypeNames = new HashSet<>();
        this.ooMeta = new LlvmOoMetadataEmitter(this);
        this.hasGen = new LlvmHasCodegen(this);
        this.dummyGen = new LlvmDummyCodegen(this);
        this.builtInGen = new LlvmBuiltInCodegen(this);
        this.enumGen = new LlvmEnumCodegen(this);
        this.opGen = new LlvmOperatorCodegen(this);
        this.excGen = new LlvmExceptionCodegen(this);
        this.arcGen = new LlvmArcCodegen(this);
        this.asmGen = new LlvmAsmCodegen(this);
        this.asyncGen = new LlvmAsyncCodegen(this);
        this.intrinsicGen = new LlvmIntrinsicCodegen(this);
    }

    private LlvmCodeGenerator(SemanticModel coreModel, LlvmCodeGenerator parent) {
        this.model = Objects.requireNonNull(coreModel, "coreModel cannot be null");
        this.targetPlatform = parent.targetPlatform;
        this.module = parent.module;
        this.runtime = parent.runtime;
        this.staticFieldAddresses = parent.staticFieldAddresses;
        this.emittedThunks = parent.emittedThunks;
        this.emittedComdats = parent.emittedComdats;
        this.neededBuiltins = parent.neededBuiltins;
        this.emittedBuiltins = parent.emittedBuiltins;
        this.neededBuiltinFunctions = parent.neededBuiltinFunctions;
        this.emittedBuiltinFunctions = parent.emittedBuiltinFunctions;
        this.emittedTypeNames = parent.emittedTypeNames;
        this.arcGen = parent.arcGen;
        this.ooMeta = new LlvmOoMetadataEmitter(this);
        this.hasGen = new LlvmHasCodegen(this);
        this.dummyGen = new LlvmDummyCodegen(this);
        this.builtInGen = new LlvmBuiltInCodegen(this);
        this.enumGen = new LlvmEnumCodegen(this);
        this.opGen = new LlvmOperatorCodegen(this);
        this.excGen = new LlvmExceptionCodegen(this);
        this.asmGen = new LlvmAsmCodegen(this);
        this.asyncGen = new LlvmAsyncCodegen(this);
        this.intrinsicGen = new LlvmIntrinsicCodegen(this);
    }

    private LlvmCodeGenerator getOrCreateCoreCodeGenerator() {
        if (this.model == BuiltinTypes.coreModel()) {
            return this;
        }
        if (coreCodeGenerator == null) {
            coreCodeGenerator = new LlvmCodeGenerator(BuiltinTypes.coreModel(), this);
        }
        return coreCodeGenerator;
    }

    LlvmValue emitConstValue(ConstExpressionEvaluator.ConstValue cv, SemanticType expectedType, FunctionBuilder fn) {
        SemanticType u = QualifiedSemanticType.unwrap(expectedType);
        return switch (cv) {
            case ConstExpressionEvaluator.BoolVal(boolean b) ->
                    new LlvmValue("i1", b ? "true" : "false", PrimitiveType.BOOLEAN);
            case ConstExpressionEvaluator.IntVal(java.math.BigInteger n, PrimitiveType pt) -> {
                PrimitiveType eff = (u instanceof PrimitiveType p && p.isInteger()) ? p : pt;
                yield new LlvmValue(LlvmTypeMapper.map(eff), n.toString(), eff);
            }
            case ConstExpressionEvaluator.CharVal(int cp) ->
                    new LlvmValue("i32", Integer.toString(cp), PrimitiveType.CHAR);
            case ConstExpressionEvaluator.FloatVal fv -> {
                PrimitiveType eff = (u instanceof PrimitiveType p && p.isFloating()) ? p : fv.type();
                yield new LlvmValue(LlvmTypeMapper.map(eff), fv.toLlvmHex(), eff);
            }
            case ConstExpressionEvaluator.StringVal(String s) ->
                    LlvmRuntimeEmitter.buildConstantStringValue(module.internString(s), fn);
        };
    }

    private CompositeSemanticType extractCompositeOrCompanionOwner(SemanticType rawType) {
        CompositeSemanticType owner = extractCompositeOwner(rawType);
        if (owner != null) {
            return owner;
        }
        SemanticType u = QualifiedSemanticType.unwrap(rawType);
        if (u instanceof OptionalSemanticType(SemanticType inner)) {
            u = QualifiedSemanticType.unwrap(inner);
        }
        if (u instanceof PointerSemanticType(SemanticType p)) {
            u = QualifiedSemanticType.unwrap(p);
        } else if (u instanceof ManagedRefSemanticType(SemanticType t)) {
            u = QualifiedSemanticType.unwrap(t);
        }
        return BuiltinTypes.primitiveCompanionOf(u);
    }

    void emitCoreBuiltinType(CompositeSemanticType type, Set<String> emittedTypeNames) {
        if (type == BuiltinTypes.TARGET_PLATFORM) {
            return;
        }
        emitTypeDefinitionIfNeeded(type, emittedTypeNames);
        Optional<Statement> astOpt = BuiltinTypes.declarationAstOf(type);
        if (astOpt.isPresent()) {
            Statement ast = astOpt.get();
            LlvmCodeGenerator coreCg = getOrCreateCoreCodeGenerator();
            coreCg.emitStaticFieldDeclarations(ast);
            coreCg.emitCompositeMembers(ast);
            coreCg.ooMeta.emitOoMetadataForType(type);
        } else {
            ooMeta.emitOoMetadataForType(type);
        }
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
            if (!PlatformFilter.isActive(stmt, targetPlatform())) {
                continue;
            }
            if (isConcreteTypeDecl(stmt)) {
                collectConcreteTypeDeclsRecursive(stmt, typeDecls);
            } else if (stmt instanceof VariableDeclarationStatement varDecl) {
                if (!PlatformFilter.hasExpect(varDecl.annotations())) {
                    globalDecls.add(varDecl);
                    for (VariableDeclarator declarator : varDecl.declarators()) {
                        if (declarator.initializer() != null) {
                            model.getVariableDeclaration(declarator)
                                    .ifPresent(sym -> globalInitializersBySymbol.put(sym, declarator.initializer()));
                        }
                    }
                }
            } else if (stmt instanceof FunctionDeclarationStatement fnDecl
                    && !fnDecl.isGeneric()
                    && model.getSymbol(fnDecl).isPresent()) {
                functionDecls.add(fnDecl);
                emitExternFunctionIfNeeded(fnDecl);
            }
        }

        for (VariableDeclarationStatement varDecl : globalDecls) {
            emitGlobalDeclaration(varDecl);
        }

        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            collectConcreteTypeDeclsRecursive(spec.clonedAst(), typeDecls);
        }

        emitGlobalInitializerFunction(globalDecls, typeDecls);

        for (Statement typeDecl : typeDecls) {
            emitCompositeMembers(typeDecl);
            ooMeta.emitOoMetadataIfNeeded(typeDecl);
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
            boolean isPrivate = (sym.modifiers().contains(TokenType.KW_PRIVATE)
                    || (owner != null && owner.modifiers().contains(TokenType.KW_PRIVATE)))
                    && model.moduleId().isAnonymous();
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
        boolean progressed = true;
        while (progressed) {
            progressed = false;
            if (arcGen.emitPendingDropFunctions()) {
                progressed = true;
            }
            if (runtime.emitRequestedHelpers()) {
                progressed = true;
            }
            if (excGen.emitNeededBuiltinTypes(emittedTypeNames)) {
                progressed = true;
            }
        }

        return module.build();
    }

    private void emitTypeDefinitionIfNeeded(
            CompositeSemanticType composite,
            Set<String> emittedTypeNames
    ) {
        if (!isDefinedInThisModule(composite)) {
            model.registerImportedComposite(composite);
        }
        if (composite.isStruct() || composite.isUnion() || composite.isClass() || composite.isDummy()) {
            if (emittedTypeNames.add(composite.llvmTypeName())) {
                for (FieldSymbol f : composite.instanceFields()) {
                    ensureTypeDefinitionsFor(f.type());
                }
                module.addTypeDefinition(LlvmTypeMapper.defineCompositeType(composite));
            }
        } else if (composite.isEnum() && !composite.instanceFields().isEmpty()) {
            if (emittedTypeNames.add(composite.enumDataLlvmTypeName())) {
                for (FieldSymbol f : composite.instanceFields()) {
                    ensureTypeDefinitionsFor(f.type());
                }
                module.addTypeDefinition(LlvmTypeMapper.defineEnumDataType(composite));
            }
        }
    }

    void ensureTypeDefinitionsFor(SemanticType type) {
        if (type == null || type.isError()) {
            return;
        }
        SemanticType u = QualifiedSemanticType.unwrap(type);
        if (u instanceof CompositeSemanticType comp) {
            emitTypeDefinitionIfNeeded(comp, emittedTypeNames);
        } else if (u instanceof OptionalSemanticType(SemanticType inner)) {
            ensureTypeDefinitionsFor(inner);
        } else if (u instanceof RectangularArraySemanticType(SemanticType elem, int _)) {
            ensureTypeDefinitionsFor(elem);
        } else if (u instanceof SliceSemanticType(SemanticType elem)) {
            ensureTypeDefinitionsFor(elem);
        } else if (u instanceof SliceViewSemanticType(SemanticType elem)) {
            ensureTypeDefinitionsFor(elem);
        } else if (u instanceof FixedArraySemanticType(SemanticType elem, long _)) {
            ensureTypeDefinitionsFor(elem);
        } else if (u instanceof PointerSemanticType(SemanticType pointee)) {
            ensureTypeDefinitionsFor(pointee);
        } else if (u instanceof ManagedRefSemanticType(SemanticType target)) {
            ensureTypeDefinitionsFor(target);
        } else if (u instanceof FunctionSemanticType fnSig) {
            ensureTypeDefinitionsFor(fnSig.returnType());
            for (SemanticType p : fnSig.parameterTypes()) {
                ensureTypeDefinitionsFor(p);
            }
        }
    }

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
                String linkage = (sym.isModulePrivate() && model.moduleId().isAnonymous()) ? "internal " : "";
                String constInit = (sym.isConst() && !sym.modifiers().contains(TokenType.KW_VOLATILE))
                        ? tryFormatStaticConst(sym.type(), declarator.initializer())
                        : null;
                if (constInit != null) {
                    constantInitializedGlobals.add(sym);
                    module.addGlobalDefinition(
                            llvmName + " = " + linkage + "constant " + llvmType + " " + constInit
                    );
                } else {
                    module.addGlobalDefinition(
                            llvmName + " = " + linkage + "global " + llvmType + " " + LlvmTypeMapper.zeroValue(sym.type())
                    );
                }
            }
        }
    }

    private void emitExternFunctionIfNeeded(FunctionDeclarationStatement decl) {
        if (decl.body() != null) {
            return;
        }
        FunctionSymbol sym = getFunctionSymbol(decl);
        if (sym.isIntrinsic()) {
            return;
        }
        declareFunctionSignature(sym);
    }

    private void emitFunctionDefinition(FunctionDeclarationStatement decl) {
        FunctionSymbol sym = getFunctionSymbol(decl);
        String mangled = NameMangler.mangleFunction(sym, model);
        boolean isEntryMain = model.isEntryModule()
                && model.getMainFunction().map(m -> m == sym).orElse(false);
        boolean isUserMainWrapperTarget = isEntryMain && NameMangler.USER_MAIN_SYMBOL.equals(mangled);
        boolean isDirectMain = isEntryMain && "main".equals(mangled);
        boolean isNonEntryMain = !isEntryMain && "main".equals(sym.name());
        boolean isPrivate = (sym.isModulePrivate() && model.moduleId().isAnonymous()) || isUserMainWrapperTarget || isNonEntryMain;

        emitCallableDefinition(null, sym, mangled, decl.parameters(), decl.body(), false, isPrivate, isDirectMain, null);
    }

    void emitCallableDefinition(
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

    void emitCallableDefinition(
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

    void emitCallableDefinition(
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
        Optional<SemanticModel.AsyncCallableInfo> asyncInfoOpt = model.getAsyncCallable(sym);
        if (asyncInfoOpt.isPresent()) {
            asyncGen.emitAsyncCallableDefinition(
                    owner, sym, mangled, rawParams, body, hasThis, internalLinkage, linkonceOdr, isEnumStorageThis, asyncInfoOpt.get()
            );
            return;
        }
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

        boolean hasTry = LlvmExceptionCodegen.containsTryStatement(body, model);
        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader(retType, mangled, paramHeader.toString(), internalLinkage, linkonceOdr, sym.inlineMode(), hasTry)
        );

        Map<VariableSymbol, String> locals = new IdentityHashMap<>();
        CodegenContext ctx = new CodegenContext(fn, locals, sig.returnType(), hasThis ? "%this" : null, owner, isEnumStorageThis);

        if (emitStartup) {
            emitStartupCalls(fn);
        }

        String fnArcMark = arcGen.initFunctionEntryArcMark(fn);
        ctx.hasFunctionArcMark = true;
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(fnArcMark));
        boolean skipTraceFrame = owner != null && (
                (BuiltinTypes.isThrowable(owner) && (classCtorNode != null || sym == BuiltinTypes.THROWABLE_FILL_IN_STACK_TRACE))
                        || (owner == BuiltinTypes.STACK_TRACE_ELEMENT && classCtorNode != null)
        );
        if (!skipTraceFrame) {
            String traceDisplayName = (owner != null) ? (owner.name() + "." + sym.name()) : sym.name();
            ModuleId originMod = (owner != null && owner.ownerModule() != null)
                    ? owner.ownerModule()
                    : model.getFunctionSpecialization(sym)
                    .map(spec -> spec.template().ownerModule())
                    .orElse(model.moduleId());
            emitTraceFrameEntry(traceDisplayName, sym.declarationPos(), originMod, ctx);
        }
        if (sym.modifiers().contains(TokenType.KW_SYNCHRONIZED) && owner != null) {
            runtime.requireMonitorRuntime();
            String monPtr;
            if (hasThis) {
                if (owner.isInterface()) {
                    String iobj = fn.nextTemp("sync.this");
                    fn.emit(iobj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " %this, 0");
                    monPtr = iobj;
                } else {
                    monPtr = "%this";
                }
            } else {
                monPtr = ooMeta.ensureAnyTypeInfoPtr(owner);
            }
            String monSlot = fn.emitEntryAlloca("ptr", "sync.m.slot");
            String monNode = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "sync.m.node");
            fn.emit("store ptr null, ptr " + monSlot);
            fn.emit("call void @" + LlvmRuntimeEmitter.MON_ENTER_FN + "(ptr " + monPtr + ")");
            fn.emit("store ptr " + monPtr + ", ptr " + monSlot);
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                    + "(ptr " + monNode + ", ptr " + monSlot + ", ptr @" + LlvmRuntimeEmitter.MON_EXIT_SLOT_FN + ")");
        }
        boolean prevUnsafe = this.currentlyUnsafe;
        ctx.inUnsafe = sym.isUnsafeCall();
        this.currentlyUnsafe = ctx.inUnsafe;
        try {
            for (int i = 0; i < paramSymbols.size(); i++) {
                VariableSymbol paramSym = paramSymbols.get(i);
                String paramLlvmType = LlvmTypeMapper.map(paramSym.type());
                boolean isWeak = paramSym.modifiers().contains(TokenType.KW_WEAK);
                String destSlot;
                if (model.isBoxedCaptureVariable(paramSym)) {
                    runtime.requireArcRuntime();
                    String cellPtrSlot = fn.emitEntryAlloca("ptr", sanitizeHint(paramSym.name()) + ".cell");
                    long cellSize = Math.max(1L, model.layout().sizeOf(paramSym.type()).orElse(8L));
                    String cellDrop = arcGen.needsArc(paramSym.type())
                            ? arcGen.getSlotReleaseFnOperand(paramSym.type(), isWeak) : "null";
                    String cellPtr = fn.nextTemp(sanitizeHint(paramSym.name()) + ".box");
                    fn.emit(cellPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                            + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
                    arcGen.emitRetainValue(paramArgNames.get(i), paramSym.type(), isWeak, fn);
                    emitStore(paramLlvmType, paramArgNames.get(i), cellPtr, isPackedValueType(paramSym.type()), fn);
                    fn.emit("store ptr " + cellPtr + ", ptr " + cellPtrSlot);
                    arcGen.registerSlotCleanup(cellPtrSlot, ObjectSemanticType.INSTANCE, false, fn);
                    ctx.boxedLocalPtrSlots.put(paramSym, cellPtrSlot);
                    destSlot = cellPtr;
                } else {
                    String slot = fn.emitEntryAlloca(paramLlvmType, sanitizeHint(paramSym.name()));
                    arcGen.emitRetainValue(paramArgNames.get(i), paramSym.type(), isWeak, fn);
                    fn.emit("store " + paramLlvmType + " " + paramArgNames.get(i) + ", ptr " + slot);
                    arcGen.registerSlotCleanup(slot, paramSym.type(), isWeak, fn);
                    locals.put(paramSym, slot);
                    destSlot = slot;
                }

                Parameter rawParam = rawParams.get(i);
                Optional<SemanticModel.DestructureBinding> dBindOpt = model.getDestructureBinding(rawParam);
                if (dBindOpt.isPresent()) {
                    dummyGen.emitDestructurePrologue(dBindOpt.get(), paramArgNames.get(i), destSlot, locals, fn);
                }
            }

            List<Statement> stmts = body.statements();
            int startIdx = 0;
            if (owner != null && model.isConstructor(sym)) {
                int explicitIdx = model.getConstructorExplicitCallIndex(classCtorNode);
                if (explicitIdx < 0 && !stmts.isEmpty()
                        && stmts.getFirst() instanceof ExpressionStatement(Expression firstExpr)
                        && firstExpr instanceof CallExpression firstCall
                        && (model.isThisCall(firstCall) || model.isSuperCall(firstCall))) {
                    explicitIdx = 0;
                }
                if (explicitIdx >= 0 && explicitIdx < stmts.size()
                        && stmts.get(explicitIdx) instanceof ExpressionStatement(Expression expExpr)
                        && expExpr instanceof CallExpression explicitCall) {
                    for (int i = 0; i < explicitIdx; i++) {
                        if (fn.isTerminated()) {
                            break;
                        }
                        stmts.get(i).accept(this, ctx);
                    }
                    if (!fn.isTerminated()) {
                        if (model.isThisCall(explicitCall) && explicitCall.callee() instanceof ThisExpression) {
                            Optional<FunctionSymbol> targetCtorOpt = model.getResolvedConstructor(explicitCall);
                            if (targetCtorOpt.isPresent()) {
                                arcGen.runInTempScope(ctx, () -> {
                                    List<LlvmValue> thisArgs = evalArgsForSignature(explicitCall.arguments(), targetCtorOpt.get().signature(), ctx);
                                    emitInstanceMethodCall(owner, targetCtorOpt.get(), "%this", thisArgs, explicitCall, fn);
                                });
                            }
                        } else if (owner.isClass() && model.isSuperCall(explicitCall)
                                && explicitCall.callee() instanceof SuperExpression) {
                            CompositeSemanticType superCls = owner.superClass().orElseThrow();
                            Optional<FunctionSymbol> superCtorOpt = model.getResolvedConstructor(explicitCall);
                            if (superCtorOpt.isPresent()) {
                                arcGen.runInTempScope(ctx, () -> {
                                    List<LlvmValue> superArgs = evalArgsForSignature(explicitCall.arguments(), superCtorOpt.get().signature(), ctx);
                                    emitInstanceMethodCall(superCls, superCtorOpt.get(), "%this", superArgs, explicitCall, fn);
                                });
                            } else {
                                emitImplicitSuperChainInit(superCls, "%this", fn);
                            }
                            if (!fn.isTerminated() && owner.hasInstanceFieldInitializers()) {
                                emitFieldInitializerCall(owner, "%this", fn);
                            }
                        }
                    }
                    startIdx = explicitIdx + 1;
                } else if (classCtorNode != null && owner.isClass()) {
                    if (owner.superClass().isPresent()) {
                        Optional<FunctionSymbol> impSuper = model.getImplicitSuperConstructor(classCtorNode);
                        if (impSuper.isPresent()) {
                            emitInstanceMethodCall(owner.superClass().get(), impSuper.get(), "%this", List.of(), null, fn);
                        } else {
                            emitImplicitSuperChainInit(owner.superClass().get(), "%this", fn);
                        }
                    }
                    if (!fn.isTerminated() && owner.hasInstanceFieldInitializers()) {
                        emitFieldInitializerCall(owner, "%this", fn);
                    }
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
                    excGen.unwindCleanupsTo(0, ctx);
                    if (!fn.isTerminated()) {
                        fn.emitTerminator("ret void");
                    }
                } else {
                    fn.emitTerminator("unreachable");
                }
            }
        } finally {
            ctx.inUnsafe = false;
            this.currentlyUnsafe = prevUnsafe;
            ctx.popCleanup();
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

        boolean fullArgs = model.isMainFullArgs();
        String argc64 = fn.nextTemp("argc64");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        fn.emit(argc64 + " = sext i32 %argc to i64");

        String effCount;
        String allocCount;
        if (fullArgs) {
            String hasAny = fn.nextTemp("args.has");
            effCount = fn.nextTemp("args.cnt");
            allocCount = fn.nextTemp("args.alloc");
            fn.emit(hasAny + " = icmp sgt i64 " + argc64 + ", 0");
            fn.emit(effCount + " = select i1 " + hasAny + ", i64 " + argc64 + ", i64 0");
            fn.emit(allocCount + " = select i1 " + hasAny + ", i64 " + effCount + ", i64 1");
        } else {
            String hasUser = fn.nextTemp("args.has");
            String argcMinus1 = fn.nextTemp("argc.m1");
            effCount = fn.nextTemp("args.cnt");
            allocCount = fn.nextTemp("args.alloc");
            fn.emit(hasUser + " = icmp sgt i64 " + argc64 + ", 1");
            fn.emit(argcMinus1 + " = sub i64 " + argc64 + ", 1");
            fn.emit(effCount + " = select i1 " + hasUser + ", i64 " + argcMinus1 + ", i64 0");
            fn.emit(allocCount + " = select i1 " + hasUser + ", i64 " + effCount + ", i64 1");
        }

        String buf = fn.nextTemp("args.buf");
        fn.emit(buf + " = alloca " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", i64 " + allocCount);
        fn.emit("store i64 0, ptr " + idxAddr);

        String condLabel = fn.nextLabel("args.cond");
        String bodyLabel = fn.nextLabel("args.body");
        String doneLabel = fn.nextLabel("args.done");
        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(condLabel);
        String iVal = fn.nextTemp("i");
        String cmp = fn.nextTemp("cmp");
        fn.emit(iVal + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp slt i64 " + iVal + ", " + effCount);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLabel + ", label %" + doneLabel);

        fn.startBlock(bodyLabel);
        String argvIdx = iVal;
        if (!fullArgs) {
            argvIdx = fn.nextTemp("argv.idx");
            fn.emit(argvIdx + " = add i64 " + iVal + ", 1");
        }
        String argvElemPtr = fn.nextTemp("argv.elem.ptr");
        String cstr = fn.nextTemp("cstr");
        String len = fn.nextTemp("len");
        String dstPtr = fn.nextTemp("args.dst");
        String nextI = fn.nextTemp("i.next");
        fn.emit(argvElemPtr + " = getelementptr ptr, ptr %argv, i64 " + argvIdx);
        fn.emit(cstr + " = load ptr, ptr " + argvElemPtr);
        fn.emit(len + " = call i64 @strlen(ptr " + cstr + ")");
        String packedStr = LlvmRuntimeEmitter.packSlice(fn, cstr, len, "str");
        fn.emit(dstPtr + " = getelementptr " + LlvmTypeMapper.SLICE_LLVM_TYPE + ", ptr " + buf + ", i64 " + iVal);
        fn.emit("store " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packedStr + ", ptr " + dstPtr);
        fn.emit(nextI + " = add i64 " + iVal + ", 1");
        fn.emit("store i64 " + nextI + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLabel);

        fn.startBlock(doneLabel);
        String argsSlice = LlvmRuntimeEmitter.packSlice(fn, buf, effCount, "args.slice");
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

    private void emitScopedStatement(Statement stmt, CodegenContext ctx) {
        if (stmt instanceof BlockStatement) {
            stmt.accept(this, ctx);
        } else {
            arcGen.runInBlockScope(ctx, () -> stmt.accept(this, ctx));
        }
    }

    @Override
    public LlvmValue visitSynchronizedStatement(SynchronizedStatement stmt, CodegenContext ctx) {
        runtime.requireMonitorRuntime();
        FunctionBuilder fn = ctx.fn();
        arcGen.runInBlockScope(ctx, () -> {
            LlvmValue lockVal = arcGen.evalInTempScopeAndRetain(
                    ctx,
                    exprType(stmt.lockExpression()),
                    false,
                    () -> eval(stmt.lockExpression(), ctx)
            );
            SemanticType lockType = lockVal.semanticType();
            if (arcGen.needsArc(lockType)) {
                String keepSlot = fn.emitEntryAlloca(LlvmTypeMapper.map(lockType), "sync.keep");
                fn.emit("store " + lockVal.typed() + ", ptr " + keepSlot);
                arcGen.registerSlotCleanup(keepSlot, lockType, false, fn);
            }
            String rawPtr = extractNullablePtr(lockVal, fn);
            String monSlot = fn.emitEntryAlloca("ptr", "sync.slot");
            String monNode = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "sync.node");
            fn.emit("store ptr null, ptr " + monSlot);
            fn.emit("call void @" + LlvmRuntimeEmitter.MON_ENTER_FN + "(ptr " + rawPtr + ")");
            fn.emit("store ptr " + rawPtr + ", ptr " + monSlot);
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                    + "(ptr " + monNode + ", ptr " + monSlot + ", ptr @" + LlvmRuntimeEmitter.MON_EXIT_SLOT_FN + ")");
            emitStatementList(stmt.body().statements(), ctx);
        });
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitDeferStatement(DeferStatement stmt, CodegenContext ctx) {
        SemanticModel.DeferPlan plan = model.getDeferPlan(stmt).orElseThrow(
                () -> new IllegalStateException("Missing DeferPlan at " + stmt.pos())
        );
        runtime.requireArcRuntime();

        String id = plan.uniqueId();
        String modPrefix = model.moduleId().manglePrefix();
        String frameTypeName = "%__mar_defer_frame_" + modPrefix + id;
        String deferFnName = "__mar_defer_" + modPrefix + id;

        List<VariableSymbol> captures = plan.capturedVariables();
        List<String> frameFields = new ArrayList<>();
        int thisFieldIdx = -1;
        if (plan.capturesThis()) {
            thisFieldIdx = frameFields.size();
            frameFields.add(plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
        }
        int capStartIdx = frameFields.size();
        for (int i = 0; i < captures.size(); i++) {
            frameFields.add("ptr");
        }
        boolean hasFields = !frameFields.isEmpty();
        if (hasFields) {
            module.addTypeDefinition(frameTypeName + " = type { " + String.join(", ", frameFields) + " }");
        }

        boolean hasTry = LlvmExceptionCodegen.containsTryStatement(stmt.body());
        FunctionBuilder dfn = new FunctionBuilder(
                buildFunctionHeader("void", deferFnName, "ptr %__frame", true, false, false, hasTry)
        );
        String deferThis = null;
        if (plan.capturesThis()) {
            String tp = dfn.nextTemp("df.thisp");
            String tv = dfn.nextTemp("df.this");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            dfn.emit(tp + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + thisFieldIdx);
            dfn.emit(tv + " = load " + thisLlvm + ", ptr " + tp);
            deferThis = tv;
        }
        Map<VariableSymbol, String> deferLocals = new IdentityHashMap<>();
        CodegenContext deferCtx = new CodegenContext(
                dfn, deferLocals, PrimitiveType.VOID, deferThis,
                plan.capturedThisOwner(), plan.capturedThisIsEnumStorage()
        );
        for (int i = 0; i < captures.size(); i++) {
            VariableSymbol cap = captures.get(i);
            String fp = dfn.nextTemp("df.capp." + i);
            String ptrVal = dfn.nextTemp("df.cap." + sanitizeHint(cap.name()));
            dfn.emit(fp + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + (capStartIdx + i));
            dfn.emit(ptrVal + " = load ptr, ptr " + fp);
            if (model.isBoxedCaptureVariable(cap)) {
                deferCtx.boxedLocalPtrSlots.put(cap, ptrVal);
            } else {
                deferLocals.put(cap, ptrVal);
            }
        }

        String dfArcMark = arcGen.initFunctionEntryArcMark(dfn);
        deferCtx.hasFunctionArcMark = true;
        deferCtx.pushCleanup(new CodegenContext.ArcScopeCleanup(dfArcMark));
        boolean prevUnsafe = this.currentlyUnsafe;
        deferCtx.inUnsafe = ctx.inUnsafe;
        this.currentlyUnsafe = ctx.inUnsafe;
        try {
            if (stmt.body() instanceof BlockStatement bs) {
                emitStatementList(bs.statements(), deferCtx);
            } else {
                stmt.body().accept(this, deferCtx);
            }
            if (!dfn.isTerminated()) {
                arcGen.emitArcUnwindTo(dfArcMark, dfn);
                dfn.emitTerminator("ret void");
            }
        } finally {
            this.currentlyUnsafe = prevUnsafe;
            deferCtx.popCleanup();
        }
        module.addFunction(dfn);

        FunctionBuilder fn = ctx.fn();
        String frameOperand = "null";
        if (hasFields) {
            String framePtr = fn.emitEntryAlloca(frameTypeName, "defer.frame");
            if (plan.capturesThis()) {
                String tp = fn.nextTemp("df.init.this");
                String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
                fn.emit(tp + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 " + thisFieldIdx);
                fn.emit("store " + thisLlvm + " " + ctx.thisPtr + ", ptr " + tp);
            }
            for (int i = 0; i < captures.size(); i++) {
                VariableSymbol cap = captures.get(i);
                String fp = fn.nextTemp("df.init.cap");
                fn.emit(fp + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 " + (capStartIdx + i));
                String capPtr = model.isBoxedCaptureVariable(cap)
                        ? ctx.boxedLocalPtrSlots.get(cap)
                        : resolveVariableAddress(cap, ctx);
                fn.emit("store ptr " + capPtr + ", ptr " + fp);
            }
            frameOperand = framePtr;
        }
        String nodePtr = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "defer.node");
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                + "(ptr " + nodePtr + ", ptr " + frameOperand + ", ptr @" + deferFnName + ")");
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitSafetyBlockStatement(SafetyBlockStatement stmt, CodegenContext ctx) {
        boolean prevCtxUnsafe = ctx.inUnsafe;
        boolean prevGlobalUnsafe = this.currentlyUnsafe;
        ctx.inUnsafe = stmt.isUnsafe();
        this.currentlyUnsafe = stmt.isUnsafe();
        try {
            return visitBlockStatement(stmt.body(), ctx);
        } finally {
            ctx.inUnsafe = prevCtxUnsafe;
            this.currentlyUnsafe = prevGlobalUnsafe;
        }
    }

    @Override
    public LlvmValue visitBlockStatement(BlockStatement blockStatement, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        if (label == null) {
            arcGen.runInBlockScope(ctx, () -> emitStatementList(blockStatement.statements(), ctx));
            return LlvmValue.VOID;
        }

        String afterLabel = ctx.fn().nextLabel("block.after");
        ctx.labeledBreakTargets.put(label, new CodegenContext.JumpTarget(afterLabel, ctx.cleanupDepth()));
        try {
            arcGen.runInBlockScope(ctx, () -> emitStatementList(blockStatement.statements(), ctx));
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
        arcGen.runInTempScope(ctx, () -> eval(stmt.expression(), ctx));
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitVariableDeclarationStatement(VariableDeclarationStatement stmt, CodegenContext ctx) {
        Optional<BinaryExpression> reinterpretedBin = model.getReinterpretedBinaryStatement(stmt);
        if (reinterpretedBin.isPresent()) {
            ctx.consumePendingLabel();
            arcGen.runInTempScope(ctx, () -> eval(reinterpretedBin.get(), ctx));
            return LlvmValue.VOID;
        }
        if (ctx.isAsyncPoll()) {
            return asyncGen.emitAsyncLocalVarDecl(stmt, ctx);
        }
        ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        for (VariableDeclarator declarator : stmt.declarators()) {
            VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow(
                    () -> new IllegalStateException("Missing VariableSymbol for local '" + declarator.name().lexeme() + "'")
            );
            String llvmType = LlvmTypeMapper.map(sym.type());
            boolean isWeak = sym.modifiers().contains(TokenType.KW_WEAK);
            if (model.isBoxedCaptureVariable(sym)) {
                runtime.requireArcRuntime();
                String cellPtrSlot = fn.emitEntryAlloca("ptr", sanitizeHint(sym.name()) + ".cell");
                long cellSize = Math.max(1L, model.layout().sizeOf(sym.type()).orElse(8L));
                String cellDrop = arcGen.needsArc(sym.type())
                        ? arcGen.getSlotReleaseFnOperand(sym.type(), isWeak) : "null";
                String cellPtr = fn.nextTemp(sanitizeHint(sym.name()) + ".box");
                String cellAllocFn = arcGen.needsArc(sym.type())
                        ? LlvmRuntimeEmitter.ARC_ALLOC_FN
                        : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN;
                fn.emit(cellPtr + " = call ptr @" + cellAllocFn
                        + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
                fn.emit("store ptr " + cellPtr + ", ptr " + cellPtrSlot);
                arcGen.registerSlotCleanup(cellPtrSlot, ObjectSemanticType.INSTANCE, false, fn);
                ctx.boxedLocalPtrSlots.put(sym, cellPtrSlot);

                if (declarator.initializer() != null) {
                    storeInitializedSlot(declarator.initializer(), sym.type(), cellPtr, isPackedValueType(sym.type()), isWeak, ctx);
                }
                continue;
            }

            String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(sym.name()));
            ctx.localAddresses.put(sym, slot);
            boolean isVolatile = sym.modifiers().contains(TokenType.KW_VOLATILE);

            if (declarator.initializer() != null) {
                if (isVolatile) {
                    LlvmValue initVal = model.isZeroInitialized(declarator.initializer())
                            ? new LlvmValue(llvmType, LlvmTypeMapper.zeroValue(sym.type()), sym.type())
                            : arcGen.evalInTempScopeAndRetain(ctx, sym.type(), isWeak, () -> evalConverted(declarator.initializer(), sym.type(), ctx));
                    if (!fn.isTerminated()) {
                        emitVolatileStoreSlot(slot, sym.type(), initVal, isWeak, false, fn);
                    }
                } else {
                    storeInitializedSlot(declarator.initializer(), sym.type(), slot, isPackedValueType(sym.type()), isWeak, ctx);
                }
            } else if (arcGen.needsArc(sym.type())) {
                emitStore(llvmType, LlvmTypeMapper.zeroValue(sym.type()), slot, isPackedValueType(sym.type()), fn);
            }
            arcGen.registerSlotCleanup(slot, sym.type(), isWeak, fn);
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitIfStatement(IfStatement stmt, CodegenContext ctx) {
        ctx.consumePendingLabel();
        if (stmt.isConst()) {
            Optional<Boolean> dec = model.getConstIfDecision(stmt);
            if (dec.isPresent()) {
                if (dec.get()) {
                    emitScopedStatement(stmt.thenBranch(), ctx);
                } else if (stmt.elseBranch() != null) {
                    emitScopedStatement(stmt.elseBranch(), ctx);
                }
                return LlvmValue.VOID;
            }
        }
        FunctionBuilder fn = ctx.fn();
        LlvmValue cond = arcGen.evalInTempScope(ctx, () -> eval(stmt.condition(), ctx));
        if (fn.isTerminated()) {
            return LlvmValue.VOID;
        }

        String thenLabel = fn.nextLabel("if.then");
        String mergeLabel = fn.nextLabel("if.end");
        String elseLabel = stmt.elseBranch() != null ? fn.nextLabel("if.else") : mergeLabel;

        fn.emitTerminator("br i1 " + cond.operand() + ", label %" + thenLabel + ", label %" + elseLabel);

        fn.startBlock(thenLabel);
        emitScopedStatement(stmt.thenBranch(), ctx);
        boolean thenFallsThrough = !fn.isTerminated();
        if (thenFallsThrough) {
            fn.emitTerminator("br label %" + mergeLabel);
        }

        boolean elseFallsThrough = stmt.elseBranch() == null;
        if (stmt.elseBranch() != null) {
            fn.startBlock(elseLabel);
            emitScopedStatement(stmt.elseBranch(), ctx);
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
        LlvmValue cond = arcGen.evalInTempScope(ctx, () -> eval(stmt.condition(), ctx));
        if (!fn.isTerminated()) {
            fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + falseLabel);
        }

        withLoopTargets(ctx, label, afterLabel, condLabel, () -> {
            fn.startBlock(bodyLabel);
            emitScopedStatement(stmt.body(), ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        });

        if (stmt.elseBody() != null) {
            fn.startBlock(falseLabel);
            emitScopedStatement(stmt.elseBody(), ctx);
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
            emitScopedStatement(stmt.body(), ctx);
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }
        });

        fn.startBlock(condLabel);
        LlvmValue cond = arcGen.evalInTempScope(ctx, () -> eval(stmt.condition(), ctx));
        if (!fn.isTerminated()) {
            fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);
        }

        fn.startBlock(afterLabel);
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitForStatement(ForStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        arcGen.runInBlockScope(ctx, () -> {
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
                LlvmValue cond = arcGen.evalInTempScope(ctx, () -> eval(stmt.condition(), ctx));
                if (!fn.isTerminated()) {
                    fn.emitTerminator("br i1 " + cond.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);
                }
            } else {
                fn.emitTerminator("br label %" + bodyLabel);
            }

            withLoopTargets(ctx, label, afterLabel, updateLabel, () -> {
                fn.startBlock(bodyLabel);
                emitScopedStatement(stmt.body(), ctx);
                if (!fn.isTerminated()) {
                    fn.emitTerminator("br label %" + updateLabel);
                }
            });

            fn.startBlock(updateLabel);
            for (Expression update : stmt.updates()) {
                if (fn.isTerminated()) break;
                arcGen.runInTempScope(ctx, () -> eval(update, ctx));
            }
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + condLabel);
            }

            fn.startBlock(afterLabel);
        });
        return LlvmValue.VOID;
    }

    private String allocForEachHiddenSlot(String llvmType, SemanticType arcTypeOrNull, String hint, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        if (ctx.isAsyncPoll()) {
            LlvmAsyncCodegen.AsyncStateContext st = ctx.asyncState;
            int idx = (arcTypeOrNull != null && arcGen.needsArc(arcTypeOrNull))
                    ? st.addArcField(arcTypeOrNull, false, false)
                    : st.addField(llvmType);
            String fp = fn.nextTemp("sm." + hint);
            fn.emitEntryArcInit(fp + " = getelementptr " + st.smStructName + ", ptr %sm, i32 0, i32 " + idx);
            return fp;
        }
        String slot = fn.emitEntryAlloca(llvmType, hint);
        if (arcTypeOrNull != null && arcGen.needsArc(arcTypeOrNull)) {
            emitStore(llvmType, LlvmTypeMapper.zeroValue(arcTypeOrNull), slot, isPackedValueType(arcTypeOrNull), fn);
            arcGen.registerSlotCleanup(slot, arcTypeOrNull, false, fn);
        }
        return slot;
    }

    private void releaseAndZeroForEachAsyncSlot(String slot, SemanticType arcType, CodegenContext ctx) {
        if (!ctx.isAsyncPoll() || slot == null || arcType == null || !arcGen.needsArc(arcType)) {
            return;
        }
        FunctionBuilder fn = ctx.fn();
        if (fn.isTerminated()) {
            return;
        }
        boolean packed = isPackedValueType(arcType);
        LlvmValue oldVal = loadSlot(slot, arcType, "fe.fin.old", packed, fn);
        emitStore(LlvmTypeMapper.map(arcType), LlvmTypeMapper.zeroValue(arcType), slot, packed, fn);
        arcGen.emitReleaseValue(oldVal.operand(), arcType, false, fn);
    }

    private void prepareForEachUserVarSlot(VariableSymbol sym, CodegenContext ctx) {
        if (sym == null || ctx.isAsyncPoll()) {
            return;
        }
        FunctionBuilder fn = ctx.fn();
        boolean isWeak = sym.modifiers().contains(TokenType.KW_WEAK);
        if (model.isBoxedCaptureVariable(sym)) {
            runtime.requireArcRuntime();
            String cellPtrSlot = fn.emitEntryAlloca("ptr", sanitizeHint(sym.name()) + ".cell");
            fn.emit("store ptr null, ptr " + cellPtrSlot);
            arcGen.registerSlotCleanup(cellPtrSlot, ObjectSemanticType.INSTANCE, false, fn);
            ctx.boxedLocalPtrSlots.put(sym, cellPtrSlot);
            return;
        }
        String llvmType = LlvmTypeMapper.map(sym.type());
        String slot = fn.emitEntryAlloca(llvmType, sanitizeHint(sym.name()));
        ctx.localAddresses.put(sym, slot);
        if (arcGen.needsArc(sym.type())) {
            emitStore(llvmType, LlvmTypeMapper.zeroValue(sym.type()), slot, isPackedValueType(sym.type()), fn);
            arcGen.registerSlotCleanup(slot, sym.type(), isWeak, fn);
        }
    }

    /**
     * Stores {@code retainedOrPodVal} (which MUST already own +1 ref if {@code sym.type()} needs ARC)
     * into {@code sym}'s local slot or fresh boxed capture cell, releasing any previous iteration's value.
     */
    private void bindForEachUserVarOwned(VariableSymbol sym, LlvmValue retainedOrPodVal, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        if (fn.isTerminated()) {
            return;
        }
        String llvmType = LlvmTypeMapper.map(sym.type());
        boolean isWeak = sym.modifiers().contains(TokenType.KW_WEAK);
        boolean packed = isPackedValueType(sym.type());

        if (model.isBoxedCaptureVariable(sym)) {
            runtime.requireArcRuntime();
            String cellPtrSlot = ctx.boxedLocalPtrSlots.get(sym);
            long cellSize = Math.max(1L, model.layout().sizeOf(sym.type()).orElse(8L));
            String cellDrop = arcGen.needsArc(sym.type())
                    ? arcGen.getSlotReleaseFnOperand(sym.type(), isWeak) : "null";
            String cellPtr = fn.nextTemp(sanitizeHint(sym.name()) + ".box");
            String cellAllocFn = arcGen.needsArc(sym.type())
                    ? LlvmRuntimeEmitter.ARC_ALLOC_FN
                    : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN;
            fn.emit(cellPtr + " = call ptr @" + cellAllocFn + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
            emitStore(llvmType, retainedOrPodVal.operand(), cellPtr, packed, fn);
            String oldCell = fn.nextTemp("fe.old.cell");
            fn.emit(oldCell + " = load ptr, ptr " + cellPtrSlot);
            fn.emit("store ptr " + cellPtr + ", ptr " + cellPtrSlot);
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + oldCell + ")");
            return;
        }

        String slot = ctx.localAddresses.get(sym);
        if (arcGen.needsArc(sym.type())) {
            LlvmValue oldVal = loadSlot(slot, sym.type(), "fe.old", packed, fn);
            emitStore(llvmType, retainedOrPodVal.operand(), slot, packed, fn);
            arcGen.emitReleaseValue(oldVal.operand(), sym.type(), isWeak, fn);
        } else {
            emitStore(llvmType, retainedOrPodVal.operand(), slot, packed, fn);
        }
    }

    private void emitForEachNullGuard(LlvmValue refVal, String message, FunctionBuilder fn) {
        SemanticType st = QualifiedSemanticType.unwrap(refVal.semanticType());
        if (!(st instanceof CompositeSemanticType comp) || (!comp.isClass() && !comp.isInterface())) {
            return;
        }
        String isNull = emitIsNull(refVal, fn);
        String trapLbl = fn.nextLabel("fe.null");
        String okLbl = fn.nextLabel("fe.nonnull");
        fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);
        fn.startBlock(trapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, message, fn);
        fn.startBlock(okLbl);
    }

    private LlvmValue emitForEachIteratorMethodCall(
            CompositeSemanticType iterType,
            String iterSlot,
            FunctionSymbol method,
            FunctionBuilder fn
    ) {
        if (iterType.isInterface()) {
            LlvmValue ifaceVal = loadSlot(iterSlot, iterType, "fe.it", false, fn);
            return emitInterfaceMethodCall(iterType, method, ifaceVal, List.of(), null, fn);
        }
        if (iterType.isClass()) {
            String objPtr = fn.nextTemp("fe.it");
            fn.emit(objPtr + " = load ptr, ptr " + iterSlot);
            return emitClassMethodCall(iterType, method, objPtr, List.of(), null, fn);
        }
        return emitValueMethodCall(iterType, method, iterSlot, List.of(), null, fn);
    }

    @Override
    public LlvmValue visitForEachStatement(ForEachStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        SemanticModel.ForEachPlan plan = model.getForEachPlan(stmt).orElseThrow(
                () -> new IllegalStateException("Missing ForEachPlan for simplified 'for' loop at " + stmt.pos())
        );
        FunctionBuilder fn = ctx.fn();

        arcGen.runInBlockScope(ctx, () -> {
            VariableSymbol idxSym = plan.indexSymbol();
            VariableSymbol elemSym = plan.elementSymbol();
            boolean elemWeak = elemSym.modifiers().contains(TokenType.KW_WEAK);
            prepareForEachUserVarSlot(idxSym, ctx);
            prepareForEachUserVarSlot(elemSym, ctx);

            String condLabel = fn.nextLabel("fe.cond");
            String bodyLabel = fn.nextLabel("fe.body");
            String updateLabel = fn.nextLabel("fe.update");
            String afterLabel = fn.nextLabel("fe.after");

            String hiddenArcSlot = null;
            SemanticType hiddenArcType = null;

            switch (plan.kind()) {
                case SLICE, SLICE_VIEW, FIXED_ARRAY, RECT_ARRAY -> {
                    String basePtrSlot = allocForEachHiddenSlot("ptr", null, "fe.base", ctx);
                    String lenSlot = allocForEachHiddenSlot("i64", null, "fe.len", ctx);
                    String idxSlot = allocForEachHiddenSlot("i64", null, "fe.idx", ctx);

                    if (plan.kind() == SemanticModel.ForEachKind.FIXED_ARRAY) {
                        FixedArraySemanticType fa = (FixedArraySemanticType) plan.iterableType();
                        String basePtr;
                        if (plan.autoDereferenced()) {
                            SemanticType rawExprTy = exprType(stmt.iterable());
                            if (arcGen.needsArc(rawExprTy)) {
                                hiddenArcType = rawExprTy;
                                hiddenArcSlot = allocForEachHiddenSlot(LlvmTypeMapper.map(rawExprTy), rawExprTy, "fe.keep", ctx);
                                LlvmValue refVal = arcGen.evalInTempScopeAndRetain(ctx, rawExprTy, false, () -> eval(stmt.iterable(), ctx));
                                if (fn.isTerminated()) return;
                                emitStore(LlvmTypeMapper.map(rawExprTy), refVal.operand(), hiddenArcSlot, isPackedValueType(rawExprTy), fn);
                                basePtr = refVal.operand();
                            } else {
                                LlvmValue ptrVal = arcGen.evalInTempScope(ctx, () -> eval(stmt.iterable(), ctx));
                                if (fn.isTerminated()) return;
                                basePtr = ptrVal.operand();
                            }
                        } else if (isAddressableForCodegen(stmt.iterable())) {
                            basePtr = emitLValueAddress(stmt.iterable(), ctx);
                            if (fn.isTerminated()) return;
                        } else {
                            hiddenArcType = fa;
                            hiddenArcSlot = allocForEachHiddenSlot(LlvmTypeMapper.map(fa), fa, "fe.arr", ctx);
                            LlvmValue arrVal = arcGen.evalInTempScopeAndRetain(ctx, fa, false, () -> eval(stmt.iterable(), ctx));
                            if (fn.isTerminated()) return;
                            emitStore(LlvmTypeMapper.map(fa), arrVal.operand(), hiddenArcSlot, isPackedValueType(fa), fn);
                            basePtr = hiddenArcSlot;
                        }
                        fn.emit("store ptr " + basePtr + ", ptr " + basePtrSlot);
                        fn.emit("store i64 " + fa.length() + ", ptr " + lenSlot);
                    } else {
                        SemanticType seqType = plan.iterableType();
                        String seqLlvm = LlvmTypeMapper.map(seqType);
                        hiddenArcType = seqType;
                        hiddenArcSlot = allocForEachHiddenSlot(seqLlvm, seqType, "fe.seq", ctx);
                        LlvmValue seqVal = arcGen.evalInTempScopeAndRetain(ctx, seqType, false, () -> {
                            LlvmValue raw = eval(stmt.iterable(), ctx);
                            if (plan.autoDereferenced()) {
                                return loadSlot(raw.operand(), seqType, "fe.deref", fn);
                            }
                            return raw;
                        });
                        if (fn.isTerminated()) return;
                        emitStore(seqLlvm, seqVal.operand(), hiddenArcSlot, false, fn);
                        String bPtr = fn.nextTemp("fe.bp");
                        fn.emit(bPtr + " = extractvalue " + seqLlvm + " " + seqVal.operand() + ", 0");
                        String bLen;
                        if (plan.kind() == SemanticModel.ForEachKind.RECT_ARRAY) {
                            bLen = builtInGen.extractLengthOperand(seqVal, fn);
                        } else {
                            bLen = fn.nextTemp("fe.ln");
                            fn.emit(bLen + " = extractvalue " + seqLlvm + " " + seqVal.operand() + ", 1");
                        }
                        fn.emit("store ptr " + bPtr + ", ptr " + basePtrSlot);
                        fn.emit("store i64 " + bLen + ", ptr " + lenSlot);
                    }

                    fn.emit("store i64 0, ptr " + idxSlot);
                    fn.emitTerminator("br label %" + condLabel);

                    fn.startBlock(condLabel);
                    String curIdx = fn.nextTemp("fe.i");
                    String curLen = fn.nextTemp("fe.n");
                    String cmp = fn.nextTemp("fe.cmp");
                    fn.emit(curIdx + " = load i64, ptr " + idxSlot);
                    fn.emit(curLen + " = load i64, ptr " + lenSlot);
                    fn.emit(cmp + " = icmp ult i64 " + curIdx + ", " + curLen);
                    fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLabel + ", label %" + afterLabel);

                    withLoopTargets(ctx, label, afterLabel, updateLabel, () -> {
                        fn.startBlock(bodyLabel);
                        String iterIdx = fn.nextTemp("fe.bi");
                        String baseP = fn.nextTemp("fe.bbp");
                        String elemPtr = fn.nextTemp("fe.ep");
                        fn.emit(iterIdx + " = load i64, ptr " + idxSlot);
                        fn.emit(baseP + " = load ptr, ptr " + basePtrSlot);
                        String srcElemLlvm = LlvmTypeMapper.map(plan.sourceElementType());
                        fn.emit(elemPtr + " = getelementptr " + srcElemLlvm + ", ptr " + baseP + ", i64 " + iterIdx);

                        boolean srcPacked = isPackedValueType(plan.sourceElementType());
                        boolean srcWeak = QualifiedSemanticType.isWeak(plan.sourceElementType());
                        LlvmValue ownedElem = arcGen.evalInTempScopeAndRetain(ctx, elemSym.type(), elemWeak, () -> {
                            LlvmValue loaded = arcGen.emitLoadSlot(elemPtr, plan.sourceElementType(), "fe.el", srcPacked, srcWeak, true, fn);
                            return opGen.convertValue(loaded, elemSym.type(), fn);
                        });
                        if (!fn.isTerminated()) {
                            bindForEachUserVarOwned(elemSym, ownedElem, ctx);
                            if (idxSym != null) {
                                LlvmValue idxConv = opGen.convertValue(new LlvmValue("i64", iterIdx, PrimitiveType.ULONG), idxSym.type(), fn);
                                bindForEachUserVarOwned(idxSym, idxConv, ctx);
                            }
                            emitScopedStatement(stmt.body(), ctx);
                            if (!fn.isTerminated()) {
                                fn.emitTerminator("br label %" + updateLabel);
                            }
                        }
                    });

                    fn.startBlock(updateLabel);
                    String uIdx = fn.nextTemp("fe.ui");
                    String nIdx = fn.nextTemp("fe.ni");
                    fn.emit(uIdx + " = load i64, ptr " + idxSlot);
                    fn.emit(nIdx + " = add i64 " + uIdx + ", 1");
                    fn.emit("store i64 " + nIdx + ", ptr " + idxSlot);
                    fn.emitTerminator("br label %" + condLabel);
                }
                case STRING_UTF8 -> {
                    runtime.requireStrUtf8Next();
                    String basePtrSlot = allocForEachHiddenSlot("ptr", null, "fe.sbuf", ctx);
                    String lenSlot = allocForEachHiddenSlot("i64", null, "fe.slen", ctx);
                    String bytePosSlot = allocForEachHiddenSlot("i64", null, "fe.bpos", ctx);
                    String charIdxSlot = idxSym != null ? allocForEachHiddenSlot("i64", null, "fe.cidx", ctx) : null;

                    hiddenArcType = StringSemanticType.INSTANCE;
                    hiddenArcSlot = allocForEachHiddenSlot(LlvmTypeMapper.SLICE_LLVM_TYPE, StringSemanticType.INSTANCE, "fe.str", ctx);
                    LlvmValue strVal = arcGen.evalInTempScopeAndRetain(ctx, StringSemanticType.INSTANCE, false, () -> {
                        LlvmValue raw = eval(stmt.iterable(), ctx);
                        if (plan.autoDereferenced()) {
                            return loadSlot(raw.operand(), StringSemanticType.INSTANCE, "fe.sderef", fn);
                        }
                        return raw;
                    });
                    if (fn.isTerminated()) return;
                    emitStore(LlvmTypeMapper.SLICE_LLVM_TYPE, strVal.operand(), hiddenArcSlot, false, fn);
                    String sPtr = fn.nextTemp("fe.sp");
                    String sLen = fn.nextTemp("fe.sl");
                    fn.emit(sPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strVal.operand() + ", 0");
                    fn.emit(sLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + strVal.operand() + ", 1");
                    fn.emit("store ptr " + sPtr + ", ptr " + basePtrSlot);
                    fn.emit("store i64 " + sLen + ", ptr " + lenSlot);
                    fn.emit("store i64 0, ptr " + bytePosSlot);
                    if (charIdxSlot != null) {
                        fn.emit("store i64 0, ptr " + charIdxSlot);
                    }
                    fn.emitTerminator("br label %" + condLabel);

                    fn.startBlock(condLabel);
                    String curPos = fn.nextTemp("fe.bp");
                    String curLen = fn.nextTemp("fe.bl");
                    String cmp = fn.nextTemp("fe.bcmp");
                    fn.emit(curPos + " = load i64, ptr " + bytePosSlot);
                    fn.emit(curLen + " = load i64, ptr " + lenSlot);
                    fn.emit(cmp + " = icmp ult i64 " + curPos + ", " + curLen);
                    fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLabel + ", label %" + afterLabel);

                    withLoopTargets(ctx, label, afterLabel, updateLabel, () -> {
                        fn.startBlock(bodyLabel);
                        String bufP = fn.nextTemp("fe.sb");
                        String bLen = fn.nextTemp("fe.sn");
                        String bPos = fn.nextTemp("fe.so");
                        String dec = fn.nextTemp("fe.dec");
                        String cp = fn.nextTemp("fe.cp");
                        String nextPos = fn.nextTemp("fe.np");
                        fn.emit(bufP + " = load ptr, ptr " + basePtrSlot);
                        fn.emit(bLen + " = load i64, ptr " + lenSlot);
                        fn.emit(bPos + " = load i64, ptr " + bytePosSlot);
                        fn.emit(dec + " = call { i32, i64 } @" + LlvmRuntimeEmitter.STR_UTF8_NEXT_FN
                                + "(ptr " + bufP + ", i64 " + bLen + ", i64 " + bPos + ")");
                        fn.emit(cp + " = extractvalue { i32, i64 } " + dec + ", 0");
                        fn.emit(nextPos + " = extractvalue { i32, i64 } " + dec + ", 1");
                        fn.emit("store i64 " + nextPos + ", ptr " + bytePosSlot);

                        LlvmValue charVal = opGen.convertValue(new LlvmValue("i32", cp, PrimitiveType.CHAR), elemSym.type(), fn);
                        bindForEachUserVarOwned(elemSym, charVal, ctx);
                        if (idxSym != null) {
                            String cIdx = fn.nextTemp("fe.ci");
                            fn.emit(cIdx + " = load i64, ptr " + charIdxSlot);
                            LlvmValue idxConv = opGen.convertValue(new LlvmValue("i64", cIdx, PrimitiveType.ULONG), idxSym.type(), fn);
                            bindForEachUserVarOwned(idxSym, idxConv, ctx);
                        }
                        emitScopedStatement(stmt.body(), ctx);
                        if (!fn.isTerminated()) {
                            fn.emitTerminator("br label %" + updateLabel);
                        }
                    });

                    fn.startBlock(updateLabel);
                    if (charIdxSlot != null) {
                        String uc = fn.nextTemp("fe.uc");
                        String nc = fn.nextTemp("fe.nc");
                        fn.emit(uc + " = load i64, ptr " + charIdxSlot);
                        fn.emit(nc + " = add i64 " + uc + ", 1");
                        fn.emit("store i64 " + nc + ", ptr " + charIdxSlot);
                    }
                    fn.emitTerminator("br label %" + condLabel);
                }
                case ITERABLE -> {
                    CompositeSemanticType iterOwner = (CompositeSemanticType) plan.iterableType();
                    CompositeSemanticType iterType = plan.iteratorType();
                    String iterLlvm = LlvmTypeMapper.map(iterType);
                    hiddenArcType = iterType;
                    hiddenArcSlot = allocForEachHiddenSlot(iterLlvm, iterType, "fe.iter", ctx);
                    String idxSlot = idxSym != null ? allocForEachHiddenSlot("i64", null, "fe.iidx", ctx) : null;

                    LlvmValue iterVal = arcGen.evalInTempScopeAndRetain(ctx, iterType, false, () -> {
                        PropertyReceiver recv = evalProtocolReceiver(stmt.iterable(), iterOwner, plan.autoDereferenced(), ctx);
                        if (iterOwner.isInterface()) {
                            emitForEachNullGuard(recv.ifaceVal(), "Cannot iterate over null reference", fn);
                        } else if (iterOwner.isClass()) {
                            emitForEachNullGuard(new LlvmValue("ptr", recv.ptrVal(), iterOwner), "Cannot iterate over null reference", fn);
                        }
                        if (fn.isTerminated()) {
                            return new LlvmValue(iterLlvm, LlvmTypeMapper.zeroValue(iterType), iterType);
                        }
                        return emitProtocolCall(recv, plan.iteratorMethod(), List.of(), fn);
                    });
                    if (fn.isTerminated()) return;

                    emitForEachNullGuard(iterVal, "Iterator returned by iterator() cannot be null", fn);
                    if (fn.isTerminated()) return;

                    emitStore(iterLlvm, iterVal.operand(), hiddenArcSlot, isPackedValueType(iterType), fn);
                    if (idxSlot != null) {
                        fn.emit("store i64 0, ptr " + idxSlot);
                    }
                    fn.emitTerminator("br label %" + condLabel);

                    final String iterSlotFinal = hiddenArcSlot;
                    fn.startBlock(condLabel);
                    LlvmValue hasNextVal = arcGen.evalInTempScope(ctx, () ->
                            emitForEachIteratorMethodCall(iterType, iterSlotFinal, plan.hasNextMethod(), fn));
                    if (!fn.isTerminated()) {
                        fn.emitTerminator("br i1 " + hasNextVal.operand() + ", label %" + bodyLabel + ", label %" + afterLabel);
                    }

                    withLoopTargets(ctx, label, afterLabel, updateLabel, () -> {
                        fn.startBlock(bodyLabel);
                        LlvmValue ownedElem = arcGen.evalInTempScopeAndRetain(ctx, elemSym.type(), elemWeak, () -> {
                            LlvmValue nextVal = emitForEachIteratorMethodCall(iterType, iterSlotFinal, plan.nextMethod(), fn);
                            return opGen.convertValue(nextVal, elemSym.type(), fn);
                        });
                        if (!fn.isTerminated()) {
                            bindForEachUserVarOwned(elemSym, ownedElem, ctx);
                            if (idxSym != null) {
                                String curI = fn.nextTemp("fe.ici");
                                fn.emit(curI + " = load i64, ptr " + idxSlot);
                                LlvmValue idxConv = opGen.convertValue(new LlvmValue("i64", curI, PrimitiveType.ULONG), idxSym.type(), fn);
                                bindForEachUserVarOwned(idxSym, idxConv, ctx);
                            }
                            emitScopedStatement(stmt.body(), ctx);
                            if (!fn.isTerminated()) {
                                fn.emitTerminator("br label %" + updateLabel);
                            }
                        }
                    });

                    fn.startBlock(updateLabel);
                    if (idxSlot != null) {
                        String ui = fn.nextTemp("fe.iui");
                        String ni = fn.nextTemp("fe.ini");
                        fn.emit(ui + " = load i64, ptr " + idxSlot);
                        fn.emit(ni + " = add i64 " + ui + ", 1");
                        fn.emit("store i64 " + ni + ", ptr " + idxSlot);
                    }
                    fn.emitTerminator("br label %" + condLabel);
                }
            }

            fn.startBlock(afterLabel);
            releaseAndZeroForEachAsyncSlot(hiddenArcSlot, hiddenArcType, ctx);
        });
        return LlvmValue.VOID;
    }

    private record StringSwitchEntry(String value, byte[] utf8, String targetLabel) {
    }

    @Override
    public LlvmValue visitSwitchStatement(SwitchStatement stmt, CodegenContext ctx) {
        String label = ctx.consumePendingLabel();
        FunctionBuilder fn = ctx.fn();

        List<SwitchCase> cases = stmt.cases();
        String afterLabel = fn.nextLabel("switch.after");

        List<String> caseLabels = new ArrayList<>(cases.size());
        List<String> caseEntryLabels = new ArrayList<>(cases.size());
        String defaultLabel = afterLabel;
        for (SwitchCase aCase : cases) {
            String caseLbl = fn.nextLabel(aCase.isDefault() ? "switch.default" : "switch.case");
            caseLabels.add(caseLbl);
            caseEntryLabels.add(fn.nextLabel("switch.enter"));
            if (aCase.isDefault()) {
                defaultLabel = caseLbl;
            }
        }
        String defaultEntryLabel = fn.nextLabel("switch.def.enter");

        // Pre-allocate pattern binding slots in the enclosing scope (before switchMark)
        // so bound variables stay alive across switchMark unwind into the case body!
        String[] patternSlots = new String[cases.size()];
        for (int i = 0; i < cases.size(); i++) {
            Optional<SemanticModel.SwitchTypePatternPlan> planOpt = model.getSwitchTypePatternPlan(cases.get(i));
            if (planOpt.isPresent() && planOpt.get().bindingSymbol() != null) {
                patternSlots[i] = arcGen.getOrCreatePatternBindingSlot(planOpt.get().bindingSymbol(), ctx);
            }
        }

        String switchMark = arcGen.emitArcMark(fn);
        ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(switchMark));
        try {
            LlvmValue condVal = arcGen.evalInTempScopeAndRetain(ctx, exprType(stmt.condition()), false, () -> eval(stmt.condition(), ctx));
            if (arcGen.needsArc(condVal.semanticType())) {
                String condSlot = fn.emitEntryAlloca(condVal.llvmType(), "switch.cond");
                fn.emit("store " + condVal.typed() + ", ptr " + condSlot);
                arcGen.registerSlotCleanup(condSlot, condVal.semanticType(), false, fn);
            }

            boolean dispatched = tryEmitNativeIntSwitch(condVal, cases, caseEntryLabels, defaultEntryLabel, fn)
                    || tryEmitStringTrieSwitch(condVal, cases, caseEntryLabels, defaultEntryLabel, fn);

            if (!dispatched) {
                for (int i = 0; i < cases.size(); i++) {
                    SwitchCase switchCase = cases.get(i);
                    if (switchCase.isDefault()) {
                        continue;
                    }
                    Optional<SemanticModel.SwitchTypePatternPlan> patternPlanOpt = model.getSwitchTypePatternPlan(switchCase);
                    if (patternPlanOpt.isPresent()) {
                        SemanticModel.SwitchTypePatternPlan plan = patternPlanOpt.get();
                        boolean bindWeak = plan.bindingSymbol() != null
                                && plan.bindingSymbol().modifiers().contains(TokenType.KW_WEAK);
                        String slot = patternSlots[i];
                        LlvmValue matched = emitTypeCheckOnValue(
                                condVal, plan.targetType(), plan.checkKind(), slot, bindWeak, fn
                        );
                        String nextCheck = fn.nextLabel("switch.next");
                        if (switchCase.hasGuard()) {
                            String guardLbl = fn.nextLabel("switch.guard");
                            fn.emitTerminator("br i1 " + matched.operand() + ", label %" + guardLbl + ", label %" + nextCheck);
                            fn.startBlock(guardLbl);
                            LlvmValue guardVal = arcGen.evalInTempScope(ctx, () ->
                                    opGen.convertValue(eval(switchCase.guard(), ctx), PrimitiveType.BOOLEAN, fn)
                            );
                            fn.emitTerminator("br i1 " + guardVal.operand() + ", label %" + caseEntryLabels.get(i) + ", label %" + nextCheck);
                        } else {
                            fn.emitTerminator("br i1 " + matched.operand() + ", label %" + caseEntryLabels.get(i) + ", label %" + nextCheck);
                        }
                        fn.startBlock(nextCheck);
                        continue;
                    }

                    for (Expression caseExpr : switchCase.expressions()) {
                        LlvmValue eq = arcGen.evalInTempScope(ctx, () -> {
                            LlvmValue caseVal = eval(caseExpr, ctx);
                            return opGen.emitEqualityComparison(condVal, caseVal, false, fn);
                        });
                        String nextCheck = fn.nextLabel("switch.next");
                        if (switchCase.hasGuard()) {
                            String guardLbl = fn.nextLabel("switch.guard");
                            fn.emitTerminator("br i1 " + eq.operand() + ", label %" + guardLbl + ", label %" + nextCheck);
                            fn.startBlock(guardLbl);
                            LlvmValue guardVal = arcGen.evalInTempScope(ctx, () ->
                                    opGen.convertValue(eval(switchCase.guard(), ctx), PrimitiveType.BOOLEAN, fn)
                            );
                            fn.emitTerminator("br i1 " + guardVal.operand() + ", label %" + caseEntryLabels.get(i) + ", label %" + nextCheck);
                        } else {
                            fn.emitTerminator("br i1 " + eq.operand() + ", label %" + caseEntryLabels.get(i) + ", label %" + nextCheck);
                        }
                        fn.startBlock(nextCheck);
                    }
                }
                fn.emitTerminator("br label %" + defaultEntryLabel);
            }
        } finally {
            ctx.popCleanup();
        }

        for (int i = 0; i < cases.size(); i++) {
            if (cases.get(i).isDefault()) continue;
            fn.startBlock(caseEntryLabels.get(i));
            arcGen.emitArcUnwindTo(switchMark, fn);
            fn.emitTerminator("br label %" + caseLabels.get(i));
        }
        fn.startBlock(defaultEntryLabel);
        arcGen.emitArcUnwindTo(switchMark, fn);
        fn.emitTerminator("br label %" + defaultLabel);

        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(afterLabel, ctx.cleanupDepth());
        ctx.breakTargets.push(breakTarget);
        if (label != null) {
            ctx.labeledBreakTargets.put(label, breakTarget);
        }

        try {
            for (int i = 0; i < cases.size(); i++) {
                SwitchCase switchCase = cases.get(i);
                fn.startBlock(caseLabels.get(i));
                arcGen.runInBlockScope(ctx, () -> emitStatementList(switchCase.statements(), ctx));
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

    /**
     * Fast Path 1: emits a native LLVM {@code switch iN} instruction (jump table / binary search
     * even at {@code -O0}) when switching on an integer, {@code char}, or {@code enum} with all
     * constant unguarded case labels. Preserves first-match-wins semantics by deduplicating labels.
     */
    private boolean tryEmitNativeIntSwitch(
            LlvmValue condVal,
            List<SwitchCase> cases,
            List<String> caseEntryLabels,
            String defaultEntryLabel,
            FunctionBuilder fn
    ) {
        SemanticType condType = QualifiedSemanticType.unwrap(condVal.semanticType());
        PrimitiveType backingPrim;
        boolean isEnum = false;
        if (condType instanceof PrimitiveType pt && (pt.isInteger() || pt.isChar())) {
            backingPrim = pt;
        } else if (condType instanceof CompositeSemanticType comp && comp.isEnum()) {
            backingPrim = comp.enumBackingType();
            isEnum = true;
        } else {
            return false;
        }

        List<Map.Entry<BigInteger, String>> arms = new ArrayList<>();
        Set<BigInteger> seenValues = new HashSet<>();
        for (int i = 0; i < cases.size(); i++) {
            SwitchCase sc = cases.get(i);
            if (sc.isDefault()) {
                continue;
            }
            if (sc.hasGuard() || model.getSwitchTypePatternPlan(sc).isPresent()) {
                return false;
            }
            String target = caseEntryLabels.get(i);
            for (Expression caseExpr : sc.expressions()) {
                BigInteger constVal = extractConstantSwitchInt(caseExpr, backingPrim, isEnum);
                if (constVal == null) {
                    return false;
                }
                if (seenValues.add(constVal)) {
                    arms.add(Map.entry(constVal, target));
                }
            }
        }

        String llvmTy = LlvmTypeMapper.map(backingPrim);
        StringBuilder sb = new StringBuilder();
        sb.append("switch ").append(llvmTy).append(' ').append(condVal.operand())
                .append(", label %").append(defaultEntryLabel).append(" [\n");
        for (Map.Entry<BigInteger, String> arm : arms) {
            sb.append("    ").append(llvmTy).append(' ').append(arm.getKey().toString())
                    .append(", label %").append(arm.getValue()).append('\n');
        }
        sb.append("  ]");
        fn.emitTerminator(sb.toString());
        return true;
    }

    private BigInteger extractConstantSwitchInt(Expression expr, PrimitiveType backingPrim, boolean isEnum) {
        if (isEnum) {
            Optional<CompositeSemanticType.EnumVariantInfo> ev = model.getResolvedEnumVariant(expr);
            return ev.map(CompositeSemanticType.EnumVariantInfo::value).orElse(null);
        }
        Optional<ConstExpressionEvaluator.ConstValue> folded =
                ConstExpressionEvaluator.tryEvaluateForTargetType(expr, backingPrim, model);
        if (folded.isEmpty()) {
            return null;
        }
        return switch (folded.get()) {
            case ConstExpressionEvaluator.IntVal iv -> iv.value();
            case ConstExpressionEvaluator.CharVal cv -> BigInteger.valueOf(cv.codePoint());
            default -> null;
        };
    }

    /**
     * Fast Path 2: emits an {@code O(1)} length-table + discriminating-byte trie dispatch
     * ({@code switch i64 %len} -> {@code switch i8 %byte} -> single fixed-width load or {@code @memcmp})
     * for {@code switch (string)} statements with at least 3 distinct constant string labels.
     */
    private boolean tryEmitStringTrieSwitch(
            LlvmValue condVal,
            List<SwitchCase> cases,
            List<String> caseEntryLabels,
            String defaultEntryLabel,
            FunctionBuilder fn
    ) {
        if (QualifiedSemanticType.unwrap(condVal.semanticType()) != StringSemanticType.INSTANCE) {
            return false;
        }

        Map<String, String> uniqueTargets = new LinkedHashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            SwitchCase sc = cases.get(i);
            if (sc.isDefault()) {
                continue;
            }
            if (sc.hasGuard() || model.getSwitchTypePatternPlan(sc).isPresent()) {
                return false;
            }
            String target = caseEntryLabels.get(i);
            for (Expression caseExpr : sc.expressions()) {
                Optional<ConstExpressionEvaluator.ConstValue> folded = ConstExpressionEvaluator.tryEvaluate(caseExpr, model);
                if (folded.isEmpty() || !(folded.get() instanceof ConstExpressionEvaluator.StringVal(String sVal))) {
                    return false;
                }
                uniqueTargets.putIfAbsent(sVal, target);
            }
        }

        if (uniqueTargets.size() < 3) {
            return false;
        }

        Map<Integer, List<StringSwitchEntry>> byLength = new TreeMap<>();
        for (Map.Entry<String, String> e : uniqueTargets.entrySet()) {
            byte[] utf8 = e.getKey().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byLength.computeIfAbsent(utf8.length, _ -> new ArrayList<>())
                    .add(new StringSwitchEntry(e.getKey(), utf8, e.getValue()));
        }

        String condPtr = fn.nextTemp("sws.ptr");
        String condLen = fn.nextTemp("sws.len");
        fn.emit(condPtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + condVal.operand() + ", 0");
        fn.emit(condLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + condVal.operand() + ", 1");

        Map<Integer, String> lenLabels = new LinkedHashMap<>();
        StringBuilder lenSwitch = new StringBuilder();
        lenSwitch.append("switch i64 ").append(condLen)
                .append(", label %").append(defaultEntryLabel).append(" [\n");
        for (var entry : byLength.entrySet()) {
            int len = entry.getKey();
            if (len == 0) {
                lenSwitch.append("    i64 0, label %").append(entry.getValue().getFirst().targetLabel()).append('\n');
            } else {
                String lbl = fn.nextLabel("sws.len" + len);
                lenLabels.put(len, lbl);
                lenSwitch.append("    i64 ").append(len).append(", label %").append(lbl).append('\n');
            }
        }
        lenSwitch.append("  ]");
        fn.emitTerminator(lenSwitch.toString());

        for (var entry : lenLabels.entrySet()) {
            int len = entry.getKey();
            fn.startBlock(entry.getValue());
            emitStringTrieBucket(condPtr, len, byLength.get(len), new BitSet(len), defaultEntryLabel, fn);
        }
        return true;
    }

    private void emitStringTrieBucket(
            String condPtr,
            int len,
            List<StringSwitchEntry> entries,
            BitSet usedPositions,
            String defaultEntryLabel,
            FunctionBuilder fn
    ) {
        if (entries.size() == 1) {
            StringSwitchEntry only = entries.getFirst();
            if (usedPositions.cardinality() == len) {
                // Every single byte of this length was already checked by parent switch instructions!
                fn.emitTerminator("br label %" + only.targetLabel());
                return;
            }
            emitFixedLengthStringEqualCheck(condPtr, only.value(), only.utf8(), only.targetLabel(), defaultEntryLabel, fn);
            return;
        }

        // Choose byte position that maximizes branching factor (minimizes worst-case sub-bucket size)
        int bestPos = -1;
        int bestDistinct = 1;
        int bestMaxBucket = Integer.MAX_VALUE;
        for (int pos = 0; pos < len; pos++) {
            if (usedPositions.get(pos)) continue;
            Map<Integer, Integer> counts = new HashMap<>();
            int maxB = 0;
            for (StringSwitchEntry e : entries) {
                int b = e.utf8()[pos] & 0xFF;
                int c = counts.merge(b, 1, Integer::sum);
                if (c > maxB) maxB = c;
            }
            int distinct = counts.size();
            if (distinct > bestDistinct || (distinct == bestDistinct && maxB < bestMaxBucket)) {
                bestDistinct = distinct;
                bestMaxBucket = maxB;
                bestPos = pos;
            }
        }

        if (bestPos < 0) {
            // Fallback (should not happen for distinct strings)
            emitFixedLengthStringEqualCheck(condPtr, entries.getFirst().value(), entries.getFirst().utf8(),
                    entries.getFirst().targetLabel(), defaultEntryLabel, fn);
            return;
        }

        Map<Integer, List<StringSwitchEntry>> subBuckets = new TreeMap<>();
        for (StringSwitchEntry e : entries) {
            subBuckets.computeIfAbsent(e.utf8()[bestPos] & 0xFF, _ -> new ArrayList<>()).add(e);
        }

        String bytePtr = bestPos == 0 ? condPtr : fn.nextTemp("sws.bp");
        if (bestPos != 0) {
            fn.emit(bytePtr + " = getelementptr inbounds i8, ptr " + condPtr + ", i64 " + bestPos);
        }
        String byteVal = fn.nextTemp("sws.b");
        fn.emit(byteVal + " = load i8, ptr " + bytePtr + ", align 1");

        Map<Integer, String> subLabels = new LinkedHashMap<>();
        StringBuilder bSwitch = new StringBuilder();
        bSwitch.append("switch i8 ").append(byteVal)
                .append(", label %").append(defaultEntryLabel).append(" [\n");
        for (var sub : subBuckets.entrySet()) {
            int b = sub.getKey();
            List<StringSwitchEntry> list = sub.getValue();
            if (list.size() == 1 && usedPositions.cardinality() + 1 == len) {
                bSwitch.append("    i8 ").append(b).append(", label %").append(list.getFirst().targetLabel()).append('\n');
            } else {
                String lbl = fn.nextLabel("sws.b" + bestPos + "_" + b);
                subLabels.put(b, lbl);
                bSwitch.append("    i8 ").append(b).append(", label %").append(lbl).append('\n');
            }
        }
        bSwitch.append("  ]");
        fn.emitTerminator(bSwitch.toString());

        BitSet nextUsed = (BitSet) usedPositions.clone();
        nextUsed.set(bestPos);
        for (var sub : subLabels.entrySet()) {
            fn.startBlock(sub.getValue());
            emitStringTrieBucket(condPtr, len, subBuckets.get(sub.getKey()), nextUsed, defaultEntryLabel, fn);
        }
    }

    private void emitFixedLengthStringEqualCheck(
            String condPtr,
            String text,
            byte[] utf8,
            String matchLabel,
            String missLabel,
            FunctionBuilder fn
    ) {
        int len = utf8.length;
        if (len == 1) {
            String v = fn.nextTemp("sws.c1");
            String eq = fn.nextTemp("sws.eq1");
            fn.emit(v + " = load i8, ptr " + condPtr + ", align 1");
            fn.emit(eq + " = icmp eq i8 " + v + ", " + (utf8[0] & 0xFF));
            fn.emitTerminator("br i1 " + eq + ", label %" + matchLabel + ", label %" + missLabel);
            return;
        }
        if (len == 2 || len == 4 || len == 8) {
            // Little-endian integer load matches x86_64/aarch64 host order; use @memcmp if ever non-LE
            long expected = 0L;
            for (int i = 0; i < len; i++) {
                expected |= ((long) (utf8[i] & 0xFF)) << (i * 8);
            }
            String intTy = "i" + (len * 8);
            String v = fn.nextTemp("sws.cw");
            String eq = fn.nextTemp("sws.eqw");
            fn.emit(v + " = load " + intTy + ", ptr " + condPtr + ", align 1");
            fn.emit(eq + " = icmp eq " + intTy + " " + v + ", " + expected);
            fn.emitTerminator("br i1 " + eq + ", label %" + matchLabel + ", label %" + missLabel);
            return;
        }
        runtime.declareMemcmp();
        StringGlobal glob = module.internString(text);
        String cmp = fn.nextTemp("sws.mc");
        String eq = fn.nextTemp("sws.eqm");
        fn.emit(cmp + " = call i32 @memcmp(ptr " + condPtr + ", ptr " + glob.globalName() + ", i64 " + len + ")");
        fn.emit(eq + " = icmp eq i32 " + cmp + ", 0");
        fn.emitTerminator("br i1 " + eq + ", label %" + matchLabel + ", label %" + missLabel);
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
        excGen.unwindCleanupsTo(target.cleanupDepth(), ctx);
        if (!ctx.fn().isTerminated()) {
            ctx.fn().emitTerminator("br label %" + target.label());
        }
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
        excGen.unwindCleanupsTo(target.cleanupDepth(), ctx);
        if (!ctx.fn().isTerminated()) {
            ctx.fn().emitTerminator("br label %" + target.label());
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitYieldStatement(YieldStatement stmt, CodegenContext ctx) {
        CodegenContext.YieldTarget target = ctx.yieldTargets.peek();
        if (target == null) {
            throw new IllegalStateException("No active yield target.");
        }
        LlvmValue val = arcGen.evalInTempScopeAndRetain(
                ctx, target.targetType(), false,
                () -> opGen.convertValue(eval(stmt.expression(), ctx), target.targetType(), ctx.fn())
        );
        excGen.unwindCleanupsTo(target.cleanupDepth(), ctx);
        if (!ctx.fn().isTerminated()) {
            String llvmType = LlvmTypeMapper.map(target.targetType());
            ctx.fn().emit("store " + llvmType + " " + val.operand() + ", ptr " + target.slotPtr());
            ctx.fn().emitTerminator("br label %" + target.mergeLabel());
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitReturnStatement(ReturnStatement stmt, CodegenContext ctx) {
        if (ctx.isAsyncPoll()) {
            return asyncGen.emitAsyncReturn(stmt, ctx);
        }
        if (stmt.value() == null) {
            excGen.unwindCleanupsTo(0, ctx);
            if (!ctx.fn().isTerminated()) {
                ctx.fn().emitTerminator("ret void");
            }
            return LlvmValue.VOID;
        }
        SemanticType retType = ctx.returnType != null ? ctx.returnType : exprType(stmt.value());
        LlvmValue converted = arcGen.evalInTempScopeAndRetain(
                ctx, retType, false,
                () -> ctx.returnType != null ? evalConverted(stmt.value(), ctx.returnType, ctx) : eval(stmt.value(), ctx)
        );
        excGen.unwindCleanupsTo(0, ctx);
        if (!ctx.fn().isTerminated()) {
            ctx.fn().emitTerminator("ret " + converted.typed());
        }
        return LlvmValue.VOID;
    }

    @Override
    public LlvmValue visitThrowStatement(ThrowStatement stmt, CodegenContext ctx) {
        return excGen.emitThrowStatement(stmt, ctx);
    }

    @Override
    public LlvmValue visitTryStatement(TryStatement stmt, CodegenContext ctx) {
        return excGen.emitTryStatement(stmt, ctx);
    }

    @Override
    public LlvmValue visitFunctionDeclarationStatement(FunctionDeclarationStatement stmt, CodegenContext ctx) {
        return LlvmValue.VOID;
    }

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
            LlvmAsyncCodegen.SpillSlot accSpill = (ctx.isAsyncPoll() && acc != null && LlvmAsyncCodegen.containsAwait(exprs.get(i)))
                    ? asyncGen.spillValue(acc, ctx) : null;
            LlvmValue val = eval(exprs.get(i), ctx);
            if (accSpill != null) {
                acc = asyncGen.reloadSpilled(accSpill, ctx);
            }
            LlvmValue valStr = val.semanticType() == StringSemanticType.INSTANCE ? val : builtInGen.emitToString(val, fn);
            if (isRuntimeToStringType(val.semanticType())) {
                arcGen.trackOwnedTemp(valStr, fn);
            }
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

    LlvmValue concatStringValues(LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        if (left == null) {
            return right;
        }
        runtime.requireStrConcat();
        String res = fn.nextTemp("strcat");
        fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + left.typed() + ", " + right.typed() + ")");
        return arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, StringSemanticType.INSTANCE), fn);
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
            case VariableSymbol varSym -> {
                String addr = resolveVariableAddress(varSym, ctx);
                boolean isWeakVar = varSym.modifiers().contains(TokenType.KW_WEAK);
                yield varSym.modifiers().contains(TokenType.KW_VOLATILE)
                        ? emitVolatileLoadSlot(addr, varSym.type(), varSym.name(), isWeakVar, true, ctx.fn())
                        : arcGen.emitLoadSlot(addr, varSym.type(), varSym.name(), false, isWeakVar, true, ctx.fn());
            }
            case FieldSymbol field -> {
                boolean isWeakField = field.modifiers().contains(TokenType.KW_WEAK);
                boolean isVolField = field.modifiers().contains(TokenType.KW_VOLATILE);
                if (field.isStatic()) {
                    if (field.owner() == BuiltinTypes.TARGET_PLATFORM) {
                        ConstExpressionEvaluator.ConstValue cv =
                                ConstExpressionEvaluator.resolveTargetPlatformField(field.name(), targetPlatform());
                        if (cv != null) {
                            yield emitConstValue(cv, field.type(), ctx.fn());
                        }
                    }
                    if (field.isConst() && BuiltinTypes.isPrimitiveCompanion(field.owner())) {
                        Optional<ConstExpressionEvaluator.ConstValue> cvOpt = model.findConstValue(field);
                        if (cvOpt.isPresent()) {
                            yield emitConstValue(cvOpt.get(), field.type(), ctx.fn());
                        }
                    }
                    String sAddr = resolveStaticFieldAddress(field);
                    yield isVolField
                            ? emitVolatileLoadSlot(sAddr, field.type(), field.name(), isWeakField, true, ctx.fn())
                            : arcGen.emitLoadSlot(sAddr, field.type(), field.name(), false, isWeakField, true, ctx.fn());
                }
                if (model.getVariantFieldOwner(field).isPresent()) {
                    yield loadSlot(staticFieldAddresses.get(field), field.type(), field.name(), ctx.fn());
                }
                if (field.owner().isEnum() && !ctx.isEnumStorageThis) {
                    LlvmValue enumVal = loadSlot(ctx.thisPtr, field.owner(), "this.enum", ctx.fn());
                    yield enumGen.emitEnumFieldLoad(field.owner(), enumVal, field, ctx.fn());
                }
                String addr = emitFieldPtr(ctx.thisPtr, field.owner(), field, ctx.fn());
                yield isVolField
                        ? emitVolatileLoadSlot(addr, field.type(), field.name(), isWeakField, true, ctx.fn())
                        : arcGen.emitLoadSlot(addr, field.type(), field.name(), field.owner().isPacked(), isWeakField, true, ctx.fn());
            }
            case FunctionSymbol fnSym -> {
                ensureFunctionDeclared(fnSym);
                yield new LlvmValue("ptr", "@" + NameMangler.mangleFunction(fnSym, model), fnSym.signature());
            }
            case TypeSymbol _ -> LlvmValue.VOID;
        };
    }

    private void emitFloatStep(String oldVal, PrimitiveType fpType, boolean isInc, String destTemp, FunctionBuilder fn) {
        String one = LlvmTypeMapper.formatFloatConstant(1.0, fpType);
        if (fpType == PrimitiveType.DECIMAL) {
            String helper;
            if (isInc) {
                runtime.requireF128Add();
                helper = LlvmRuntimeEmitter.F128_ADD_FN;
            } else {
                runtime.requireF128Sub();
                helper = LlvmRuntimeEmitter.F128_SUB_FN;
            }
            fn.emit(destTemp + " = call fp128 @" + helper + "(fp128 " + oldVal + ", fp128 " + one + ")");
        } else {
            fn.emit(destTemp + " = " + (isInc ? "fadd " : "fsub ") + LlvmTypeMapper.map(fpType) + " " + oldVal + ", " + one);
        }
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
                        emitFloatStep(oldVal.operand(), (PrimitiveType) resultType, isInc, newVal, fn);
                    } else {
                        fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal.operand() + ", 1");
                    }
                    LlvmValue newLlvmVal = new LlvmValue(llvmType, newVal, resultType);
                    emitPropertySetWithReceiver(prop, recv, newLlvmVal, fn);
                    yield postfix ? oldVal : newLlvmVal;
                }
                if (expr.operand() instanceof MemberAccessExpression mem && model.getHasSetTarget(mem).isPresent()) {
                    HasSetBinding hs = model.getHasSetTarget(mem).orElseThrow();
                    LlvmValue oldVal = hasGen.emitHasSetGet(hs, ctx);
                    String llvmType = LlvmTypeMapper.map(resultType);
                    String newVal = fn.nextTemp("upd");
                    if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                        fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal.operand() + ", i64 " + (isInc ? "1" : "-1"));
                    } else if (resultType.isFloating()) {
                        emitFloatStep(oldVal.operand(), (PrimitiveType) resultType, isInc, newVal, fn);
                    } else {
                        fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal.operand() + ", 1");
                    }
                    LlvmValue newLlvmVal = new LlvmValue(llvmType, newVal, resultType);
                    hasGen.emitHasSetSet(hs, newLlvmVal, ctx);
                    yield postfix ? oldVal : newLlvmVal;
                }
                if (expr.operand() instanceof IndexExpression idxExpr && model.getIndexProtocolPlan(idxExpr).isPresent()) {
                    SemanticModel.IndexProtocolPlan plan = model.getIndexProtocolPlan(idxExpr).orElseThrow();
                    PropertyReceiver recv = evalProtocolReceiver(idxExpr.target(), plan.receiverType(), plan.autoDereferenced(), ctx);
                    LlvmValue keyVal = evalConverted(idxExpr.index(), plan.keyType(), ctx);
                    LlvmValue oldVal = emitProtocolCall(recv, plan.getter(), List.of(keyVal), fn);
                    String llvmType = LlvmTypeMapper.map(resultType);
                    String newVal = fn.nextTemp("upd");
                    if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                        fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal.operand() + ", i64 " + (isInc ? "1" : "-1"));
                    } else if (resultType.isFloating()) {
                        emitFloatStep(oldVal.operand(), (PrimitiveType) resultType, isInc, newVal, fn);
                    } else {
                        fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal.operand() + ", 1");
                    }
                    LlvmValue newLlvmVal = new LlvmValue(llvmType, newVal, resultType);
                    emitProtocolCall(recv, plan.setter(), List.of(keyVal, newLlvmVal), fn);
                    yield postfix ? oldVal : newLlvmVal;
                }
                String addr = emitLValueAddress(expr.operand(), ctx);
                boolean unal = isPackedLValue(expr.operand());
                boolean isVol = isVolatileLValue(expr.operand());
                String llvmType = LlvmTypeMapper.map(resultType);
                String oldVal = isVol
                        ? emitVolatileLoadSlot(addr, resultType, "old", false, false, fn).operand()
                        : loadSlot(addr, resultType, "old", unal, fn).operand();

                String newVal = fn.nextTemp("upd");
                if (resultType instanceof PointerSemanticType(SemanticType pointee)) {
                    fn.emit(newVal + " = getelementptr " + LlvmTypeMapper.map(pointee) + ", ptr " + oldVal + ", i64 " + (isInc ? "1" : "-1"));
                } else if (resultType.isFloating()) {
                    emitFloatStep(oldVal, (PrimitiveType) resultType, isInc, newVal, fn);
                } else {
                    fn.emit(newVal + " = " + (isInc ? "add " : "sub ") + llvmType + " " + oldVal + ", 1");
                }
                if (isVol) {
                    emitVolatileStoreSlot(addr, resultType, new LlvmValue(llvmType, newVal, resultType), false, false, fn);
                } else {
                    emitStore(llvmType, newVal, addr, unal, fn);
                }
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
            return opGen.emitShortCircuitLogical(expr, op == TokenType.AND, ctx);
        }
        if (op == TokenType.DOUBLE_QUESTION) {
            return opGen.emitNullCoalescing(expr, ctx);
        }

        LlvmValue left = eval(expr.left(), ctx);
        LlvmAsyncCodegen.SpillSlot leftSpill = (ctx.isAsyncPoll() && LlvmAsyncCodegen.containsAwait(expr.right()))
                ? asyncGen.spillValue(left, ctx) : null;
        LlvmValue right = eval(expr.right(), ctx);
        if (leftSpill != null) {
            left = asyncGen.reloadSpilled(leftSpill, ctx);
        }
        return opGen.emitBinaryOp(op, left, right, exprType(expr), fn);
    }

    @Override
    public LlvmValue visitAssignmentExpression(AssignmentExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        if (op == TokenType.ASSIGN
                && expr.target() instanceof IdentifierExpression id
                && Scope.isUnnamed(id.token().lexeme())) {
            return eval(expr.value(), ctx);
        }
        SemanticType targetType = exprType(expr.target());
        String targetLlvm = LlvmTypeMapper.map(targetType);

        Optional<CompositeSemanticType.PropertyInfo> targetPropOpt = model.getResolvedProperty(expr.target());
        if (targetPropOpt.isPresent()) {
            CompositeSemanticType.PropertyInfo prop = targetPropOpt.get();
            if (model.isDirectPropertyBackingWrite(expr.target())) {
                FieldSymbol bf = prop.backingField().orElseThrow();
                String bfAddr = emitFieldPtr(ctx.thisPtr, prop.owner(), bf, fn);
                boolean isWeakBf = bf.modifiers().contains(TokenType.KW_WEAK);
                if (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value())) {
                    String zero = LlvmTypeMapper.zeroValue(targetType);
                    arcGen.emitStoreZeroManagedSlot(bfAddr, targetType, isWeakBf, prop.owner().isPacked(), true, fn);
                    return new LlvmValue(targetLlvm, zero, targetType);
                }
                LlvmValue val = opGen.convertValue(eval(expr.value(), ctx), targetType, fn);
                arcGen.emitStoreManagedSlot(bfAddr, targetType, val, isWeakBf, prop.owner().isPacked(), true, fn);
                return val;
            }
            return emitPropertyAssignment(expr, prop, ctx);
        }

        if (expr.target() instanceof MemberAccessExpression mem && model.getHasSetTarget(mem).isPresent()) {
            return hasGen.emitHasSetAssignment(expr, model.getHasSetTarget(mem).orElseThrow(), ctx);
        }

        if (expr.target() instanceof MemberAccessExpression mem && model.getGenericHasTarget(mem).isPresent()) {
            boolean autoDeref = model.getResolvedMember(mem).map(ResolvedMember::autoDereferenced).orElse(false);
            return hasGen.emitGenericHasAssignment(expr, mem, model.getGenericHasTarget(mem).orElseThrow(), autoDeref, ctx);
        }

        if (expr.target() instanceof MemberAccessExpression mem
                && model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.DUMMY_DYNAMIC_FIELD).orElse(false)) {
            return dummyGen.emitDynamicDummyFieldAssignment(expr, mem, ctx);
        }

        if (expr.target() instanceof IndexExpression idxExpr && model.getIndexProtocolPlan(idxExpr).isPresent()) {
            return emitIndexProtocolAssignment(expr, idxExpr, model.getIndexProtocolPlan(idxExpr).orElseThrow(), ctx);
        }

        if (expr.target() instanceof IndexExpression idxExpr
                && QualifiedSemanticType.unwrap(exprType(idxExpr.target())) == DynamicValueType.INSTANCE) {
            return dummyGen.emitDynamicValueIndexAssignment(expr, idxExpr, ctx);
        }

        String addr = emitLValueAddress(expr.target(), ctx);
        boolean unal = isPackedLValue(expr.target());
        boolean isWeakTarget = isWeakLValue(expr.target());
        boolean isVolTarget = isVolatileLValue(expr.target());

        if (op == TokenType.ASSIGN) {
            if (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value())) {
                String zero = LlvmTypeMapper.zeroValue(targetType);
                if (isVolTarget) {
                    emitVolatileStoreSlot(addr, targetType, new LlvmValue(targetLlvm, zero, targetType), isWeakTarget, true, fn);
                } else {
                    arcGen.emitStoreZeroManagedSlot(addr, targetType, isWeakTarget, unal, true, fn);
                }
                return new LlvmValue(targetLlvm, zero, targetType);
            }
            int addrSpill = (ctx.isAsyncPoll() && LlvmAsyncCodegen.containsAwait(expr.value()))
                    ? asyncGen.spillRawPtr(addr, ctx) : -1;
            LlvmValue val = evalConverted(expr.value(), targetType, ctx);
            if (addrSpill >= 0) {
                addr = asyncGen.reloadRawPtr(addrSpill, ctx);
            }
            if (isVolTarget) {
                emitVolatileStoreSlot(addr, targetType, val, isWeakTarget, true, fn);
            } else {
                arcGen.emitStoreManagedSlot(addr, targetType, val, isWeakTarget, unal, true, fn);
            }
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = isVolTarget
                    ? emitVolatileLoadSlot(addr, targetType, "cur", isWeakTarget, true, fn)
                    : arcGen.emitLoadSlot(addr, targetType, "cur", unal, isWeakTarget, true, fn);
            String isNull = emitIsNull(cur, fn);

            String assignLbl = fn.nextLabel("coalesce.assign");
            String doneLbl = fn.nextLabel("coalesce.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = opGen.convertValue(eval(expr.value(), ctx), targetType, fn);
            if (isVolTarget) {
                emitVolatileStoreSlot(addr, targetType, rhs, isWeakTarget, true, fn);
            } else {
                arcGen.emitStoreManagedSlot(addr, targetType, rhs, isWeakTarget, unal, isWeakTarget, fn);
            }
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("coalesce");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            String cur = isVolTarget
                    ? emitVolatileLoadSlot(addr, PrimitiveType.BOOLEAN, "cur", false, false, fn).operand()
                    : loadSlot(addr, PrimitiveType.BOOLEAN, "cur", unal, fn).operand();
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
            if (isVolTarget) {
                emitVolatileStoreSlot(addr, PrimitiveType.BOOLEAN, rhs, false, false, fn);
            } else {
                emitStore("i1", rhs.operand(), addr, unal, fn);
            }
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("logassign");
            fn.emit(phi + " = phi i1 [ " + cur + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue leftVal = isVolTarget
                ? emitVolatileLoadSlot(addr, targetType, "cur", isWeakTarget, false, fn)
                : loadSlot(addr, targetType, "cur", unal, fn);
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

        LlvmValue converted = opGen.convertValue(opGen.emitBinaryOp(binOp, leftVal, rightVal, targetType, fn), targetType, fn);
        if (isVolTarget) {
            emitVolatileStoreSlot(addr, targetType, converted, isWeakTarget, true, fn);
        } else {
            arcGen.emitStoreManagedSlot(addr, targetType, converted, isWeakTarget, unal, true, fn);
        }
        return converted;
    }

    @Override
    public LlvmValue visitMemberAccessExpression(MemberAccessExpression expr, CodegenContext ctx) {
        Optional<PrimitiveStaticMember> primMemberOpt = model.getPrimitiveStaticMember(expr);
        if (primMemberOpt.isPresent()) {
            return builtInGen.emitPrimitiveStaticConstant(primMemberOpt.get(), ctx.fn());
        }
        ResolvedMember member = model.getResolvedMember(expr).orElseThrow(
                () -> new IllegalStateException("Unresolved member: " + expr.identifier().lexeme())
        );
        FunctionBuilder fn = ctx.fn();

        if (member.kind() == MemberKind.MODULE_VARIABLE) {
            VariableSymbol sym = (VariableSymbol) model.getSymbol(expr).orElseThrow();
            String addr = resolveVariableAddress(sym, ctx);
            boolean isWeakVar = sym.modifiers().contains(TokenType.KW_WEAK);
            return sym.modifiers().contains(TokenType.KW_VOLATILE)
                    ? emitVolatileLoadSlot(addr, sym.type(), sym.name(), isWeakVar, true, fn)
                    : arcGen.emitLoadSlot(addr, sym.type(), sym.name(), false, isWeakVar, true, fn);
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
                return emitSafeNullGuard(obj, exprType(expr), "safe.nonnull", fn, () -> {
                    LlvmValue enumVal = builtInGen.autoDerefIfNeeded(unwrapOptionalIfPresent(obj, fn), member, fn);
                    return enumGen.emitEnumFieldLoad(enumType, enumVal, field, fn);
                });
            }
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue enumVal = builtInGen.autoDerefIfNeeded(obj, member, fn);
            return enumGen.emitEnumFieldLoad(enumType, enumVal, field, fn);
        }

        if (member.kind() == MemberKind.HAS_SET_BINDING) {
            HasSetBinding hs = model.getHasSetTarget(expr).orElseThrow();
            return hasGen.emitHasSetGet(hs, ctx);
        }

        if (member.kind() == MemberKind.GENERIC_HAS_BINDING) {
            SemanticModel.GenericHasBinding ghb = model.getGenericHasTarget(expr).orElseThrow();
            return hasGen.emitGenericHasGet(expr, ghb, member.autoDereferenced(), ctx);
        }

        if (member.kind() == MemberKind.PROPERTY) {
            CompositeSemanticType.PropertyInfo prop = model.getResolvedProperty(expr).orElseThrow();
            if (expr.safe() && !prop.isStatic()) {
                LlvmValue obj = eval(expr.object(), ctx);
                SemanticType rawObjType = model.getExpressionType(expr.object()).orElse(ErrorType.INSTANCE);
                CompositeSemanticType recvOwner = extractCompositeOrCompanionOwner(rawObjType);
                return emitSafeNullGuard(obj, exprType(expr), "safe.prop", fn, () -> {
                    LlvmValue uObj = unwrapOptionalIfPresent(obj, fn);
                    CompositeSemanticType exactClass = resolveDevirtualizedClass(expr.object(), member.autoDereferenced(), ctx);
                    PropertyReceiver recv = receiverFromEvaluatedObject(recvOwner, exactClass, uObj, member.autoDereferenced(), fn);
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
            if (field.owner() == BuiltinTypes.TARGET_PLATFORM) {
                ConstExpressionEvaluator.ConstValue cv =
                        ConstExpressionEvaluator.resolveTargetPlatformField(field.name(), targetPlatform());
                if (cv != null) {
                    return emitConstValue(cv, field.type(), fn);
                }
            }
            if (field.isConst() && BuiltinTypes.isPrimitiveCompanion(field.owner())) {
                Optional<ConstExpressionEvaluator.ConstValue> cvOpt = model.findConstValue(field);
                if (cvOpt.isPresent()) {
                    return emitConstValue(cvOpt.get(), field.type(), fn);
                }
            }
            String addr = resolveStaticFieldAddress(field);
            boolean isWeakField = field.modifiers().contains(TokenType.KW_WEAK);
            return field.modifiers().contains(TokenType.KW_VOLATILE)
                    ? emitVolatileLoadSlot(addr, field.type(), field.name(), isWeakField, true, fn)
                    : arcGen.emitLoadSlot(addr, field.type(), field.name(), false, isWeakField, true, fn);
        }

        if (member.kind() == MemberKind.CLASS_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            boolean packed = field.owner().isPacked();
            boolean isWeakField = field.modifiers().contains(TokenType.KW_WEAK);
            boolean isVolField = field.modifiers().contains(TokenType.KW_VOLATILE);
            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                return emitSafeNullGuard(obj, exprType(expr), "safe.nonnull", fn, () -> {
                    String clsPtr = member.autoDereferenced() ? loadPtr(obj.operand(), fn) : obj.operand();
                    String fPtr = emitFieldPtr(clsPtr, field.owner(), field, fn);
                    return isVolField
                            ? emitVolatileLoadSlot(fPtr, field.type(), field.name(), isWeakField, true, fn)
                            : arcGen.emitLoadSlot(fPtr, field.type(), field.name(), packed, isWeakField, true, fn);
                });
            }
            String basePtr = emitClassReceiverPtr(expr.object(), member.autoDereferenced(), ctx);
            String fPtr = emitFieldPtr(basePtr, field.owner(), field, fn);
            return isVolField
                    ? emitVolatileLoadSlot(fPtr, field.type(), field.name(), isWeakField, true, fn)
                    : arcGen.emitLoadSlot(fPtr, field.type(), field.name(), packed, isWeakField, true, fn);
        }

        if (member.kind() == MemberKind.STRUCT_FIELD || member.kind() == MemberKind.UNION_FIELD) {
            FieldSymbol field = model.getResolvedField(expr).orElseThrow();
            boolean packed = field.owner().isPacked();
            boolean isWeakField = field.modifiers().contains(TokenType.KW_WEAK);
            if (expr.safe()) {
                LlvmValue obj = eval(expr.object(), ctx);
                return emitSafeNullGuard(obj, exprType(expr), "safe.nonnull", fn, () -> {
                    LlvmValue uObj = unwrapOptionalIfPresent(obj, fn);
                    String baseP = "ptr".equals(uObj.llvmType()) ? uObj.operand() : spillToTempSlot(uObj, fn);
                    String fPtr = emitFieldPtr(baseP, field.owner(), field, fn);
                    return arcGen.emitLoadSlot(fPtr, field.type(), field.name(), packed, isWeakField, true, fn);
                });
            }
            String basePtr = emitCompositeAddress(expr.object(), member.autoDereferenced(), ctx);
            return arcGen.emitLoadSlot(emitFieldPtr(basePtr, field.owner(), field, fn), field.type(), field.name(), packed, isWeakField, true, fn);
        }

        if (member.kind() == MemberKind.DUMMY_DYNAMIC_FIELD) {
            runtime.requireDummyRuntime();
            LlvmValue obj = eval(expr.object(), ctx);
            if (obj.semanticType() == DynamicValueType.INSTANCE) {
                return dummyGen.emitDynamicValueFieldRead(obj, member.name(), expr.safe(), fn);
            }
            if (expr.safe()) {
                return emitSafeNullGuard(obj, DynamicValueType.INSTANCE, "safe.dget", fn, () -> {
                    LlvmValue recv = builtInGen.autoDerefIfNeeded(obj, member, fn);
                    LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(member.name()), fn);
                    String res = fn.nextTemp("dget");
                    fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                            + "(ptr " + recv.operand() + ", " + keyStr.typed() + ")");
                    return arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE), fn);
                });
            }
            LlvmValue recv = builtInGen.autoDerefIfNeeded(obj, member, fn);
            LlvmValue keyStr = LlvmRuntimeEmitter.buildConstantStringValue(module.internString(member.name()), fn);
            String res = fn.nextTemp("dget");
            fn.emit(res + " = call " + LlvmTypeMapper.DYN_VAL_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_GET_FN
                    + "(ptr " + recv.operand() + ", " + keyStr.typed() + ")");
            return arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.DYN_VAL_LLVM_TYPE, res, DynamicValueType.INSTANCE), fn);
        }

        if (member.kind() == MemberKind.DUMMY_FIELD_COUNT) {
            runtime.requireDummyRuntime();
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue recv = obj.semanticType() == DynamicValueType.INSTANCE
                    ? dummyGen.emitUnboxDynValToNonNullDummy(obj, fn)
                    : builtInGen.autoDerefIfNeeded(obj, member, fn);
            String res = fn.nextTemp("dfcnt");
            fn.emit(res + " = call i64 @" + LlvmRuntimeEmitter.DUMMY_FIELD_COUNT_FN + "(ptr " + recv.operand() + ")");
            return new LlvmValue("i64", res, PrimitiveType.ULONG);
        }

        if (member.kind() == MemberKind.DUMMY_FIELDS) {
            runtime.requireDummyRuntime();
            LlvmValue obj = eval(expr.object(), ctx);
            LlvmValue recv = obj.semanticType() == DynamicValueType.INSTANCE
                    ? dummyGen.emitUnboxDynValToNonNullDummy(obj, fn)
                    : builtInGen.autoDerefIfNeeded(obj, member, fn);
            String res = fn.nextTemp("dfields");
            fn.emit(res + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.DUMMY_FIELDS_FN + "(ptr " + recv.operand() + ")");
            return arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, res, TypeCompatibility.STRING_SLICE_TYPE), fn);
        }

        if (member.kind() == MemberKind.SLICE_BUFFER) {
            SemanticType rawObjType = exprType(expr.object());
            SemanticType unwrappedObj = QualifiedSemanticType.unwrap(rawObjType);
            if (unwrappedObj instanceof OptionalSemanticType(SemanticType optInner)) {
                unwrappedObj = QualifiedSemanticType.unwrap(optInner);
            }
            SemanticType baseObjType = member.autoDereferenced()
                    ? (unwrappedObj instanceof PointerSemanticType(SemanticType pt) ? QualifiedSemanticType.unwrap(pt)
                       : (unwrappedObj instanceof ManagedRefSemanticType(SemanticType tg) ? QualifiedSemanticType.unwrap(tg) : unwrappedObj))
                    : unwrappedObj;
            if (baseObjType instanceof FixedArraySemanticType) {
                if (expr.safe()) {
                    LlvmValue obj = eval(expr.object(), ctx);
                    return emitSafeNullGuard(obj, exprType(expr), "safe.nonnull", fn, () -> {
                        LlvmValue uObj = unwrapOptionalIfPresent(obj, fn);
                        String p = member.autoDereferenced() ? uObj.operand() : spillToTempSlot(uObj, fn);
                        return new LlvmValue("ptr", p, member.type());
                    });
                }
                String basePtr = member.autoDereferenced()
                        ? eval(expr.object(), ctx).operand()
                        : (isAddressableForCodegen(expr.object())
                           ? emitLValueAddress(expr.object(), ctx)
                           : spillToTempSlot(eval(expr.object(), ctx), fn));
                return new LlvmValue("ptr", basePtr, member.type());
            }
        }

        LlvmValue obj = eval(expr.object(), ctx);
        if (expr.safe()) {
            return emitSafeNullGuard(obj, exprType(expr), "safe.nonnull", fn, () -> {
                LlvmValue base = builtInGen.autoDerefIfNeeded(unwrapOptionalIfPresent(obj, fn), member, fn);
                return builtInGen.extractBuiltInField(base, member, fn);
            });
        }
        return builtInGen.extractBuiltInField(builtInGen.autoDerefIfNeeded(obj, member, fn), member, fn);
    }

    @Override
    public LlvmValue visitCallExpression(CallExpression call, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        emitTraceLineUpdate(call.pos(), ctx);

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
            LlvmValue ctorVal = loadSlot(slot, owner, owner.name(), fn);
            arcGen.trackOwnedSlotTemp(slot, owner, fn);
            return ctorVal;
        }

        // 2. Chamada de método (primitivo estático, usuário, estático, módulo ou built-in)
        if (call.callee() instanceof MemberAccessExpression mem) {
            Optional<PrimitiveStaticMember> maybePrim = model.getPrimitiveStaticMember(mem);
            if (maybePrim.isPresent() && maybePrim.get().isMethod()) {
                PrimitiveStaticMember psm = maybePrim.get();
                LlvmValue pRes = builtInGen.emitPrimitiveStaticMethodCall(psm, evalArgs(call.arguments(), ctx), fn);
                if (psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_BYTES
                        || psm.kind() == PrimitiveStaticMember.Kind.STRING_FROM_C_STRING) {
                    return arcGen.trackOwnedTemp(pRes, fn);
                }
                return pRes;
            }
            Optional<ResolvedMember> maybeMember = model.getResolvedMember(mem);
            if (maybeMember.isPresent() && maybeMember.get().isMethod()) {
                ResolvedMember member = maybeMember.get();
                if (member.kind() == MemberKind.STATIC_METHOD || member.kind() == MemberKind.MODULE_FUNCTION) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    return emitDirectFunctionCall(target, evalArgsForSignature(call.arguments(), target.signature(), ctx), call, fn);
                }
                if (member.kind() == MemberKind.USER_METHOD) {
                    FunctionSymbol target = (FunctionSymbol) model.getSymbol(call).orElseThrow();
                    SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
                    CompositeSemanticType recvOwner = extractCompositeOrCompanionOwner(rawObjType);

                    // 2a. super.metodo(...) -> despacho direto não-virtual
                    if (model.isSuperCall(call)) {
                        CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(recvOwner);
                        List<LlvmValue> args = evalArgsForSignature(call.arguments(), target.signature(), ctx);
                        if (declOwner.isInterface()) {
                            return emitInterfaceDefaultDirectCall(ctx.currentType, declOwner, target, ctx.thisPtr, args, call, fn);
                        }
                        return emitInstanceMethodCall(declOwner, target, ctx.thisPtr, args, call, fn);
                    }

                    // 2b. Interface receiver -> despacho via itable (ou chamada direta desvirtualizada)
                    if (recvOwner != null && recvOwner.isInterface()) {
                        CompositeSemanticType exactClass = resolveDevirtualizedClass(mem.object(), member.autoDereferenced(), ctx);
                        if (mem.safe()) {
                            LlvmValue obj = eval(mem.object(), ctx);
                            return emitSafeNullGuard(obj, exprType(call), "safe.call", fn, () -> {
                                LlvmValue ifaceVal = member.autoDereferenced()
                                        ? loadSlot(obj.operand(), recvOwner, "iface.deref", fn)
                                        : obj;
                                return emitInterfaceOrDevirtualizedCall(recvOwner, exactClass, target, ifaceVal, evalArgsForSignature(call.arguments(), target.signature(), ctx), call, fn);
                            });
                        }
                        LlvmValue ifaceVal = emitInterfaceReceiver(mem.object(), member.autoDereferenced(), recvOwner, ctx);
                        LlvmAsyncCodegen.SpillSlot ifaceSpill = (ctx.isAsyncPoll() && call.arguments().stream().anyMatch(LlvmAsyncCodegen::containsAwait))
                                ? asyncGen.spillValue(ifaceVal, ctx) : null;
                        List<LlvmValue> args = evalArgsForSignature(call.arguments(), target.signature(), ctx);
                        if (ifaceSpill != null) {
                            ifaceVal = asyncGen.reloadSpilled(ifaceSpill, ctx);
                        }
                        final LlvmValue finalIfaceVal = ifaceVal;
                        return emitNullableRefMethodCall(finalIfaceVal, target, fn,
                                () -> emitInterfaceOrDevirtualizedCall(recvOwner, exactClass, target, finalIfaceVal, args, call, fn));
                    }

                    // 2c. Class receiver -> despacho virtual via vtable (ou direto se private / desvirtualizado)
                    if (recvOwner != null && recvOwner.isClass()) {
                        CompositeSemanticType exactClass = resolveDevirtualizedClass(mem.object(), member.autoDereferenced(), ctx);
                        if (mem.safe()) {
                            LlvmValue obj = eval(mem.object(), ctx);
                            return emitSafeNullGuard(obj, exprType(call), "safe.call", fn, () -> {
                                String clsPtr = member.autoDereferenced() ? loadPtr(obj.operand(), fn) : obj.operand();
                                return emitClassOrDevirtualizedCall(recvOwner, exactClass, target, clsPtr, evalArgsForSignature(call.arguments(), target.signature(), ctx), call, fn);
                            });
                        }
                        String clsPtr = emitClassReceiverPtr(mem.object(), member.autoDereferenced(), ctx);
                        LlvmAsyncCodegen.SpillSlot clsSpill = (ctx.isAsyncPoll() && call.arguments().stream().anyMatch(LlvmAsyncCodegen::containsAwait))
                                ? asyncGen.spillValue(new LlvmValue("ptr", clsPtr, recvOwner), ctx) : null;
                        List<LlvmValue> args = evalArgsForSignature(call.arguments(), target.signature(), ctx);
                        if (clsSpill != null) {
                            clsPtr = asyncGen.reloadSpilled(clsSpill, ctx).operand();
                        }
                        final String finalClsPtr = clsPtr;
                        return emitNullableRefMethodCall(new LlvmValue("ptr", finalClsPtr, recvOwner), target, fn,
                                () -> emitClassOrDevirtualizedCall(recvOwner, exactClass, target, finalClsPtr, args, call, fn));
                    }

                    // 2d. Struct / Union / Enum receiver
                    if (mem.safe()) {
                        LlvmValue obj = eval(mem.object(), ctx);
                        return emitSafeNullGuard(obj, exprType(call), "safe.call", fn, () -> {
                            LlvmValue uObj = unwrapOptionalIfPresent(obj, fn);
                            String baseP = "ptr".equals(uObj.llvmType()) ? uObj.operand() : spillToTempSlot(uObj, fn);
                            List<LlvmValue> args = evalArgsForSignature(call.arguments(), target.signature(), ctx);
                            return emitValueMethodCall(recvOwner, target, baseP, args, call, fn);
                        });
                    }
                    String recvPtr = (recvOwner != null && recvOwner.isEnum() && mem.object() instanceof ThisExpression)
                            ? ctx.thisPtr
                            : emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
                    int recvSpill = (ctx.isAsyncPoll() && call.arguments().stream().anyMatch(LlvmAsyncCodegen::containsAwait))
                            ? asyncGen.spillRawPtr(recvPtr, ctx) : -1;
                    List<LlvmValue> valArgs = evalArgsForSignature(call.arguments(), target.signature(), ctx);
                    if (recvSpill >= 0) {
                        recvPtr = asyncGen.reloadRawPtr(recvSpill, ctx);
                    }
                    return emitValueMethodCall(recvOwner, target, recvPtr, valArgs, call, fn);
                }
                LlvmValue biRes = builtInGen.emitBuiltInMethodCall(call, mem, member, call.arguments(), ctx);
                if (member.kind() == MemberKind.STRING_TO_C_READY
                        || member.kind() == MemberKind.STRING_TO_BYTES
                        || member.kind() == MemberKind.SLICE_CLONE
                        || member.kind() == MemberKind.SLICE_TO_ARRAY
                        || member.kind() == MemberKind.SLICE_GET
                        || member.kind() == MemberKind.SLICE_SLICE
                        || member.kind() == MemberKind.DUMMY_TO_DYNAMIC
                        || member.kind() == MemberKind.DUMMY_DYNAMIC_COPY
                        || member.kind() == MemberKind.DUMMY_CLONE
                        || member.kind() == MemberKind.DUMMY_GET) {
                    return arcGen.trackOwnedTemp(biRes, fn);
                }
                if (member.kind() == MemberKind.BUILTIN_TO_STRING) {
                    SemanticType recvTy = unwrapRefOrPtr(model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE));
                    if (isRuntimeToStringType(recvTy)) {
                        return arcGen.trackOwnedTemp(biRes, fn);
                    }
                }
                return biRes;
            }
        }

        // 3. Chamada direta (função livre, método implícito via 'this' ou estático dentro do tipo)
        Optional<Symbol> directSym = model.getSymbol(call);
        if (directSym.isPresent() && directSym.get() instanceof FunctionSymbol target) {
            List<LlvmValue> args = evalArgsForSignature(call.arguments(), target.signature(), ctx);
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
            List<LlvmValue> args = evalArgsForSignature(call.arguments(), dynCallOpt.get(), ctx);
            return dummyGen.emitDynamicDummyFieldCall(eval(call.callee(), ctx), dynCallOpt.get(), args, fn);
        }

        // 4. Chamada indireta via ponteiro de função / delegate
        SemanticType rawCalleeType = QualifiedSemanticType.unwrap(exprType(call.callee()));
        FunctionSemanticType indirectSig = null;
        if (rawCalleeType instanceof FunctionSemanticType fs) {
            indirectSig = fs;
        } else if (rawCalleeType instanceof ManagedRefSemanticType(SemanticType inner)
                && QualifiedSemanticType.unwrap(inner) instanceof FunctionSemanticType fs) {
            indirectSig = fs;
        }
        List<LlvmValue> args = indirectSig != null
                ? evalArgsForSignature(call.arguments(), indirectSig, ctx)
                : evalArgs(call.arguments(), ctx);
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
                : opGen.convertValue(eval(expr.thenBranch(), ctx), resultType, fn);
        String thenEnd = fn.currentBlock();
        boolean thenLive = !fn.isTerminated();
        if (thenLive) {
            fn.emitTerminator("br label %" + mergeLbl);
        }

        fn.startBlock(elseLbl);
        LlvmValue elseVal = resultType.isVoid() ? eval(expr.elseBranch(), ctx)
                : opGen.convertValue(eval(expr.elseBranch(), ctx), resultType, fn);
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
        if (QualifiedSemanticType.unwrap(exprType(expr.target())) == DynamicValueType.INSTANCE) {
            return dummyGen.emitDynamicValueIndexRead(expr, ctx);
        }
        Optional<SemanticModel.IndexProtocolPlan> protoOpt = model.getIndexProtocolPlan(expr);
        if (protoOpt.isPresent()) {
            SemanticModel.IndexProtocolPlan plan = protoOpt.get();
            PropertyReceiver recv = evalProtocolReceiver(expr.target(), plan.receiverType(), plan.autoDereferenced(), ctx);
            LlvmValue keyVal = evalConverted(expr.index(), plan.keyType(), ctx);
            return emitProtocolCall(recv, plan.getter(), List.of(keyVal), ctx.fn());
        }
        boolean isWeakElem = isWeakLValue(expr);
        return arcGen.emitLoadSlot(emitLValueAddress(expr, ctx), exprType(expr), "elem", false, isWeakElem, true, ctx.fn());
    }

    @Override
    public LlvmValue visitSliceExpression(SliceExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        Optional<SemanticModel.SliceProtocolPlan> protoOpt = model.getSliceProtocolPlan(expr);
        if (protoOpt.isPresent()) {
            SemanticModel.SliceProtocolPlan plan = protoOpt.get();
            PropertyReceiver recv = evalProtocolReceiver(expr.target(), plan.receiverType(), plan.autoDereferenced(), ctx);
            LlvmValue startVal = expr.hasStart()
                    ? opGen.convertValue(eval(expr.start(), ctx), PrimitiveType.ULONG, fn)
                    : new LlvmValue("i64", "0", PrimitiveType.ULONG);
            LlvmValue endVal = expr.hasEnd()
                    ? opGen.convertValue(eval(expr.end(), ctx), PrimitiveType.ULONG, fn)
                    : emitProtocolCall(recv, plan.sizeMethod(), List.of(), fn);
            return emitProtocolCall(recv, plan.sliceMethod(), List.of(startVal, endVal), fn);
        }
        SemanticType resultType = exprType(expr);

        // Raw pointer slicing p[a..b] -> T[] (no ARC owner)
        if (resultType instanceof SliceSemanticType sliceType) {
            LlvmValue target = eval(expr.target(), ctx);
            String elemLlvm = LlvmTypeMapper.map(sliceType.elementType());
            String basePtr = target.operand();
            String startOperand = expr.hasStart()
                    ? opGen.convertValue(eval(expr.start(), ctx), PrimitiveType.ULONG, fn).operand()
                    : "0";
            String endOperand = opGen.convertValue(eval(expr.end(), ctx), PrimitiveType.ULONG, fn).operand();
            String subPtr = fn.nextTemp("slice.ptr");
            String subLen = fn.nextTemp("slice.len");
            fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + startOperand);
            fn.emit(subLen + " = sub i64 " + endOperand + ", " + startOperand);
            String packed = LlvmRuntimeEmitter.packSlice(fn, subPtr, subLen, "slice");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType);
        }

        // Array/Slice/FixedArray slicing arr[a..b] -> Slice<T> (ARC-safe 24-byte view)
        SliceViewSemanticType viewType = (SliceViewSemanticType) resultType;
        String elemLlvm = LlvmTypeMapper.map(viewType.elementType());
        SemanticType targetSemType = exprType(expr.target());
        String basePtr;
        String fullLen;
        String ownerPtr;

        if (targetSemType instanceof FixedArraySemanticType fa) {
            basePtr = isAddressableForCodegen(expr.target())
                    ? emitLValueAddress(expr.target(), ctx)
                    : spillToTempSlot(eval(expr.target(), ctx), fn);
            fullLen = Long.toString(fa.length());
            ownerPtr = "null";
        } else if (targetSemType instanceof SliceViewSemanticType) {
            LlvmValue target = eval(expr.target(), ctx);
            basePtr = fn.nextTemp("sv.base");
            fullLen = fn.nextTemp("sv.flen");
            ownerPtr = fn.nextTemp("sv.own");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + target.operand() + ", 0");
            fn.emit(fullLen + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + target.operand() + ", 1");
            fn.emit(ownerPtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + target.operand() + ", 2");
        } else {
            LlvmValue target = eval(expr.target(), ctx);
            basePtr = fn.nextTemp("sl.base");
            fullLen = fn.nextTemp("sl.flen");
            fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
            fn.emit(fullLen + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 1");
            ownerPtr = basePtr;
        }

        String startOperand = expr.hasStart()
                ? opGen.convertValue(eval(expr.start(), ctx), PrimitiveType.ULONG, fn).operand()
                : "0";
        String endOperand = expr.hasEnd()
                ? opGen.convertValue(eval(expr.end(), ctx), PrimitiveType.ULONG, fn).operand()
                : fullLen;

        // Runtime bounds check: start <= end && end <= fullLen (skipped in unsafe context)
        if (!ctx.inUnsafe && !model.isUnchecked(expr)) {
            String badStart = fn.nextTemp("sl.bs");
            String badEnd = fn.nextTemp("sl.be");
            String oob = fn.nextTemp("sl.is_oob");
            String oobLbl = fn.nextLabel("sl.oob");
            String okLbl = fn.nextLabel("sl.ok");
            fn.emit(badStart + " = icmp ugt i64 " + startOperand + ", " + endOperand);
            fn.emit(badEnd + " = icmp ugt i64 " + endOperand + ", " + fullLen);
            fn.emit(oob + " = or i1 " + badStart + ", " + badEnd);
            fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

            fn.startBlock(oobLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Slice bounds out of range", fn);

            fn.startBlock(okLbl);
        }
        String subPtr = fn.nextTemp("slice.ptr");
        String subLen = fn.nextTemp("slice.len");
        fn.emit(subPtr + " = getelementptr " + elemLlvm + ", ptr " + basePtr + ", i64 " + startOperand);
        fn.emit(subLen + " = sub i64 " + endOperand + ", " + startOperand);
        if (!"null".equals(ownerPtr)) {
            runtime.requireArcRuntime();
            fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + ownerPtr + ")");
        }
        String packed = LlvmRuntimeEmitter.packSliceView(fn, subPtr, subLen, ownerPtr, "sview");
        LlvmValue viewVal = new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, viewType);
        return !"null".equals(ownerPtr) ? arcGen.trackOwnedTemp(viewVal, fn) : viewVal;
    }

    @Override
    public LlvmValue visitNullAssertionExpression(NullAssertionExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();

        LlvmValue val = eval(expr.expression(), ctx);
        String isNull = emitIsNull(val, fn);
        String trapLbl = fn.nextLabel("assert.trap");
        String okLbl = fn.nextLabel("assert.ok");

        fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

        fn.startBlock(trapLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Null assertion '!' failed on null value", fn);

        fn.startBlock(okLbl);
        if (val.semanticType() instanceof OptionalSemanticType(SemanticType inner)) {
            String unwrapped = fn.nextTemp("assert.val");
            fn.emit(unwrapped + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
            return new LlvmValue(LlvmTypeMapper.map(inner), unwrapped, inner);
        }
        return val;
    }

    @Override
    public LlvmValue visitSafetyBlockExpression(SafetyBlockExpression expr, CodegenContext ctx) {
        boolean prevCtxUnsafe = ctx.inUnsafe;
        boolean prevGlobalUnsafe = this.currentlyUnsafe;
        ctx.inUnsafe = expr.isUnsafe();
        this.currentlyUnsafe = expr.isUnsafe();
        try {
            FunctionBuilder fn = ctx.fn();
            SemanticType resultType = exprType(expr);

            if (resultType.isVoid()) {
                arcGen.runInBlockScope(ctx, () -> {
                    for (Statement stmt : expr.statements()) {
                        if (fn.isTerminated()) {
                            break;
                        }
                        stmt.accept(this, ctx);
                    }
                });
                return LlvmValue.VOID;
            }

            String resultLlvmType = LlvmTypeMapper.map(resultType);
            String resultSlot = fn.emitEntryAlloca(resultLlvmType, "sblk.res");
            String mergeLabel = fn.nextLabel("sblk.end");

            String blockMark = arcGen.emitArcMark(fn);
            ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(blockMark));
            ctx.yieldTargets.push(new CodegenContext.YieldTarget(resultSlot, resultType, mergeLabel, ctx.cleanupDepth() - 1));
            try {
                for (Statement stmt : expr.statements()) {
                    if (fn.isTerminated()) {
                        break;
                    }
                    stmt.accept(this, ctx);
                }
                if (!fn.isTerminated()) {
                    arcGen.emitArcUnwindTo(blockMark, fn);
                    fn.emitTerminator("br label %" + mergeLabel);
                }
            } finally {
                ctx.yieldTargets.pop();
                ctx.popCleanup();
            }

            fn.startBlock(mergeLabel);
            LlvmValue loaded = loadSlot(resultSlot, resultType, "sblk.val", fn);
            arcGen.trackOwnedSlotTemp(resultSlot, resultType, fn);
            return loaded;
        } finally {
            ctx.inUnsafe = prevCtxUnsafe;
            this.currentlyUnsafe = prevGlobalUnsafe;
        }
    }

    @Override
    public LlvmValue visitBlockExpression(BlockExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        Optional<SemanticType> emptyTarget = model.getEmptyBraceTarget(expr);
        if (emptyTarget.isPresent()) {
            SemanticType t = emptyTarget.get();
            if (t instanceof DummySemanticType) {
                runtime.requireDummyRuntime();
                String d = fn.nextTemp("dnew");
                fn.emit(d + " = call ptr @" + LlvmRuntimeEmitter.DUMMY_NEW_FN + "()");
                return arcGen.trackOwnedTemp(new LlvmValue("ptr", d, DummySemanticType.INSTANCE), fn);
            }
            if (t instanceof FixedArraySemanticType fa) {
                return new LlvmValue(LlvmTypeMapper.map(fa), "zeroinitializer", fa);
            }
            CompositeSemanticType comp = (CompositeSemanticType) t;
            if (comp.isDummy()) {
                runtime.requireArcRuntime();
                String dropOp = arcGen.getDropFnOperand(comp);
                String heapPtr = fn.nextTemp("dinit.empty");
                fn.emit(heapPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                        + "(i64 " + comp.sizeBytes() + ", ptr " + dropOp + ")");
                ooMeta.ensureVtableDeclared(comp);
                fn.emit("store ptr @" + NameMangler.mangleVtable(comp) + ", ptr " + heapPtr);
                LlvmValue dVal = arcGen.trackOwnedTemp(new LlvmValue("ptr", heapPtr, comp), fn);
                emitDummyFieldInitChain(comp, heapPtr, fn);
                return dVal;
            }
            String slot = fn.emitEntryAlloca(comp.llvmTypeName(), "init.empty");
            fn.emit("store " + comp.llvmTypeName() + " zeroinitializer, ptr " + slot);
            if (comp.hasInstanceFieldInitializers()) {
                emitFieldInitializerCall(comp, slot, fn);
            }
            LlvmValue emptyCompVal = loadSlot(slot, comp, comp.name(), fn);
            arcGen.trackOwnedSlotTemp(slot, comp, fn);
            return emptyCompVal;
        }
        SemanticType resultType = exprType(expr);

        if (resultType.isVoid()) {
            arcGen.runInBlockScope(ctx, () -> emitStatementList(expr.statements(), ctx));
            return LlvmValue.VOID;
        }

        String resLlvm = LlvmTypeMapper.map(resultType);
        String slot = fn.emitEntryAlloca(resLlvm, "yield");
        String mergeLbl = fn.nextLabel("blockexpr.end");

        ctx.yieldTargets.push(new CodegenContext.YieldTarget(slot, resultType, mergeLbl, ctx.cleanupDepth()));
        try {
            arcGen.runInBlockScope(ctx, () -> emitStatementList(expr.statements(), ctx));
            if (!fn.isTerminated()) {
                fn.emitTerminator("br label %" + mergeLbl);
            }
        } finally {
            ctx.yieldTargets.pop();
        }

        fn.startBlock(mergeLbl);
        return arcGen.trackOwnedTemp(loadSlot(slot, resultType, "yield.val", fn), fn);
    }

    @Override
    public LlvmValue visitStackArrayAllocationExpression(StackArrayAllocationExpression expr, CodegenContext ctx) {
        SliceSemanticType sliceType = (SliceSemanticType) exprType(expr);
        return emitStackArrayAllocation(sliceType.elementType(), sliceType, expr.size(), ctx);
    }

    @Override
    public LlvmValue visitNewArrayExpression(NewArrayExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireArcRuntime();
        module.declareExtern("llvm.umul.with.overflow.i64", "declare { i64, i1 } @llvm.umul.with.overflow.i64(i64, i64)");

        SemanticType allocResultType = exprType(expr);
        if (allocResultType instanceof RectangularArraySemanticType rectType) {
            return emitNewRectangularArray(rectType, expr.dimensions(), ctx);
        }
        SliceSemanticType sliceType = (SliceSemanticType) allocResultType;
        long elemSize = model.layout().sizeOf(sliceType.elementType()).orElseThrow();
        LlvmValue size = opGen.convertValue(eval(expr.size(), ctx), PrimitiveType.ULONG, fn);

        String isZero = fn.nextTemp("arr.is0");
        String allocLbl = fn.nextLabel("arr.alloc");
        String oomLbl = fn.nextLabel("arr.oom");
        String doAllocLbl = fn.nextLabel("arr.doalloc");
        String doneLbl = fn.nextLabel("arr.done");
        String startBlock = fn.currentBlock();

        fn.emit(isZero + " = icmp eq i64 " + size.operand() + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + allocLbl);

        fn.startBlock(allocLbl);
        String mulRes = fn.nextTemp("arr.mul");
        String totalBytes = fn.nextTemp("arr.bytes");
        String ovf = fn.nextTemp("arr.ovf");
        fn.emit(mulRes + " = call { i64, i1 } @llvm.umul.with.overflow.i64(i64 " + size.operand() + ", i64 " + elemSize + ")");
        fn.emit(totalBytes + " = extractvalue { i64, i1 } " + mulRes + ", 0");
        fn.emit(ovf + " = extractvalue { i64, i1 } " + mulRes + ", 1");
        fn.emitTerminator("br i1 " + ovf + ", label %" + oomLbl + ", label %" + doAllocLbl);

        fn.startBlock(oomLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ALLOCATION_EXCEPTION, "Array heap allocation size overflow", fn);

        fn.startBlock(doAllocLbl);
        String dropOp = arcGen.getArrayBufferDropFnOperand(sliceType.elementType());
        String allocData = fn.nextTemp("heap.data");
        String arrAllocFn = arcGen.needsArc(sliceType.elementType())
                ? LlvmRuntimeEmitter.ARC_ALLOC_AUX_FN
                : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_AUX_FN;
        fn.emit(allocData + " = call ptr @" + arrAllocFn
                + "(i64 " + totalBytes + ", ptr " + dropOp + ", i64 " + size.operand() + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String dataPtr = fn.nextTemp("arr.ptr");
        fn.emit(dataPtr + " = phi ptr [ null, %" + startBlock + " ], [ " + allocData + ", %" + doAllocLbl + " ]");
        String packed = LlvmRuntimeEmitter.packSlice(fn, dataPtr, size.operand(), "slice");
        return arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType), fn);
    }


    private LlvmValue emitNewRectangularArray(
            RectangularArraySemanticType rectType,
            List<Expression> dimExprs,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        int rank = rectType.rank();
        SemanticType elemType = rectType.elementType();
        long elemSize = model.layout().sizeOf(elemType).orElseThrow();
        String rectLlvm = LlvmTypeMapper.map(rectType);
        String dimsArrTy = "[" + rank + " x i64]";

        List<String> dimOps = new ArrayList<>(rank);
        for (Expression dExpr : dimExprs) {
            LlvmValue dv = opGen.convertValue(eval(dExpr, ctx), PrimitiveType.ULONG, fn);
            dimOps.add(dv.operand());
        }

        String oomLbl = fn.nextLabel("rarr.oom");
        String totalElems = dimOps.getFirst();
        for (int k = 1; k < rank; k++) {
            String mulRes = fn.nextTemp("rarr.dmul" + k);
            String nextProd = fn.nextTemp("rarr.dprod" + k);
            String ovf = fn.nextTemp("rarr.dovf" + k);
            String okLbl = fn.nextLabel("rarr.dok" + k);
            fn.emit(mulRes + " = call { i64, i1 } @llvm.umul.with.overflow.i64(i64 " + totalElems + ", i64 " + dimOps.get(k) + ")");
            fn.emit(nextProd + " = extractvalue { i64, i1 } " + mulRes + ", 0");
            fn.emit(ovf + " = extractvalue { i64, i1 } " + mulRes + ", 1");
            fn.emitTerminator("br i1 " + ovf + ", label %" + oomLbl + ", label %" + okLbl);
            fn.startBlock(okLbl);
            totalElems = nextProd;
        }

        String isZero = fn.nextTemp("rarr.is0");
        String allocLbl = fn.nextLabel("rarr.alloc");
        String doAllocLbl = fn.nextLabel("rarr.doalloc");
        String doneLbl = fn.nextLabel("rarr.done");
        String zeroCheckBlk = fn.currentBlock();

        fn.emit(isZero + " = icmp eq i64 " + totalElems + ", 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + doneLbl + ", label %" + allocLbl);

        fn.startBlock(allocLbl);
        String bMulRes = fn.nextTemp("rarr.bmul");
        String totalBytes = fn.nextTemp("rarr.bytes");
        String bOvf = fn.nextTemp("rarr.bovf");
        fn.emit(bMulRes + " = call { i64, i1 } @llvm.umul.with.overflow.i64(i64 " + totalElems + ", i64 " + elemSize + ")");
        fn.emit(totalBytes + " = extractvalue { i64, i1 } " + bMulRes + ", 0");
        fn.emit(bOvf + " = extractvalue { i64, i1 } " + bMulRes + ", 1");
        fn.emitTerminator("br i1 " + bOvf + ", label %" + oomLbl + ", label %" + doAllocLbl);

        fn.startBlock(oomLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ALLOCATION_EXCEPTION, "Rectangular array heap allocation size overflow", fn);

        fn.startBlock(doAllocLbl);
        String dropOp = arcGen.getArrayBufferDropFnOperand(elemType);
        String allocData = fn.nextTemp("rarr.data");
        String arrAllocFn = arcGen.needsArc(elemType)
                ? LlvmRuntimeEmitter.ARC_ALLOC_AUX_FN
                : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_AUX_FN;
        fn.emit(allocData + " = call ptr @" + arrAllocFn
                + "(i64 " + totalBytes + ", ptr " + dropOp + ", i64 " + totalElems + ")");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String dataPtr = fn.nextTemp("rarr.ptr");
        fn.emit(dataPtr + " = phi ptr [ null, %" + zeroCheckBlk + " ], [ " + allocData + ", %" + doAllocLbl + " ]");

        String dimsAgg = "undef";
        for (int k = 0; k < rank; k++) {
            String nxt = fn.nextTemp("rarr.da" + k);
            fn.emit(nxt + " = insertvalue " + dimsArrTy + " " + dimsAgg + ", i64 " + dimOps.get(k) + ", " + k);
            dimsAgg = nxt;
        }
        String r0 = fn.nextTemp("rarr.v0");
        String r1 = fn.nextTemp("rarr.v1");
        fn.emit(r0 + " = insertvalue " + rectLlvm + " undef, ptr " + dataPtr + ", 0");
        fn.emit(r1 + " = insertvalue " + rectLlvm + " " + r0 + ", " + dimsArrTy + " " + dimsAgg + ", 1");
        return arcGen.trackOwnedTemp(new LlvmValue(rectLlvm, r1, rectType), fn);
    }

    @Override
    public LlvmValue visitCastExpression(CastExpression expr, CodegenContext ctx) {
        Optional<CallExpression> reinterpreted = model.getReinterpretedCastCall(expr);
        if (reinterpreted.isPresent()) {
            return visitCallExpression(reinterpreted.get(), ctx);
        }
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
                    yield dummyGen.emitUnboxDynamicValue(src, targetType, true, fn);
                }

                yield opGen.emitPolymorphicOrRefCast(src, targetType, fn);
            }
            case WIDEN_INT, NARROW_INT, INT_SIGN_REINTERPRET, INT_TO_FLOAT, FLOAT_TO_INT,
                 WIDEN_FLOAT, NARROW_FLOAT, CHAR_TO_INT, INT_TO_CHAR ->
                    opGen.convertValue(src, targetType, fn);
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
                boolean isView = targetType instanceof SliceViewSemanticType;
                SemanticType srcElem = isView
                        ? ((SliceViewSemanticType) src.semanticType()).elementType()
                        : ((SliceSemanticType) src.semanticType()).elementType();
                SemanticType dstElem = isView
                        ? ((SliceViewSemanticType) targetType).elementType()
                        : ((SliceSemanticType) targetType).elementType();
                long srcElemSize = model.layout().sizeOf(srcElem).orElseThrow();
                long dstElemSize = model.layout().sizeOf(dstElem).orElseThrow();
                String containerLlvm = isView ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE : LlvmTypeMapper.SLICE_LLVM_TYPE;

                String basePtr = fn.nextTemp("reint.ptr");
                String oldLen = fn.nextTemp("reint.oldlen");
                String byteLen = fn.nextTemp("reint.bytes");
                String newLen = fn.nextTemp("reint.newlen");

                fn.emit(basePtr + " = extractvalue " + containerLlvm + " " + src.operand() + ", 0");
                fn.emit(oldLen + " = extractvalue " + containerLlvm + " " + src.operand() + ", 1");
                fn.emit(byteLen + " = mul i64 " + oldLen + ", " + srcElemSize);
                fn.emit(newLen + " = udiv i64 " + byteLen + ", " + dstElemSize);
                if (isView) {
                    String owner = fn.nextTemp("reint.own");
                    fn.emit(owner + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + src.operand() + ", 2");
                    String packed = LlvmRuntimeEmitter.packSliceView(fn, basePtr, newLen, owner, "reint");
                    yield new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, targetType);
                }
                String packed = LlvmRuntimeEmitter.packSlice(fn, basePtr, newLen, "reint");
                yield new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, targetType);
            }
        };
    }

    @Override
    public LlvmValue visitTypeOfExpression(TypeOfExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticModel.TypeOfPlan plan = model.getTypeOfPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing TypeOfPlan at " + expr.pos())
        );
        if (!plan.isDynamicRuntimeLookup()) {
            if (plan.dynamicExpression() != null) {
                eval(plan.dynamicExpression(), ctx);
            }
            String tiPtr = ooMeta.ensureAnyTypeInfoPtr(plan.staticType());
            return new LlvmValue("ptr", tiPtr, TypeSemanticType.INSTANCE);
        }

        LlvmValue val = eval(plan.dynamicExpression(), ctx);
        SemanticType st = val.semanticType();
        if (st instanceof CompositeSemanticType ic && ic.isInterface()) {
            String itPtr = fn.nextTemp("to.it");
            String isNull = fn.nextTemp("to.inull");
            String nullLbl = fn.nextLabel("to.inull");
            String okLbl = fn.nextLabel("to.iok");
            fn.emit(itPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + itPtr + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + okLbl);

            fn.startBlock(nullLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot evaluate 'typeof' on null reference", fn);

            fn.startBlock(okLbl);
            String ti = fn.nextTemp("to.ti");
            fn.emit(ti + " = load ptr, ptr " + itPtr);
            return new LlvmValue("ptr", ti, TypeSemanticType.INSTANCE);
        }

        String isNull = fn.nextTemp("to.null");
        String nullLbl = fn.nextLabel("to.null");
        String okLbl = fn.nextLabel("to.ok");
        fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
        fn.emitTerminator("br i1 " + isNull + ", label %" + nullLbl + ", label %" + okLbl);

        fn.startBlock(nullLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot evaluate 'typeof' on null reference", fn);

        fn.startBlock(okLbl);
        String vt = fn.nextTemp("to.vt");
        String ti = fn.nextTemp("to.ti");
        fn.emit(vt + " = load ptr, ptr " + val.operand());
        fn.emit(ti + " = load ptr, ptr " + vt);
        return new LlvmValue("ptr", ti, TypeSemanticType.INSTANCE);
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
        emitTraceLineUpdate(expr.pos(), ctx);
        runtime.requireArcRuntime();

        SemanticType resultType = exprType(expr);
        if (resultType instanceof CompositeSemanticType cls && cls.isClass()) {
            String dropOp = arcGen.getDropFnOperand(cls);
            String ptr = fn.nextTemp("new.cls");
            fn.emit(ptr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                    + "(i64 " + cls.sizeBytes() + ", ptr " + dropOp + ")");
            ooMeta.ensureVtableDeclared(cls);
            fn.emit("store ptr @" + NameMangler.mangleVtable(cls) + ", ptr " + ptr);
            LlvmValue objVal = arcGen.trackOwnedTemp(new LlvmValue("ptr", ptr, cls), fn);

            Optional<FunctionSymbol> ctorOpt = model.getResolvedConstructor(expr);
            if (ctorOpt.isPresent()) {
                List<LlvmValue> args = evalArgsForSignature(expr.arguments(), ctorOpt.get().signature(), ctx);
                emitInstanceMethodCall(cls, ctorOpt.get(), ptr, args, null, fn);
            } else {
                emitImplicitSuperChainInit(cls, ptr, fn);
            }
            return objVal;
        }

        ManagedRefSemanticType refType = (ManagedRefSemanticType) resultType;
        CompositeSemanticType composite = (CompositeSemanticType) refType.target();
        String dropOp = arcGen.getDropFnOperand(composite);
        String ptr = fn.nextTemp("new.obj");
        fn.emit(ptr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_FN
                + "(i64 " + composite.sizeBytes() + ", ptr " + dropOp + ")");
        LlvmValue refVal = arcGen.trackOwnedTemp(new LlvmValue("ptr", ptr, refType), fn);
        emitValueObjectConstruction(expr, composite, expr.arguments(), ptr, ctx);
        return refVal;
    }

    @Override
    public LlvmValue visitNewBraceExpression(NewBraceExpression expr, CodegenContext ctx) {
        return dummyGen.emitNewBraceExpression(expr, ctx);
    }

    @Override
    public LlvmValue visitNewValueExpression(NewValueExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireArcRuntime();
        ManagedRefSemanticType refType = (ManagedRefSemanticType) exprType(expr);
        SemanticType innerType = refType.target();
        LlvmValue val = evalConverted(expr.value(), innerType, ctx);
        long sizeBytes = model.layout().sizeOf(innerType).orElseThrow();
        String dropOp = arcGen.needsArc(innerType) ? arcGen.getSlotReleaseFnOperand(innerType, false) : "null";
        String ptr = fn.nextTemp("new.val");
        fn.emit(ptr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                + "(i64 " + sizeBytes + ", ptr " + dropOp + ")");
        arcGen.emitRetainValue(val, fn);
        emitStore(LlvmTypeMapper.map(innerType), val.operand(), ptr, isPackedValueType(innerType), fn);
        return arcGen.trackOwnedTemp(new LlvmValue("ptr", ptr, refType), fn);
    }

    @Override
    public LlvmValue visitAsmExpression(AsmExpression expr, CodegenContext ctx) {
        return asmGen.emitAsm(expr, ctx);
    }

    @Override
    public LlvmValue visitLambdaExpression(LambdaExpression expr, CodegenContext ctx) {
        SemanticModel.LambdaPlan plan = model.getLambdaPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing LambdaPlan at " + expr.pos())
        );
        if (plan.isAsync()) {
            return asyncGen.emitAsyncLambdaExpression(expr, plan, ctx);
        }
        String id = plan.uniqueId();
        String modPrefix = model.moduleId().manglePrefix();
        String lambdaFnName = "__mar_lambda_" + modPrefix + id;
        FunctionSemanticType sig = plan.signature();
        String retLlvm = LlvmTypeMapper.map(sig.returnType());

        List<VariableSymbol> captures = plan.capturedVariables();
        boolean hasCaptures = plan.hasCaptures();
        String envStructName = "%__mar_closure_" + modPrefix + id;
        String dropFnName = "__mar_drop_closure_" + modPrefix + id;
        boolean needDropFn = false;

        // 1. If capturing, define closure env struct type and its ARC drop function
        if (hasCaptures) {
            runtime.requireArcRuntime();
            List<String> envFieldTypes = new ArrayList<>();
            if (plan.capturesThis()) {
                envFieldTypes.add(plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
                if (plan.capturedThisOwner().isReferenceType()) {
                    needDropFn = true;
                }
            }
            for (VariableSymbol cap : captures) {
                if (model.isBoxedCaptureVariable(cap)) {
                    envFieldTypes.add("ptr");
                    needDropFn = true;
                } else {
                    envFieldTypes.add(LlvmTypeMapper.map(cap.type()));
                    if (arcGen.needsArc(cap.type())) {
                        needDropFn = true;
                    }
                }
            }
            module.addTypeDefinition(envStructName + " = type { " + String.join(", ", envFieldTypes) + " }");

            if (needDropFn) {
                FunctionBuilder dropFn = new FunctionBuilder("define internal void @" + dropFnName + "(ptr %env)");
                int fIdx = 0;
                if (plan.capturesThis()) {
                    if (plan.capturedThisOwner().isReferenceType()) {
                        String fp = dropFn.nextTemp("dt.p");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        String relOp = arcGen.getSlotReleaseFnOperand(plan.capturedThisOwner(), false);
                        dropFn.emit("call void " + relOp + "(ptr " + fp + ")");
                    }
                    fIdx++;
                }
                for (VariableSymbol cap : captures) {
                    boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
                    if (model.isBoxedCaptureVariable(cap)) {
                        String fp = dropFn.nextTemp("dc.p");
                        String cell = dropFn.nextTemp("dc.c");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        dropFn.emit(cell + " = load ptr, ptr " + fp);
                        dropFn.emit("store ptr null, ptr " + fp);
                        dropFn.emit("call void @" + LlvmRuntimeEmitter.ARC_RELEASE_FN + "(ptr " + cell + ")");
                    } else if (arcGen.needsArc(cap.type())) {
                        String fp = dropFn.nextTemp("dv.p");
                        dropFn.emit(fp + " = getelementptr " + envStructName + ", ptr %env, i32 0, i32 " + fIdx);
                        String relOp = arcGen.getSlotReleaseFnOperand(cap.type(), isWeakCap);
                        dropFn.emit("call void " + relOp + "(ptr " + fp + ")");
                    }
                    fIdx++;
                }
                dropFn.emitTerminator("ret void");
                module.addFunction(dropFn);
            }
        }

        // 2. Emit the lambda body as an internal LLVM function
        StringBuilder paramHeader = new StringBuilder();
        if (plan.isDelegate()) {
            paramHeader.append("ptr %__env");
        }
        List<VariableSymbol> paramSyms = plan.parameterSymbols();
        List<String> paramArgNames = new ArrayList<>(paramSyms.size());
        for (int i = 0; i < paramSyms.size(); i++) {
            VariableSymbol ps = paramSyms.get(i);
            String pLlvm = LlvmTypeMapper.map(ps.type());
            String argName = "%larg." + sanitizeHint(ps.name()) + "." + i;
            if (!paramHeader.isEmpty()) {
                paramHeader.append(", ");
            }
            paramHeader.append(pLlvm).append(' ').append(argName);
            paramArgNames.add(argName);
        }

        boolean hasTry = expr.isBlockBody()
                ? LlvmExceptionCodegen.containsTryStatement(expr.blockBody())
                : LlvmExceptionCodegen.containsTryExpression(expr.expressionBody());
        FunctionBuilder lfn = new FunctionBuilder(
                buildFunctionHeader(retLlvm, lambdaFnName, paramHeader.toString(), true, false, false, hasTry)
        );

        String lambdaThis = null;
        int envIdx = 0;
        if (plan.capturesThis()) {
            String tp = lfn.nextTemp("lthis.p");
            String tv = lfn.nextTemp("lthis");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            lfn.emit(tp + " = getelementptr " + envStructName + ", ptr %__env, i32 0, i32 " + envIdx);
            lfn.emit(tv + " = load " + thisLlvm + ", ptr " + tp);
            lambdaThis = tv;
            envIdx++;
        }

        Map<VariableSymbol, String> lambdaLocals = new IdentityHashMap<>();
        CodegenContext lambdaCtx = new CodegenContext(
                lfn, lambdaLocals, sig.returnType(), lambdaThis,
                plan.capturedThisOwner(), plan.capturedThisIsEnumStorage()
        );
        for (VariableSymbol cap : captures) {
            String fp = lfn.nextTemp("cap." + sanitizeHint(cap.name()));
            lfn.emit(fp + " = getelementptr " + envStructName + ", ptr %__env, i32 0, i32 " + envIdx);
            if (model.isBoxedCaptureVariable(cap)) {
                lambdaCtx.boxedLocalPtrSlots.put(cap, fp);
            } else {
                lambdaLocals.put(cap, fp);
            }
            envIdx++;
        }

        String lArcMark = arcGen.initFunctionEntryArcMark(lfn);
        lambdaCtx.hasFunctionArcMark = true;
        lambdaCtx.pushCleanup(new CodegenContext.ArcScopeCleanup(lArcMark));
        String lambdaTraceName = (plan.capturedThisOwner() != null)
                ? (plan.capturedThisOwner().name() + ".<lambda>")
                : "<lambda>";
        ModuleId lambdaMod = (plan.capturedThisOwner() != null && plan.capturedThisOwner().ownerModule() != null)
                ? plan.capturedThisOwner().ownerModule()
                : model.moduleId();
        emitTraceFrameEntry(lambdaTraceName, expr.pos(), lambdaMod, lambdaCtx);
        boolean prevUnsafe = this.currentlyUnsafe;
        lambdaCtx.inUnsafe = false;
        this.currentlyUnsafe = false;
        try {
            for (int i = 0; i < paramSyms.size(); i++) {
                VariableSymbol ps = paramSyms.get(i);
                String pLlvm = LlvmTypeMapper.map(ps.type());
                if (model.isBoxedCaptureVariable(ps)) {
                    runtime.requireArcRuntime();
                    String cellPtrSlot = lfn.emitEntryAlloca("ptr", sanitizeHint(ps.name()) + ".cell");
                    long cellSize = Math.max(1L, model.layout().sizeOf(ps.type()).orElse(8L));
                    String cellDrop = arcGen.needsArc(ps.type()) ? arcGen.getSlotReleaseFnOperand(ps.type(), false) : "null";
                    String cellPtr = lfn.nextTemp(sanitizeHint(ps.name()) + ".box");
                    lfn.emit(cellPtr + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                            + "(i64 " + cellSize + ", ptr " + cellDrop + ")");
                    arcGen.emitRetainValue(paramArgNames.get(i), ps.type(), false, lfn);
                    emitStore(pLlvm, paramArgNames.get(i), cellPtr, isPackedValueType(ps.type()), lfn);
                    lfn.emit("store ptr " + cellPtr + ", ptr " + cellPtrSlot);
                    arcGen.registerSlotCleanup(cellPtrSlot, ObjectSemanticType.INSTANCE, false, lfn);
                    lambdaCtx.boxedLocalPtrSlots.put(ps, cellPtrSlot);
                } else {
                    String slot = lfn.emitEntryAlloca(pLlvm, sanitizeHint(ps.name()));
                    arcGen.emitRetainValue(paramArgNames.get(i), ps.type(), false, lfn);
                    lfn.emit("store " + pLlvm + " " + paramArgNames.get(i) + ", ptr " + slot);
                    arcGen.registerSlotCleanup(slot, ps.type(), false, lfn);
                    lambdaLocals.put(ps, slot);
                }
            }

            if (!expr.isBlockBody()) {
                if (sig.returnType().isVoid()) {
                    arcGen.runInTempScope(lambdaCtx, () -> eval(expr.expressionBody(), lambdaCtx));
                    if (!lfn.isTerminated()) {
                        excGen.unwindCleanupsTo(0, lambdaCtx);
                        if (!lfn.isTerminated()) {
                            lfn.emitTerminator("ret void");
                        }
                    }
                } else {
                    LlvmValue retVal = arcGen.evalInTempScopeAndRetain(
                            lambdaCtx, sig.returnType(), false,
                            () -> evalConverted(expr.expressionBody(), sig.returnType(), lambdaCtx)
                    );
                    if (!lfn.isTerminated()) {
                        excGen.unwindCleanupsTo(0, lambdaCtx);
                        if (!lfn.isTerminated()) {
                            lfn.emitTerminator("ret " + retVal.typed());
                        }
                    }
                }
            } else {
                for (Statement stmt : expr.blockBody().statements()) {
                    if (lfn.isTerminated()) {
                        break;
                    }
                    stmt.accept(this, lambdaCtx);
                }
                if (!lfn.isTerminated()) {
                    if (sig.returnType().isVoid()) {
                        excGen.unwindCleanupsTo(0, lambdaCtx);
                        if (!lfn.isTerminated()) {
                            lfn.emitTerminator("ret void");
                        }
                    } else {
                        lfn.emitTerminator("unreachable");
                    }
                }
            }
        } finally {
            lambdaCtx.inUnsafe = false;
            this.currentlyUnsafe = prevUnsafe;
            lambdaCtx.popCleanup();
        }
        module.addFunction(lfn);

        // 3. Produce the runtime value at the lambda creation site
        FunctionBuilder fn = ctx.fn();
        if (!plan.isDelegate()) {
            return new LlvmValue("ptr", "@" + lambdaFnName, sig);
        }

        String szPtr = fn.nextTemp("cl.szp");
        String sz = fn.nextTemp("cl.sz");
        String envPtr = fn.nextTemp("cl.env");
        fn.emit(szPtr + " = getelementptr " + envStructName + ", ptr null, i32 1");
        fn.emit(sz + " = ptrtoint ptr " + szPtr + " to i64");
        String dropOp = needDropFn ? ("@" + dropFnName) : "null";
        String envAllocFn = needDropFn
                ? LlvmRuntimeEmitter.ARC_ALLOC_FN
                : LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN;
        fn.emit(envPtr + " = call ptr @" + envAllocFn + "(i64 " + sz + ", ptr " + dropOp + ")");

        int storeIdx = 0;
        if (plan.capturesThis()) {
            String fp = fn.nextTemp("cl.thp");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            fn.emit(fp + " = getelementptr " + envStructName + ", ptr " + envPtr + ", i32 0, i32 " + storeIdx);
            if (plan.capturedThisOwner().isReferenceType()) {
                arcGen.emitRetainValue(ctx.thisPtr, plan.capturedThisOwner(), false, fn);
            }
            fn.emit("store " + thisLlvm + " " + ctx.thisPtr + ", ptr " + fp);
            storeIdx++;
        }
        for (VariableSymbol cap : captures) {
            String fp = fn.nextTemp("cl.fp");
            fn.emit(fp + " = getelementptr " + envStructName + ", ptr " + envPtr + ", i32 0, i32 " + storeIdx);
            boolean isWeakCap = cap.modifiers().contains(TokenType.KW_WEAK);
            if (model.isBoxedCaptureVariable(cap)) {
                String srcCellSlot = ctx.boxedLocalPtrSlots.get(cap);
                String cellPtr = fn.nextTemp("cl.cell");
                fn.emit(cellPtr + " = load ptr, ptr " + srcCellSlot);
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + cellPtr + ")");
                fn.emit("store ptr " + cellPtr + ", ptr " + fp);
            } else {
                String srcAddr = resolveVariableAddress(cap, ctx);
                LlvmValue val = arcGen.emitLoadSlot(srcAddr, cap.type(), cap.name(), false, isWeakCap, false, fn);
                arcGen.emitRetainValue(val.operand(), cap.type(), isWeakCap, fn);
                emitStore(val.llvmType(), val.operand(), fp, isPackedValueType(cap.type()), fn);
            }
            storeIdx++;
        }

        SemanticType delType = new ManagedRefSemanticType(sig);
        LlvmValue packedDel = new LlvmValue(
                LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                LlvmRuntimeEmitter.packDelegate(fn, "@" + lambdaFnName, envPtr, "lam"),
                delType
        );
        return arcGen.trackOwnedTemp(packedDel, fn);
    }

    @Override
    public LlvmValue visitAwaitExpression(AwaitExpression expr, CodegenContext ctx) {
        return asyncGen.emitAwaitExpression(expr, ctx);
    }

    @Override
    public LlvmValue visitAsyncBlockExpression(AsyncBlockExpression expr, CodegenContext ctx) {
        return asyncGen.emitAsyncBlockExpression(expr, ctx);
    }

    @Override
    public LlvmValue visitSwapExpression(SwapExpression expr, CodegenContext ctx) {
        SemanticModel.SwapPlan plan = model.getSwapPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing SwapPlan at " + expr.pos())
        );
        runtime.requireSwapRuntime();
        runtime.requireExceptionRuntime();
        runtime.requireArcRuntime();
        runtime.declareOoTypes();
        requireBuiltinType(BuiltinTypes.RUNNABLE);
        requireBuiltinType(BuiltinTypes.EXECUTOR);
        requireBuiltinType(BuiltinTypes.THROWABLE);
        ooMeta.ensureIfaceIdDeclared(BuiltinTypes.RUNNABLE);

        String id = plan.uniqueId();
        String modPrefix = model.moduleId().manglePrefix();
        String frameTypeName = "%__mar_swap_frame_" + modPrefix + id;
        String thunkFnName = "__mar_swap_run_" + modPrefix + id;
        String tiRaw = "__mar_ti_swap_" + modPrefix + id;
        String entriesRaw = "__mar_ifentries_swap_" + modPrefix + id;
        String itableRaw = "__mar_itable_swap_" + modPrefix + id;

        SemanticType resultType = plan.resultType();
        boolean hasResult = !resultType.isVoid();
        String retLlvm = hasResult ? LlvmTypeMapper.map(resultType) : null;

        // 1. Build %__mar_swap_frame = { %__mar_swap_sync, ptr ex, [retLlvm res,] [thisPtr,] ptr cap0, ... }
        List<String> frameFields = new ArrayList<>();
        frameFields.add(LlvmRuntimeEmitter.SWAP_SYNC_LLVM_TYPE); // 0: sync
        frameFields.add("ptr");                                  // 1: exception (Throwable*, +1 owned)
        int resultFieldIdx = -1;
        if (hasResult) {
            resultFieldIdx = frameFields.size();
            frameFields.add(retLlvm);                            // 2: result (+1 owned if ARC)
        }
        int thisFieldIdx = -1;
        if (plan.capturesThis()) {
            thisFieldIdx = frameFields.size();
            frameFields.add(plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
        }
        int capStartIdx = frameFields.size();
        List<VariableSymbol> captures = plan.capturedVariables();
        for (int i = 0; i < captures.size(); i++) {
            frameFields.add("ptr");
        }
        module.addTypeDefinition(frameTypeName + " = type { " + String.join(", ", frameFields) + " }");

        // 2. Emit Runnable itable & TypeInfo for this swap thunk (zero-malloc stack Runnable!)
        StringGlobal nameStr = module.internString("SwapTask$" + id);
        module.addGlobalDefinition(
                "@" + itableRaw + " = internal constant [3 x ptr] [ ptr @" + tiRaw
                        + ", ptr @" + thunkFnName + ", ptr @" + thunkFnName + " ]"
        );
        module.addGlobalDefinition(
                "@" + entriesRaw + " = internal constant [1 x " + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + "] [ "
                        + LlvmTypeMapper.IFACE_ENTRY_LLVM_TYPE + " { ptr @" + NameMangler.mangleIfaceId(BuiltinTypes.RUNNABLE)
                        + ", ptr @" + itableRaw + " } ]"
        );
        module.addGlobalDefinition(
                "@" + tiRaw + " = internal constant " + LlvmTypeMapper.TYPEINFO_LLVM_TYPE
                        + " { ptr " + nameStr.globalName()
                        + ", ptr null, i64 1, ptr @" + entriesRaw + ", i64 0, ptr null }"
        );

        // 3. Emit the swap thunk function (runs on Executor thread with full acquire/release barriers & exception capture)
        FunctionBuilder sfn = new FunctionBuilder(
                buildFunctionHeader("void", thunkFnName, "ptr %__frame", true, false, false, true)
        );
        // Acquire barrier paired with caller's release barrier before executor.execute(task)
        sfn.emit("fence acquire");

        String swapThis = null;
        if (plan.capturesThis()) {
            String tp = sfn.nextTemp("sw.thisp");
            String tv = sfn.nextTemp("sw.this");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            sfn.emit(tp + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + thisFieldIdx);
            sfn.emit(tv + " = load " + thisLlvm + ", ptr " + tp);
            swapThis = tv;
        }

        Map<VariableSymbol, String> swapLocals = new IdentityHashMap<>();
        CodegenContext swapCtx = new CodegenContext(
                sfn, swapLocals, PrimitiveType.VOID, swapThis,
                plan.capturedThisOwner(), plan.capturedThisIsEnumStorage()
        );
        for (int i = 0; i < captures.size(); i++) {
            VariableSymbol cap = captures.get(i);
            String fp = sfn.nextTemp("sw.capp." + i);
            String ptrVal = sfn.nextTemp("sw.cap." + sanitizeHint(cap.name()));
            sfn.emit(fp + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + (capStartIdx + i));
            sfn.emit(ptrVal + " = load ptr, ptr " + fp);
            if (model.isBoxedCaptureVariable(cap)) {
                swapCtx.boxedLocalPtrSlots.put(cap, ptrVal);
            } else {
                swapLocals.put(cap, ptrVal);
            }
        }

        String swapArcMark = arcGen.initFunctionEntryArcMark(sfn);
        swapCtx.hasFunctionArcMark = true;
        swapCtx.pushCleanup(new CodegenContext.ArcScopeCleanup(swapArcMark));

        String exFrame = sfn.emitEntryAlloca(LlvmRuntimeEmitter.EX_FRAME_LLVM_TYPE, "sw.exframe");
        sfn.emit("call void @" + LlvmRuntimeEmitter.EX_PUSH_FN + "(ptr " + exFrame + ")");
        String sj = sfn.nextTemp("sw.sj");
        runtime.emitSetjmpCall(sj, exFrame, sfn);
        String isCaught = sfn.nextTemp("sw.caught");
        String bodyLbl = sfn.nextLabel("sw.body");
        String catchLbl = sfn.nextLabel("sw.catch");
        String signalLbl = sfn.nextLabel("sw.signal");
        sfn.emit(isCaught + " = icmp ne i32 " + sj + ", 0");
        sfn.emitTerminator("br i1 " + isCaught + ", label %" + catchLbl + ", label %" + bodyLbl);

        sfn.startBlock(bodyLbl);
        boolean prevUnsafe = this.currentlyUnsafe;
        swapCtx.inUnsafe = false;
        this.currentlyUnsafe = false;
        try {
            if (expr.isArrowExpression()) {
                if (!hasResult) {
                    arcGen.runInTempScope(swapCtx, () -> eval(expr.arrowExpression(), swapCtx));
                } else {
                    LlvmValue val = arcGen.evalInTempScopeAndRetain(
                            swapCtx, resultType, false,
                            () -> evalConverted(expr.arrowExpression(), resultType, swapCtx)
                    );
                    if (!sfn.isTerminated()) {
                        String resPtr = sfn.nextTemp("sw.resp");
                        sfn.emit(resPtr + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + resultFieldIdx);
                        emitStore(retLlvm, val.operand(), resPtr, isPackedValueType(resultType), sfn);
                    }
                }
            } else if (!hasResult) {
                arcGen.runInBlockScope(swapCtx, () -> {
                    if (expr.body() instanceof BlockStatement bs) {
                        emitStatementList(bs.statements(), swapCtx);
                    } else {
                        expr.body().accept(this, swapCtx);
                    }
                });
            } else {
                String resPtr = sfn.nextTemp("sw.resp");
                sfn.emit(resPtr + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 " + resultFieldIdx);
                String yieldMergeLbl = sfn.nextLabel("sw.ymerge");
                String blockMark = arcGen.emitArcMark(sfn);
                swapCtx.pushCleanup(new CodegenContext.ArcScopeCleanup(blockMark));
                swapCtx.yieldTargets.push(new CodegenContext.YieldTarget(resPtr, resultType, yieldMergeLbl, swapCtx.cleanupDepth() - 1));
                try {
                    if (expr.body() instanceof BlockStatement bs) {
                        emitStatementList(bs.statements(), swapCtx);
                    } else {
                        expr.body().accept(this, swapCtx);
                    }
                    if (!sfn.isTerminated()) {
                        arcGen.emitArcUnwindTo(blockMark, sfn);
                        sfn.emitTerminator("br label %" + yieldMergeLbl);
                    }
                } finally {
                    swapCtx.yieldTargets.pop();
                    swapCtx.popCleanup();
                }
                sfn.startBlock(yieldMergeLbl);
            }
            if (!sfn.isTerminated()) {
                sfn.emit("call void @" + LlvmRuntimeEmitter.EX_POP_FN + "(ptr " + exFrame + ")");
                arcGen.emitArcUnwindTo(swapArcMark, sfn);
                sfn.emitTerminator("br label %" + signalLbl);
            }
        } finally {
            swapCtx.inUnsafe = false;
            this.currentlyUnsafe = prevUnsafe;
            swapCtx.popCleanup();
        }

        // Exception caught on worker thread: transfer +1 Throwable ownership into frame.exception
        sfn.startBlock(catchLbl);
        String caughtEx = sfn.nextTemp("sw.ex");
        String exFieldPtr = sfn.nextTemp("sw.exp");
        sfn.emit(caughtEx + " = load ptr, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        sfn.emit("store ptr null, ptr @" + LlvmRuntimeEmitter.EX_CURRENT_GLOBAL);
        sfn.emit(exFieldPtr + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 1");
        sfn.emit("store ptr " + caughtEx + ", ptr " + exFieldPtr);
        sfn.emitTerminator("br label %" + signalLbl);

        // Signal completion with full release barrier (wakes caller if waiting)
        sfn.startBlock(signalLbl);
        String syncFieldPtr = sfn.nextTemp("sw.syncp");
        sfn.emit(syncFieldPtr + " = getelementptr " + frameTypeName + ", ptr %__frame, i32 0, i32 0");
        sfn.emit("call void @" + LlvmRuntimeEmitter.SWAP_SIGNAL_FN + "(ptr " + syncFieldPtr + ")");
        sfn.emitTerminator("ret void");
        module.addFunction(sfn);

        // 4. Caller side: evaluate Executor, initialize stack frame, call execute(task), wait, rethrow or return result
        FunctionBuilder fn = ctx.fn();
        LlvmValue execVal = evalConverted(expr.executor(), BuiltinTypes.EXECUTOR, ctx);

        String framePtr = fn.emitEntryAlloca(frameTypeName, "swap.frame");
        fn.emit("store " + frameTypeName + " zeroinitializer, ptr " + framePtr);

        if (plan.capturesThis()) {
            String tp = fn.nextTemp("sw.init.this");
            String thisLlvm = plan.capturedThisOwner().isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr";
            fn.emit(tp + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 " + thisFieldIdx);
            fn.emit("store " + thisLlvm + " " + ctx.thisPtr + ", ptr " + tp);
        }
        for (int i = 0; i < captures.size(); i++) {
            VariableSymbol cap = captures.get(i);
            String fp = fn.nextTemp("sw.init.cap");
            fn.emit(fp + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 " + (capStartIdx + i));
            String capPtr = model.isBoxedCaptureVariable(cap)
                    ? ctx.boxedLocalPtrSlots.get(cap)
                    : resolveVariableAddress(cap, ctx);
            fn.emit("store ptr " + capPtr + ", ptr " + fp);
        }

        LlvmValue runnableVal = new LlvmValue(
                LlvmTypeMapper.IFACE_LLVM_TYPE,
                LlvmRuntimeEmitter.packInterface(fn, framePtr, "@" + itableRaw, "sw.task"),
                BuiltinTypes.RUNNABLE
        );

        // Release barrier before handing frame to Executor (pairs with thunk's fence acquire)
        fn.emit("fence release");
        emitInterfaceMethodCall(
                BuiltinTypes.EXECUTOR,
                BuiltinTypes.EXECUTOR_EXECUTE,
                execVal,
                List.of(runnableVal),
                null,
                fn
        );

        // Wait for completion (fast path: zero sleep & zero deadlock if already DONE!)
        String callerSyncPtr = fn.nextTemp("sw.csync");
        fn.emit(callerSyncPtr + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 0");
        fn.emit("call void @" + LlvmRuntimeEmitter.SWAP_WAIT_FN + "(ptr " + callerSyncPtr + ")");

        // Check for propagated exception from Executor thread
        String callerExPtr = fn.nextTemp("sw.cexp");
        String callerEx = fn.nextTemp("sw.cex");
        String hasEx = fn.nextTemp("sw.hasex");
        String rethrowLbl = fn.nextLabel("sw.rethrow");
        String okLbl = fn.nextLabel("sw.ok");
        fn.emit(callerExPtr + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 1");
        fn.emit(callerEx + " = load ptr, ptr " + callerExPtr);
        fn.emit("store ptr null, ptr " + callerExPtr);
        fn.emit(hasEx + " = icmp ne ptr " + callerEx + ", null");
        fn.emitTerminator("br i1 " + hasEx + ", label %" + rethrowLbl + ", label %" + okLbl);

        fn.startBlock(rethrowLbl);
        String rethrowSlot = fn.emitEntryAlloca("ptr", "sw.exslot");
        fn.emit("store ptr " + callerEx + ", ptr " + rethrowSlot);
        arcGen.registerSlotCleanup(rethrowSlot, BuiltinTypes.THROWABLE, false, fn);
        fn.emit("call void @" + LlvmRuntimeEmitter.EX_THROW_FN + "(ptr " + callerEx + ")");
        fn.emitTerminator("unreachable");

        fn.startBlock(okLbl);
        if (!hasResult) {
            return LlvmValue.VOID;
        }
        String callerResPtr = fn.nextTemp("sw.cresp");
        fn.emit(callerResPtr + " = getelementptr " + frameTypeName + ", ptr " + framePtr + ", i32 0, i32 " + resultFieldIdx);
        LlvmValue resVal = loadSlot(callerResPtr, resultType, "sw.val", fn);
        return arcGen.trackOwnedTemp(resVal, fn);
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
        String slot = arcGen.getOrCreatePatternBindingSlot(sym, ctx);
        arcGen.emitStoreManagedSlot(slot, sym.type(), val, sym.modifiers().contains(TokenType.KW_WEAK), false, true, fn);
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
        VariableSymbol bindingSym = expr.hasBinding() ? model.getPatternBinding(expr).orElse(null) : null;
        String slot = bindingSym != null ? arcGen.getOrCreatePatternBindingSlot(bindingSym, ctx) : null;
        boolean bindWeak = bindingSym != null && bindingSym.modifiers().contains(TokenType.KW_WEAK);
        return emitTypeCheckOnValue(src, targetType, kind, slot, bindWeak, fn);
    }

    private LlvmValue emitTypeCheckOnValue(
            LlvmValue src,
            SemanticType targetType,
            TypeCheckKind kind,
            String slot,
            boolean bindWeak,
            FunctionBuilder fn
    ) {
        return switch (kind) {
            case ALWAYS_TRUE -> {
                if (slot != null) {
                    LlvmValue conv = opGen.convertValue(src, targetType, fn);
                    arcGen.emitStoreManagedSlot(slot, targetType, conv, bindWeak, false, true, fn);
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
                        arcGen.emitStoreManagedSlot(slot, targetType, new LlvmValue(targetLlvm, src.operand(), targetType), bindWeak, false, true, fn);
                    } else {
                        String bindLbl = fn.nextLabel("is.bind");
                        String doneLbl = fn.nextLabel("is.done");
                        fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                        fn.startBlock(bindLbl);
                        LlvmValue conv = opGen.convertValue(src, targetType, fn);
                        arcGen.emitStoreManagedSlot(slot, targetType, conv, bindWeak, false, true, fn);
                        fn.emitTerminator("br label %" + doneLbl);
                        fn.startBlock(doneLbl);
                    }
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case CLASS_CHECK -> {
                runtime.requireOoIsClass();
                String targetTiOperand;
                if (targetType instanceof DummySemanticType) {
                    runtime.requireDummyTypeInfo();
                    targetTiOperand = "@" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL;
                } else {
                    CompositeSemanticType targetCls = (CompositeSemanticType) targetType;
                    ooMeta.ensureTypeInfoDeclared(targetCls);
                    targetTiOperand = "@" + NameMangler.mangleTypeInfo(targetCls);
                }
                String matched = fn.nextTemp("is.cls");
                fn.emit(matched + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_CLASS_FN
                        + "(ptr " + src.operand() + ", ptr " + targetTiOperand + ")");
                if (slot != null) {
                    String bindLbl = fn.nextLabel("is.bind");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                    fn.startBlock(bindLbl);
                    arcGen.emitStoreManagedSlot(slot, targetType, new LlvmValue("ptr", src.operand(), targetType), bindWeak, false, true, fn);
                    fn.emitTerminator("br label %" + doneLbl);
                    fn.startBlock(doneLbl);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case OBJ_TO_IFACE_CHECK -> {
                CompositeSemanticType targetIface = (CompositeSemanticType) targetType;
                runtime.requireOoTryObjToIface();
                ooMeta.ensureIfaceIdDeclared(targetIface);
                String itable = fn.nextTemp("is.it");
                String matched = fn.nextTemp("is.ifok");
                fn.emit(itable + " = call ptr @" + LlvmRuntimeEmitter.OO_TRY_OBJ_TO_IFACE_FN
                        + "(ptr " + src.operand() + ", ptr @" + NameMangler.mangleIfaceId(targetIface) + ")");
                fn.emit(matched + " = icmp ne ptr " + itable + ", null");
                if (slot != null) {
                    String bindLbl = fn.nextLabel("is.bind");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                    fn.startBlock(bindLbl);
                    String packed = LlvmRuntimeEmitter.packInterface(fn, src.operand(), itable, "is.ifval");
                    arcGen.emitStoreManagedSlot(slot, targetIface, new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, packed, targetIface), bindWeak, false, true, fn);
                    fn.emitTerminator("br label %" + doneLbl);
                    fn.startBlock(doneLbl);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case IFACE_TO_IFACE_CHECK -> {
                CompositeSemanticType targetIface = (CompositeSemanticType) targetType;
                runtime.requireOoTryIfaceToIface();
                ooMeta.ensureIfaceIdDeclared(targetIface);
                String newIt = fn.nextTemp("is.nit");
                String matched = fn.nextTemp("is.i2i");
                fn.emit(newIt + " = call ptr @" + LlvmRuntimeEmitter.OO_TRY_IFACE_TO_IFACE_FN
                        + "(" + src.typed() + ", ptr @" + NameMangler.mangleIfaceId(targetIface) + ")");
                fn.emit(matched + " = icmp ne ptr " + newIt + ", null");
                if (slot != null) {
                    String bindLbl = fn.nextLabel("is.bind");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                    fn.startBlock(bindLbl);
                    String obj = fn.nextTemp("is.iobj");
                    fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                    String packed = LlvmRuntimeEmitter.packInterface(fn, obj, newIt, "is.ifval");
                    arcGen.emitStoreManagedSlot(slot, targetIface, new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, packed, targetIface), bindWeak, false, true, fn);
                    fn.emitTerminator("br label %" + doneLbl);
                    fn.startBlock(doneLbl);
                }
                yield new LlvmValue("i1", matched, PrimitiveType.BOOLEAN);
            }
            case IFACE_TO_CLASS_OR_VALUE_CHECK -> {
                CompositeSemanticType targetComp = (CompositeSemanticType) targetType;
                runtime.requireOoIsIfaceInstance();
                ooMeta.ensureTypeInfoDeclared(targetComp);
                String matched = fn.nextTemp("is.ii");
                fn.emit(matched + " = call i1 @" + LlvmRuntimeEmitter.OO_IS_IFACE_INSTANCE_FN
                        + "(" + src.typed() + ", ptr @" + NameMangler.mangleTypeInfo(targetComp) + ")");
                if (slot != null) {
                    String bindLbl = fn.nextLabel("is.unbox");
                    String doneLbl = fn.nextLabel("is.done");
                    fn.emitTerminator("br i1 " + matched + ", label %" + bindLbl + ", label %" + doneLbl);
                    fn.startBlock(bindLbl);
                    String obj = fn.nextTemp("is.obj");
                    fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                    if (targetComp.isClass()) {
                        arcGen.emitStoreManagedSlot(slot, targetComp, new LlvmValue("ptr", obj, targetComp), bindWeak, false, true, fn);
                    } else {
                        LlvmValue unboxed = loadSlot(obj, targetComp, "is.val", fn);
                        arcGen.emitStoreManagedSlot(slot, targetComp, unboxed, bindWeak, false, true, fn);
                    }
                    fn.emitTerminator("br label %" + doneLbl);
                    fn.startBlock(doneLbl);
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
        String bindingSlot = bindingSym != null ? arcGen.getOrCreatePatternBindingSlot(bindingSym, ctx) : null;
        HasSetBinding hsBinding = (expr.writable() && expr.hasBinding())
                ? model.getHasSetBinding(expr).orElse(null)
                : null;

        if (res.kind() == HasResolution.Kind.ALWAYS_FALSE) {
            eval(expr.expression(), ctx);
            return new LlvmValue("i1", "false", PrimitiveType.BOOLEAN);
        }

        if (res.kind() != HasResolution.Kind.DYNAMIC) {
            return hasGen.emitStaticHasCheck(expr, res, attrType, bindingSlot, hsBinding, ctx);
        }

        return hasGen.emitDynamicHasCheck(expr, attrType, bindingSlot, hsBinding, ctx);
    }

    @Override public LlvmValue visitSimpleType(SimpleType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitMemberType(MemberType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitQualifiedType(QualifiedType t, CodegenContext ctx) { return LlvmValue.VOID; }
    @Override public LlvmValue visitOptionalType(OptionalType t, CodegenContext ctx) { return LlvmValue.VOID; }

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

    @Override
    public LlvmValue visitInitializerExpression(InitializerExpression expr, CodegenContext ctx) {
        return dummyGen.emitInitializerExpression(expr, ctx);
    }

    @Override
    public LlvmValue visitDummyLiteralExpression(DummyLiteralExpression expr, CodegenContext ctx) {
        return dummyGen.emitDummyLiteralExpression(expr, ctx);
    }

    private LlvmValue emitDirectFunctionCall(
            FunctionSymbol target,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        if (target.isIntrinsic()) {
            return intrinsicGen.emitIntrinsicCall(target, args, callNode, fn);
        }
        if (target.isExtern()) {
            String extName = target.name();
            if (extName.startsWith("__mar_arc_")) {
                runtime.requireArcRuntime();
            } else if (extName.startsWith("__mar_raw_")
                    || LlvmRuntimeEmitter.SET_ALLOCATOR_FN.equals(extName)
                    || LlvmRuntimeEmitter.RESET_ALLOCATOR_FN.equals(extName)) {
                runtime.requireAllocatorRuntime();
            } else if (LlvmRuntimeEmitter.SAFE_FREE_FN.equals(extName)) {
                runtime.requireSafeFree();
            } else if (extName.startsWith("__mar_atomic_")) {
                runtime.requireAtomicRuntime();
            } else if (extName.startsWith("__mar_fiber_")) {
                runtime.requireFiberRuntime();
            } else if (LlvmRuntimeEmitter.PARSE_IEEE_BITS_FN.equals(extName)) {
                runtime.requireParseIeeeBits();
            } else if (LlvmRuntimeEmitter.STR_FROM_ARC_BUF_FN.equals(extName)) {
                runtime.requireStrFromArcBuf();
            } else if (extName.startsWith("__mar_hash_")
                    || LlvmRuntimeEmitter.SIPHASH13_FN.equals(extName)) {
                runtime.requireHashSeedRuntime();
            }
        }
        if (!this.currentlyUnsafe
                && target.isExtern()
                && "free".equals(target.name())
                && target.signature().returnType().isVoid()
                && target.signature().parameterTypes().size() == 1
                && target.signature().parameterTypes().getFirst() instanceof PointerSemanticType
                && args.size() == 1) {
            runtime.requireSafeFree();
            LlvmValue ptrArg = opGen.convertValue(args.getFirst(), TypeCompatibility.VOID_POINTER_TYPE, fn);
            fn.emit("call void @" + LlvmRuntimeEmitter.SAFE_FREE_FN + "(ptr " + ptrArg.operand() + ")");
            return LlvmValue.VOID;
        }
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
                formattedArgs.append(opGen.convertValue(args.get(i), info.promotedArgumentTypes().get(i), fn).typed());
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
        boolean trackRet = !target.isExtern() || LlvmRuntimeEmitter.STR_FROM_ARC_BUF_FN.equals(target.name());
        return emitCallInstruction(mangled, sig.returnType(), finalArgs, "call", trackRet, fn);
    }

    LlvmValue emitValueMethodCall(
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

    LlvmValue emitInterfaceDefaultDirectCall(
            CompositeSemanticType concreteOwner,
            CompositeSemanticType ifaceOwner,
            FunctionSymbol target,
            String thisPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        ooMeta.ensureItableDeclared(concreteOwner, ifaceOwner);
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

    private CompositeSemanticType resolveDevirtualizedClass(
            Expression receiverExpr,
            boolean autoDeref,
            CodegenContext ctx
    ) {
        if (autoDeref || receiverExpr == null) {
            return null;
        }
        CompositeSemanticType exact = DevirtualizationAnalyzer.resolveExactClass(model, receiverExpr, ctx.currentType);
        return canDirectlyReferenceType(exact) ? exact : null;
    }

    private boolean canDirectlyReferenceType(CompositeSemanticType type) {
        if (type == null || type.isAbstract()) {
            return false;
        }
        if (type.modifiers().contains(TokenType.KW_PRIVATE)
                && type.ownerModule() != null
                && !type.ownerModule().equals(model.moduleId())) {
            return false;
        }
        return true;
    }

    private LlvmValue tryEmitDevirtualizedCall(
            CompositeSemanticType exactClass,
            FunctionSymbol target,
            String objPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        if (exactClass == null || !exactClass.isClass() || !canDirectlyReferenceType(exactClass)) {
            return null;
        }
        Optional<OoLayoutBuilder.ResolvedImpl> implOpt =
                OoLayoutBuilder.resolveConcreteImplementation(exactClass, target, this.currentlyUnsafe);
        if (implOpt.isEmpty()) {
            return null;
        }
        OoLayoutBuilder.ResolvedImpl impl = implOpt.get();
        if (impl.method().modifiers().contains(TokenType.KW_PRIVATE)) {
            return null;
        }
        if (impl.owner().modifiers().contains(TokenType.KW_PRIVATE)
                && impl.owner().ownerModule() != null
                && !impl.owner().ownerModule().equals(model.moduleId())) {
            return null;
        }
        LlvmValue raw;
        if (impl.isInterfaceDefault()) {
            raw = emitInterfaceDefaultDirectCall(exactClass, impl.owner(), impl.method(), objPtr, args, callNode, fn);
        } else {
            raw = emitInstanceMethodCall(impl.owner(), impl.method(), objPtr, args, callNode, fn);
        }
        return adaptCovariantReturn(raw, target.signature().returnType(), fn);
    }

    private LlvmValue emitInterfaceOrDevirtualizedCall(
            CompositeSemanticType receiverIface,
            CompositeSemanticType exactClass,
            FunctionSymbol target,
            LlvmValue ifaceVal,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        if (exactClass != null
                && !target.modifiers().contains(TokenType.KW_PRIVATE)
                && model.getFunctionSpecialization(target).isEmpty()) {
            String objPtr = fn.nextTemp("devirt.obj");
            fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + ifaceVal.operand() + ", 0");
            LlvmValue devirt = tryEmitDevirtualizedCall(exactClass, target, objPtr, args, callNode, fn);
            if (devirt != null) {
                return devirt;
            }
        }
        return emitInterfaceMethodCall(receiverIface, target, ifaceVal, args, callNode, fn);
    }

    private LlvmValue emitClassOrDevirtualizedCall(
            CompositeSemanticType receiverClass,
            CompositeSemanticType exactClass,
            FunctionSymbol target,
            String objPtr,
            List<LlvmValue> args,
            CallExpression callNode,
            FunctionBuilder fn
    ) {
        if (exactClass != null && !target.modifiers().contains(TokenType.KW_PRIVATE)) {
            LlvmValue devirt = tryEmitDevirtualizedCall(exactClass, target, objPtr, args, callNode, fn);
            if (devirt != null) {
                return devirt;
            }
        }
        return emitClassMethodCall(receiverClass, target, objPtr, args, callNode, fn);
    }

    LlvmValue emitClassMethodCall(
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

        // Effectively-final sealed leaf class -> direct devirtualized call without vtable load.
        if (receiverClass.isEffectivelyFinalClass()) {
            LlvmValue devirt = tryEmitDevirtualizedCall(receiverClass, target, objPtr, args, callNode, fn);
            if (devirt != null) {
                return devirt;
            }
        }

        List<OoLayoutBuilder.VtableSlot> slots = OoLayoutBuilder.computeClassVtable(receiverClass);
        int slotIdx = OoLayoutBuilder.findClassVtableSlotIndex(receiverClass, target, this.currentlyUnsafe);
        if (slotIdx < 0) {
            CompositeSemanticType declOwner = model.getMemberOwner(target).orElse(receiverClass);
            if (declOwner.isInterface()) {
                return emitInterfaceDefaultDirectCall(receiverClass, declOwner, target, objPtr, args, callNode, fn);
            }
            return emitInstanceMethodCall(declOwner, target, objPtr, args, callNode, fn);
        }

        OoLayoutBuilder.VtableSlot slot = slots.get((slotIdx - 1) / 2);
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

    LlvmValue emitInterfaceMethodCall(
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
        int slotIdx = OoLayoutBuilder.findInterfaceSlotIndex(receiverIface, target, this.currentlyUnsafe);
        if (slotIdx < 0) {
            throw new IllegalStateException("Interface '" + receiverIface.name() + "' has no itable slot for '" + target.name() + "'.");
        }
        FunctionSymbol slotSigFn = slots.get((slotIdx - 1) / 2);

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
        if (expectedReturn instanceof CompositeSemanticType er && er.isInterface()
                && !rawResult.semanticType().equals(expectedReturn)) {
            return opGen.convertValue(rawResult, expectedReturn, fn);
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
        return opGen.convertValue(rawResult, expectedReturn, fn);
    }

    LlvmValue emitInstanceMethodCall(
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
                dest.add(opGen.convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            return;
        }

        MarVariadicCallInfo info = marVarOpt.get();
        for (int i = 0; i < info.variadicStartIndex(); i++) {
            dest.add(opGen.convertValue(args.get(i), sig.parameterTypes().get(i), fn));
        }

        SliceSemanticType sliceType = new SliceSemanticType(info.elementType());
        if (info.passSliceDirectly()) {
            dest.add(opGen.convertValue(args.getLast(), sliceType, fn));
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
            LlvmValue elemVal = opGen.convertValue(args.get(info.variadicStartIndex() + i), info.elementType(), fn);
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
        return emitCallInstruction(mangledName, returnType, finalArgs, tempHint, true, fn);
    }

    private LlvmValue emitCallInstruction(
            String mangledName,
            SemanticType returnType,
            List<LlvmValue> finalArgs,
            String tempHint,
            boolean trackReturn,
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
        LlvmValue val = new LlvmValue(retLlvm, res, returnType);
        return trackReturn ? arcGen.trackOwnedTemp(val, fn) : val;
    }

    LlvmValue emitIndirectPointerCall(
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
        return arcGen.trackOwnedTemp(new LlvmValue(retLlvm, res, returnType), fn);
    }

    private LlvmValue emitIndirectFunctionCall(LlvmValue calleeVal, List<LlvmValue> args, FunctionBuilder fn) {
        if (calleeVal.semanticType() instanceof ManagedRefSemanticType(SemanticType refTarget)
                && refTarget instanceof FunctionSemanticType sig) {
            String fnPtr = fn.nextTemp("del.fn");
            String envPtr = fn.nextTemp("del.env");
            fn.emit(fnPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + calleeVal.operand() + ", 0");
            fn.emit(envPtr + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + calleeVal.operand() + ", 1");
            List<LlvmValue> finalArgs = new ArrayList<>(1 + sig.parameterTypes().size());
            finalArgs.add(new LlvmValue("ptr", envPtr, TypeCompatibility.VOID_POINTER_TYPE));
            appendIndirectArgs(finalArgs, sig, args, fn);
            return emitIndirectPointerCall(fnPtr, sig.returnType(), finalArgs, "dcall", fn);
        }
        FunctionSemanticType sig = (FunctionSemanticType) calleeVal.semanticType();
        List<LlvmValue> converted = new ArrayList<>(sig.parameterTypes().size());
        appendIndirectArgs(converted, sig, args, fn);
        return emitIndirectPointerCall(calleeVal.operand(), sig.returnType(), converted, "icall", fn);
    }

    private void appendIndirectArgs(
            List<LlvmValue> dest,
            FunctionSemanticType sig,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        if (!sig.variadic()) {
            for (int i = 0; i < args.size(); i++) {
                dest.add(opGen.convertValue(args.get(i), sig.parameterTypes().get(i), fn));
            }
            return;
        }
        int fixedCount = sig.parameterTypes().size() - 1;
        for (int i = 0; i < fixedCount; i++) {
            dest.add(opGen.convertValue(args.get(i), sig.parameterTypes().get(i), fn));
        }
        SemanticType elemType = sig.variadicElementType();
        SliceSemanticType sliceType = new SliceSemanticType(elemType);
        if (args.size() == sig.parameterTypes().size() && args.getLast().semanticType().equals(sliceType)) {
            dest.add(opGen.convertValue(args.getLast(), sliceType, fn));
            return;
        }
        int count = args.size() - fixedCount;
        if (count == 0) {
            dest.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, "zeroinitializer", sliceType));
            return;
        }
        String elemLlvm = LlvmTypeMapper.map(elemType);
        String arrPtr = fn.emitEntryAlloca("[" + count + " x " + elemLlvm + "]", "iva");
        for (int i = 0; i < count; i++) {
            LlvmValue elemVal = opGen.convertValue(args.get(fixedCount + i), elemType, fn);
            String elemPtr = fn.nextTemp("iva.e");
            fn.emit(elemPtr + " = getelementptr " + elemLlvm + ", ptr " + arrPtr + ", i64 " + i);
            fn.emit("store " + elemLlvm + " " + elemVal.operand() + ", ptr " + elemPtr);
        }
        String packed = LlvmRuntimeEmitter.packSlice(fn, arrPtr, Integer.toString(count), "iva.s");
        dest.add(new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType));
    }

    private static boolean isConcreteTypeDecl(Statement stmt) {
        return (stmt instanceof StructDeclarationStatement s && !s.isGeneric())
                || (stmt instanceof UnionDeclarationStatement u && !u.isGeneric())
                || (stmt instanceof ClassDeclarationStatement c && !c.isGeneric())
                || (stmt instanceof InterfaceDeclarationStatement i && !i.isGeneric())
                || stmt instanceof EnumDeclarationStatement
                || stmt instanceof DummyDeclarationStatement;
    }

    private void collectConcreteTypeDeclsRecursive(Statement typeDecl, List<Statement> out) {
        if (model.getSymbol(typeDecl).isEmpty()) {
            return;
        }
        out.add(typeDecl);
        emitStaticFieldDeclarations(typeDecl);
        for (Statement member : getCompositeMembers(typeDecl)) {
            if (!PlatformFilter.isActive(member, targetPlatform())) {
                continue;
            }
            if (isConcreteTypeDecl(member)) {
                collectConcreteTypeDeclsRecursive(member, out);
            }
        }
    }

    private void emitStaticFieldDeclarations(Statement typeDecl) {
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        boolean isLinkonceOwner = isLinkonceType(owner);
        Map<FieldSymbol, Expression> staticInitializers = new IdentityHashMap<>();
        for (Statement member : getCompositeMembers(typeDecl)) {
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                for (VariableDeclarator dec : fieldDecl.declarators()) {
                    if (dec.initializer() != null) {
                        model.getFieldDeclaration(dec).filter(FieldSymbol::isStatic)
                                .ifPresent(f -> staticInitializers.put(f, dec.initializer()));
                    }
                }
            }
        }
        for (FieldSymbol field : owner.staticFields()) {
            String rawName = NameMangler.mangleStaticField(owner, field);
            String llvmName = "@" + rawName;
            String llvmType = LlvmTypeMapper.map(field.type());
            staticFieldAddresses.put(field, llvmName);
            boolean isPriv = (field.isPrivate() || owner.modifiers().contains(TokenType.KW_PRIVATE)) && model.moduleId().isAnonymous();
            String constInit = field.isConst()
                    ? tryFormatStaticConst(field.type(), staticInitializers.get(field))
                    : null;
            if (constInit != null) {
                constantInitializedStaticFields.add(field);
                addGlobalDef(rawName, isLinkonceOwner && !isPriv, isPriv, "constant " + llvmType + " " + constInit);
            } else {
                addGlobalDef(rawName, isLinkonceOwner && !isPriv, isPriv, "global " + llvmType + " " + LlvmTypeMapper.zeroValue(field.type()));
            }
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
                .anyMatch(d -> d.initializer() != null
                        && !model.getVariableDeclaration(d).map(constantInitializedGlobals::contains).orElse(false));
        boolean anyStaticFieldInit = typeDecls.stream()
                .flatMap(d -> getCompositeMembers(d).stream())
                .anyMatch(m -> {
                    if (m instanceof VariableDeclarationStatement v) {
                        return v.declarators().stream().anyMatch(dec -> dec.initializer() != null
                                && model.getFieldDeclaration(dec)
                                        .map(f -> f.isStatic() && !constantInitializedStaticFields.contains(f))
                                        .orElse(false));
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
        String initArcMark = arcGen.initFunctionEntryArcMark(fn);
        ctx.hasFunctionArcMark = true;

        for (Statement typeDecl : typeDecls) {
            CompositeSemanticType owner = getCompositeOwner(typeDecl);
            CodegenContext typeCtx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, null, owner);
            typeCtx.hasFunctionArcMark = true;
            for (Statement member : getCompositeMembers(typeDecl)) {
                if (!PlatformFilter.isActive(member, targetPlatform())) {
                    continue;
                }
                if (member instanceof VariableDeclarationStatement fieldDecl) {
                    for (VariableDeclarator declarator : fieldDecl.declarators()) {
                        if (declarator.initializer() == null) {
                            continue;
                        }
                        FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                        if (field.isStatic() && !constantInitializedStaticFields.contains(field)) {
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
                enumGen.emitEnumDataInitialization(enumDecl, fn);
            }
        }

        for (VariableDeclarationStatement decl : globalDecls) {
            for (VariableDeclarator declarator : decl.declarators()) {
                if (declarator.initializer() == null) {
                    continue;
                }
                VariableSymbol sym = model.getVariableDeclaration(declarator).orElseThrow();
                if (constantInitializedGlobals.contains(sym)) {
                    continue;
                }
                storeInitializedSlot(
                        declarator.initializer(), sym.type(), globalAddresses.get(sym),
                        isPackedValueType(sym.type()), sym.modifiers().contains(TokenType.KW_WEAK), ctx
                );
            }
        }

        if (!fn.isTerminated()) {
            arcGen.emitArcUnwindTo(initArcMark, fn);
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    private String tryFormatStaticConst(SemanticType fieldType, Expression initExpr) {
        if (initExpr instanceof CallExpression callExpr) {
            Optional<Symbol> symOpt = model.getSymbol(callExpr);
            if (symOpt.isPresent() && symOpt.get() instanceof FunctionSymbol fnSym && fnSym.isIntrinsic()) {
                String embedConst = intrinsicGen.tryFormatStaticConstEmbed(callExpr, fnSym, fieldType);
                if (embedConst != null) {
                    return embedConst;
                }
            }
        }
        return tryFormatPrimitiveStaticConst(fieldType, initExpr);
    }

    private String tryFormatPrimitiveStaticConst(SemanticType fieldType, Expression initExpr) {
        return tryFormatPrimitiveStaticConst(fieldType, initExpr, false, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private String tryFormatPrimitiveStaticConst(
            SemanticType fieldType,
            Expression initExpr,
            boolean negate,
            Set<VariableSymbol> visiting
    ) {
        if (!(fieldType instanceof PrimitiveType pt) || pt.isVoid() || initExpr == null) {
            return null;
        }
        boolean effNegate = negate;
        Expression target = initExpr;
        while (target instanceof UnaryExpression u) {
            if (u.operator().type() == TokenType.DASH) {
                effNegate = !effNegate;
                target = u.operand();
            } else if (u.operator().type() == TokenType.PLUS) {
                target = u.operand();
            } else {
                return null;
            }
        }
        if (target instanceof IdentifierExpression id) {
            Optional<Symbol> symOpt = model.getSymbol(id);
            if (symOpt.isPresent()
                    && symOpt.get() instanceof VariableSymbol refSym
                    && refSym.isConst()
                    && !refSym.modifiers().contains(TokenType.KW_VOLATILE)
                    && refSym.type().equals(pt)
                    && globalInitializersBySymbol.containsKey(refSym)
                    && visiting.add(refSym)) {
                try {
                    return tryFormatPrimitiveStaticConst(pt, globalInitializersBySymbol.get(refSym), effNegate, visiting);
                } finally {
                    visiting.remove(refSym);
                }
            }
            return null;
        }
        if (!(target instanceof LiteralExpression lit)) {
            Optional<ConstExpressionEvaluator.ConstValue> foldedOpt =
                    ConstExpressionEvaluator.tryEvaluateForTargetType(initExpr, pt, model);
            if (foldedOpt.isPresent()) {
                return switch (foldedOpt.get()) {
                    case ConstExpressionEvaluator.IntVal(java.math.BigInteger iv, PrimitiveType _) ->
                            pt.isInteger() && pt.fitsIn(effNegate ? iv.negate() : iv)
                                    ? (effNegate ? iv.negate() : iv).toString()
                                    : null;
                    case ConstExpressionEvaluator.FloatVal fv ->
                            pt.isFloating() ? (effNegate ? fv.negated() : fv).toLlvmHex() : null;
                    case ConstExpressionEvaluator.BoolVal(boolean bv) ->
                            (!effNegate && pt == PrimitiveType.BOOLEAN) ? (bv ? "true" : "false") : null;
                    case ConstExpressionEvaluator.CharVal(int cp) ->
                            (!effNegate && (pt.isChar() || (pt.isInteger() && pt.fitsIn(BigInteger.valueOf(cp)))))
                                    ? Integer.toString(cp) : null;
                    default -> null;
                };
            }
            return null;
        }
        Optional<DecodedLiteral> decodedOpt = model.getDecodedLiteral(lit);
        if (decodedOpt.isEmpty()) {
            return null;
        }
        return switch (decodedOpt.get()) {
            case DecodedLiteral.IntLiteral(java.math.BigInteger val) -> {
                java.math.BigInteger v = effNegate ? val.negate() : val;
                if (pt.isInteger()) {
                    yield pt.fitsIn(v) ? v.toString() : null;
                }
                if (pt.isFloating() && pt.fitsExactIntegerInFloat(v)) {
                    yield IeeeFloatCodec.encode(v.abs().toString(), false, pt, v.signum() < 0).toLlvmHex();
                }
                yield null;
            }
            case DecodedLiteral.FloatLiteral fl -> {
                if (!pt.isFloating()) yield null;
                yield LlvmTypeMapper.formatFloatConstant(fl, pt, effNegate);
            }
            case DecodedLiteral.BoolLiteral(boolean val) -> {
                if (effNegate || pt != PrimitiveType.BOOLEAN) yield null;
                yield val ? "true" : "false";
            }
            case DecodedLiteral.CharLiteral(int cp) -> {
                if (effNegate) yield null;
                if (pt.isChar() || (pt.isInteger() && pt.fitsIn(BigInteger.valueOf(cp)))) {
                    yield Integer.toString(cp);
                }
                yield null;
            }
            default -> null;
        };
    }

    private void emitStaticFieldInitOnceIfGeneric(FieldSymbol field, Expression init, CodegenContext typeCtx) {
        boolean isWeak = field.modifiers().contains(TokenType.KW_WEAK);
        if (!isLinkonceType(field.owner()) || field.isPrivate()) {
            storeInitializedSlot(init, field.type(), resolveStaticFieldAddress(field), isPackedValueType(field.type()), isWeak, typeCtx);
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
        storeInitializedSlot(init, field.type(), resolveStaticFieldAddress(field), isPackedValueType(field.type()), isWeak, typeCtx);
        fn.emitTerminator("br label %" + skipLbl);

        fn.startBlock(skipLbl);
    }

    private void emitCompositeMembers(Statement typeDecl) {
        if (typeDecl instanceof EnumDeclarationStatement enumDecl) {
            enumGen.emitEnumMembers(enumDecl);
            return;
        }
        CompositeSemanticType owner = getCompositeOwner(typeDecl);
        List<Statement> members = getCompositeMembers(typeDecl);

        if (!owner.isInterface()) {
            emitCompositeFieldInitializer(owner, members);
        }

        for (Statement member : members) {
            if (!PlatformFilter.isActive(member, targetPlatform())) {
                continue;
            }
            if (member instanceof ConstructorDeclarationStatement ctor) {
                FunctionSymbol sym = (FunctionSymbol) model.getSymbol(ctor).orElseThrow();
                boolean priv = (sym.modifiers().contains(TokenType.KW_PRIVATE) || owner.modifiers().contains(TokenType.KW_PRIVATE))
                        && model.moduleId().isAnonymous();
                emitCallableDefinition(
                        owner, sym, NameMangler.mangleFunction(sym, model),
                        ctor.parameters(), ctor.body(), true, priv, false,
                        ctor
                );
            } else if (member instanceof FunctionDeclarationStatement method
                    && !method.isGeneric()
                    && model.getSymbol(method).isPresent()) {
                FunctionSymbol sym = getFunctionSymbol(method);
                boolean priv = (sym.modifiers().contains(TokenType.KW_PRIVATE) || owner.modifiers().contains(TokenType.KW_PRIVATE))
                        && model.moduleId().isAnonymous();
                if (method.body() != null) {
                    emitCallableDefinition(
                            owner, sym, NameMangler.mangleFunction(sym, model),
                            method.parameters(), method.body(), !model.isStaticMethod(sym), priv, false, null
                    );
                } else if (owner.isInterface()
                        && sym.modifiers().contains(TokenType.KW_DEFAULT)
                        && !sym.modifiers().contains(TokenType.KW_ABSTRACT)) {
                    excGen.emitBodylessDefaultMethod(owner, sym, priv);
                }
            } else if (member instanceof PropertyDeclarationStatement propDecl) {
                emitPropertyAccessors(owner, propDecl);
            }
        }

        if (owner.isRecord()) {
            emitSynthesizedRecordMembers(owner);
        }
    }

    private void emitSynthesizedRecordMembers(CompositeSemanticType owner) {
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        owner.synthesizedCanonicalConstructor().ifPresent(ctor -> emitSynthesizedRecordConstructor(owner, ctor, ownerPrivate));
        for (var entry : owner.synthesizedAccessors().entrySet()) {
            FunctionSymbol accessor = entry.getKey();
            FieldSymbol field = entry.getValue();
            boolean priv = ownerPrivate || (accessor.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous());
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
            boolean isWeak = field.modifiers().contains(TokenType.KW_WEAK);
            arcGen.emitRetainValue("%arg." + i, field.type(), isWeak, fn);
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
        LlvmValue loaded;
        if (field.modifiers().contains(TokenType.KW_WEAK)) {
            loaded = arcGen.emitLoadSlot(fPtr, field.type(), field.name(), owner.isPacked(), true, false, fn);
        } else {
            loaded = loadSlot(fPtr, field.type(), field.name(), owner.isPacked(), fn);
            arcGen.emitRetainValue(loaded, fn);
        }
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
            boolean isWeakF = field.modifiers().contains(TokenType.KW_WEAK);
            LlvmValue lf = arcGen.emitLoadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), "l." + field.name(), owner.isPacked(), isWeakF, false, fn);
            LlvmValue rf;
            if (owner.isClass()) {
                rf = arcGen.emitLoadSlot(emitFieldPtr("%other", owner, field, fn), field.type(), "r." + field.name(), owner.isPacked(), isWeakF, false, fn);
            } else {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String rv = fn.nextTemp("r." + sanitizeHint(field.name()));
                fn.emit(rv + " = extractvalue " + owner.llvmTypeName() + " %other, " + field.fieldIndex());
                LlvmValue rawRf = new LlvmValue(fLlvm, rv, field.type());
                rf = isWeakF ? arcGen.emitWeakLockValue(rawRf, false, fn) : rawRf;
            }
            LlvmValue feq = opGen.emitEqualityComparison(lf, rf, false, fn);
            if (isWeakF) {
                arcGen.emitReleaseValue(lf, fn);
                arcGen.emitReleaseValue(rf, fn);
            }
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
            boolean isWeakF = field.modifiers().contains(TokenType.KW_WEAK);
            LlvmValue fv = arcGen.emitLoadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), field.name(), owner.isPacked(), isWeakF, false, fn);
            LlvmValue fh = builtInGen.emitHashCode(fv, fn);
            if (isWeakF) {
                arcGen.emitReleaseValue(fv, fn);
            }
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
            if (i > 0) {
                arcGen.emitReleaseValue(acc, fn);
            }
            boolean isWeakF = field.modifiers().contains(TokenType.KW_WEAK);
            LlvmValue fv = arcGen.emitLoadSlot(emitFieldPtr("%this", owner, field, fn), field.type(), field.name(), owner.isPacked(), isWeakF, false, fn);
            LlvmValue fStr = builtInGen.emitToString(fv, fn);
            String p2 = fn.nextTemp("st.v");
            fn.emit(p2 + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                    + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + p1 + ", " + fStr.typed() + ")");
            arcGen.emitReleaseValue(p1, StringSemanticType.INSTANCE, false, fn);
            if (field.type() != StringSemanticType.INSTANCE) {
                arcGen.emitReleaseValue(fStr, fn);
            }
            if (isWeakF) {
                arcGen.emitReleaseValue(fv, fn);
            }
            acc = new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, p2, StringSemanticType.INSTANCE);
        }
        LlvmValue close = LlvmRuntimeEmitter.buildConstantStringValue(module.internString("}"), fn);
        String done = fn.nextTemp("st.end");
        fn.emit(done + " = call " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.STR_CONCAT_FN
                + "(" + acc.typed() + ", " + close.typed() + ")");
        arcGen.emitReleaseValue(acc, fn);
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

    record PropertyReceiver(
            CompositeSemanticType recvOwner,
            CompositeSemanticType exactClass,
            boolean isSuper,
            boolean isStatic,
            LlvmValue ifaceVal,
            String ptrVal
    ) {
        PropertyReceiver(
                CompositeSemanticType recvOwner,
                boolean isSuper,
                boolean isStatic,
                LlvmValue ifaceVal,
                String ptrVal
        ) {
            this(recvOwner, null, isSuper, isStatic, ifaceVal, ptrVal);
        }
    }

    void emitPropertyAccessors(CompositeSemanticType owner, PropertyDeclarationStatement propDecl) {
        Optional<CompositeSemanticType.PropertyInfo> infoOpt = model.getPropertyDeclaration(propDecl);
        if (infoOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType.PropertyInfo info = infoOpt.get();
        boolean ownerPrivate = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();

        for (PropertyAccessor acc : propDecl.accessors()) {
            if (acc.isGetter()) {
                Optional<FunctionSymbol> getterOpt = info.getter();
                if (getterOpt.isEmpty()) continue;
                FunctionSymbol sym = getterOpt.get();
                if (sym.modifiers().contains(TokenType.KW_ABSTRACT)) continue;

                boolean priv = ownerPrivate || (sym.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous());
                boolean linkonce = isLinkonceType(owner) && !priv;
                String mangled = NameMangler.mangleMemberFunction(owner, sym, false, info.isStatic());
                String retLlvm = LlvmTypeMapper.map(info.type());
                String thisParam = info.isStatic() ? "" : (owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE + " %this" : "ptr %this");

                if (!acc.hasBody()) {
                    FieldSymbol bf = info.backingField().orElseThrow();
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader(retLlvm, mangled, thisParam, priv, linkonce, sym.inlineMode(), false));
                    String addr = info.isStatic()
                            ? resolveStaticFieldAddress(bf)
                            : emitFieldPtr("%this", owner, bf, fn);
                    LlvmValue loaded;
                    if (bf.modifiers().contains(TokenType.KW_WEAK)) {
                        loaded = arcGen.emitLoadSlot(addr, bf.type(), info.name(), owner.isPacked(), true, false, fn);
                    } else {
                        loaded = loadSlot(addr, bf.type(), info.name(), owner.isPacked(), fn);
                        arcGen.emitRetainValue(loaded, fn);
                    }
                    fn.emitTerminator("ret " + loaded.typed());
                    module.addFunction(fn);
                } else if (acc.expressionBody() != null) {
                    boolean hasTry = LlvmExceptionCodegen.containsTryExpression(acc.expressionBody());
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader(retLlvm, mangled, thisParam, priv, linkonce, sym.inlineMode(), hasTry));
                    CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), info.type(), info.isStatic() ? null : "%this", owner);
                    String fnArcMark = arcGen.initFunctionEntryArcMark(fn);
                    ctx.hasFunctionArcMark = true;
                    ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(fnArcMark));
                    try {
                        LlvmValue val = arcGen.evalInTempScopeAndRetain(
                                ctx, info.type(), false,
                                () -> opGen.convertValue(eval(acc.expressionBody(), ctx), info.type(), fn)
                        );
                        excGen.unwindCleanupsTo(0, ctx);
                        if (!fn.isTerminated()) {
                            fn.emitTerminator("ret " + val.typed());
                        }
                    } finally {
                        ctx.popCleanup();
                    }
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

                boolean priv = ownerPrivate || (sym.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous());
                boolean linkonce = isLinkonceType(owner) && !priv;
                String mangled = NameMangler.mangleMemberFunction(owner, sym, false, info.isStatic());
                String valLlvm = LlvmTypeMapper.map(info.type());
                String params = info.isStatic()
                        ? valLlvm + " %arg.value"
                        : (owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr") + " %this, " + valLlvm + " %arg.value";

                if (!acc.hasBody()) {
                    FieldSymbol bf = info.backingField().orElseThrow();
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("void", mangled, params, priv, linkonce, sym.inlineMode(), false));
                    String addr = info.isStatic()
                            ? resolveStaticFieldAddress(bf)
                            : emitFieldPtr("%this", owner, bf, fn);
                    arcGen.emitStoreManagedSlot(
                            addr, bf.type(), new LlvmValue(valLlvm, "%arg.value", bf.type()),
                            bf.modifiers().contains(TokenType.KW_WEAK), owner.isPacked(), true, fn
                    );
                    fn.emitTerminator("ret void");
                    module.addFunction(fn);
                } else {
                    boolean hasTry = LlvmExceptionCodegen.containsTryStatement(acc.blockBody())
                            || LlvmExceptionCodegen.containsTryExpression(acc.expressionBody());
                    FunctionBuilder fn = new FunctionBuilder(buildFunctionHeader("void", mangled, params, priv, linkonce, sym.inlineMode(), hasTry));
                    Map<VariableSymbol, String> locals = new IdentityHashMap<>();
                    VariableSymbol valueSym = model.getSetterValueParameter(acc).orElseThrow();
                    String fnArcMark = arcGen.initFunctionEntryArcMark(fn);
                    String valSlot = fn.emitEntryAlloca(valLlvm, "value");
                    arcGen.emitRetainValue("%arg.value", valueSym.type(), false, fn);
                    fn.emit("store " + valLlvm + " %arg.value, ptr " + valSlot);
                    arcGen.registerSlotCleanup(valSlot, valueSym.type(), false, fn);
                    locals.put(valueSym, valSlot);

                    CodegenContext ctx = new CodegenContext(fn, locals, PrimitiveType.VOID, info.isStatic() ? null : "%this", owner);
                    ctx.hasFunctionArcMark = true;
                    ctx.pushCleanup(new CodegenContext.ArcScopeCleanup(fnArcMark));
                    try {
                        if (acc.expressionBody() != null) {
                            arcGen.runInTempScope(ctx, () -> eval(acc.expressionBody(), ctx));
                        } else if (acc.blockBody() != null) {
                            arcGen.runInBlockScope(ctx, () -> emitStatementList(acc.blockBody().statements(), ctx));
                        }
                        if (!fn.isTerminated()) {
                            excGen.unwindCleanupsTo(0, ctx);
                            if (!fn.isTerminated()) {
                                fn.emitTerminator("ret void");
                            }
                        }
                    } finally {
                        ctx.popCleanup();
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
            return new PropertyReceiver(prop.owner(), null, false, true, null, null);
        }

        if (targetExpr instanceof IdentifierExpression) {
            if (ctx.currentType != null && ctx.currentType.isInterface()) {
                return new PropertyReceiver(
                        ctx.currentType, null, false, false,
                        new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, ctx.thisPtr, ctx.currentType), null
                );
            }
            CompositeSemanticType exactThis = (ctx.currentType != null && ctx.currentType.isEffectivelyFinalClass())
                    ? ctx.currentType : null;
            return new PropertyReceiver(ctx.currentType, exactThis, false, false, null, ctx.thisPtr);
        }

        MemberAccessExpression mem = (MemberAccessExpression) targetExpr;
        if (mem.object() instanceof SuperExpression) {
            return new PropertyReceiver(ctx.currentType.superClass().orElseThrow(), null, true, false, null, ctx.thisPtr);
        }

        ResolvedMember member = model.getResolvedMember(mem).orElseThrow();
        SemanticType rawObjType = model.getExpressionType(mem.object()).orElse(ErrorType.INSTANCE);
        CompositeSemanticType recvOwner = extractCompositeOrCompanionOwner(rawObjType);
        CompositeSemanticType exactClass = resolveDevirtualizedClass(mem.object(), member.autoDereferenced(), ctx);
        if (recvOwner.isInterface()) {
            LlvmValue ifaceVal = emitInterfaceReceiver(mem.object(), member.autoDereferenced(), recvOwner, ctx);
            return new PropertyReceiver(recvOwner, exactClass, false, false, ifaceVal, null);
        }
        if (recvOwner.isClass()) {
            String clsPtr = emitClassReceiverPtr(mem.object(), member.autoDereferenced(), ctx);
            return new PropertyReceiver(recvOwner, exactClass, false, false, null, clsPtr);
        }
        String valPtr = (recvOwner.isEnum() && mem.object() instanceof ThisExpression)
                ? ctx.thisPtr
                : emitCompositeAddress(mem.object(), member.autoDereferenced(), ctx);
        return new PropertyReceiver(recvOwner, null, false, false, null, valPtr);
    }

    private PropertyReceiver receiverFromEvaluatedObject(
            CompositeSemanticType recvOwner,
            CompositeSemanticType exactClass,
            LlvmValue obj,
            boolean autoDeref,
            FunctionBuilder fn
    ) {
        if (recvOwner.isInterface()) {
            LlvmValue ifaceVal = autoDeref ? loadSlot(obj.operand(), recvOwner, "iface.deref", fn) : obj;
            return new PropertyReceiver(recvOwner, exactClass, false, false, ifaceVal, null);
        }
        if (recvOwner.isClass()) {
            String clsPtr = autoDeref ? loadPtr(obj.operand(), fn) : obj.operand();
            return new PropertyReceiver(recvOwner, exactClass, false, false, null, clsPtr);
        }
        String valPtr = autoDeref ? obj.operand() : spillToTempSlot(obj, fn);
        return new PropertyReceiver(recvOwner, null, false, false, null, valPtr);
    }

    LlvmValue emitPropertyGetWithReceiver(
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
            return emitInterfaceOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), getter, recv.ifaceVal(), List.of(), null, fn);
        }
        if (recv.recvOwner().isClass()) {
            return emitClassOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), getter, recv.ptrVal(), List.of(), null, fn);
        }
        return emitValueMethodCall(recv.recvOwner(), getter, recv.ptrVal(), List.of(), null, fn);
    }

    void emitPropertySetWithReceiver(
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
            emitInterfaceOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), setter, recv.ifaceVal(), args, null, fn);
            return;
        }
        if (recv.recvOwner().isClass()) {
            emitClassOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), setter, recv.ptrVal(), args, null, fn);
            return;
        }
        emitValueMethodCall(recv.recvOwner(), setter, recv.ptrVal(), args, null, fn);
    }

    private PropertyReceiver evalProtocolReceiver(
            Expression targetExpr,
            CompositeSemanticType recvOwner,
            boolean autoDeref,
            CodegenContext ctx
    ) {
        CompositeSemanticType exactClass = resolveDevirtualizedClass(targetExpr, autoDeref, ctx);
        if (recvOwner.isInterface()) {
            LlvmValue ifaceVal = emitInterfaceReceiver(targetExpr, autoDeref, recvOwner, ctx);
            return new PropertyReceiver(recvOwner, exactClass, false, false, ifaceVal, null);
        }
        if (recvOwner.isClass()) {
            String clsPtr = emitClassReceiverPtr(targetExpr, autoDeref, ctx);
            return new PropertyReceiver(recvOwner, exactClass, false, false, null, clsPtr);
        }
        String valPtr = (recvOwner.isEnum() && targetExpr instanceof ThisExpression)
                ? ctx.thisPtr
                : emitCompositeAddress(targetExpr, autoDeref, ctx);
        return new PropertyReceiver(recvOwner, null, false, false, null, valPtr);
    }

    private LlvmValue emitProtocolCall(
            PropertyReceiver recv,
            FunctionSymbol method,
            List<LlvmValue> args,
            FunctionBuilder fn
    ) {
        if (recv.recvOwner().isInterface()) {
            return emitInterfaceOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), method, recv.ifaceVal(), args, null, fn);
        }
        if (recv.recvOwner().isClass()) {
            return emitClassOrDevirtualizedCall(recv.recvOwner(), recv.exactClass(), method, recv.ptrVal(), args, null, fn);
        }
        return emitValueMethodCall(recv.recvOwner(), method, recv.ptrVal(), args, null, fn);
    }

    private LlvmValue emitIndexProtocolAssignment(
            AssignmentExpression expr,
            IndexExpression idxExpr,
            SemanticModel.IndexProtocolPlan plan,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        TokenType op = expr.operator().type();
        SemanticType targetType = plan.valueType();
        String targetLlvm = LlvmTypeMapper.map(targetType);
        PropertyReceiver recv = evalProtocolReceiver(idxExpr.target(), plan.receiverType(), plan.autoDereferenced(), ctx);
        LlvmValue keyVal = evalConverted(idxExpr.index(), plan.keyType(), ctx);

        if (op == TokenType.ASSIGN) {
            LlvmValue val = (model.isZeroInitialized(expr) || model.isZeroInitialized(expr.value()))
                    ? new LlvmValue(targetLlvm, LlvmTypeMapper.zeroValue(targetType), targetType)
                    : evalConverted(expr.value(), targetType, ctx);
            emitProtocolCall(recv, plan.setter(), List.of(keyVal, val), fn);
            return val;
        }

        if (op == TokenType.DOUBLE_QUESTION_EQ) {
            LlvmValue cur = emitProtocolCall(recv, plan.getter(), List.of(keyVal), fn);
            String isNull = emitIsNull(cur, fn);
            String assignLbl = fn.nextLabel("icoal.assign");
            String doneLbl = fn.nextLabel("icoal.done");
            String startBlock = fn.currentBlock();
            fn.emitTerminator("br i1 " + isNull + ", label %" + assignLbl + ", label %" + doneLbl);

            fn.startBlock(assignLbl);
            LlvmValue rhs = evalConverted(expr.value(), targetType, ctx);
            emitProtocolCall(recv, plan.setter(), List.of(keyVal, rhs), fn);
            String assignEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("icoal");
            fn.emit(phi + " = phi " + targetLlvm + " [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + assignEnd + " ]");
            return new LlvmValue(targetLlvm, phi, targetType);
        }

        if (op == TokenType.AND_EQ || op == TokenType.OR_EQ) {
            boolean isAnd = (op == TokenType.AND_EQ);
            LlvmValue cur = emitProtocolCall(recv, plan.getter(), List.of(keyVal), fn);
            String rhsLbl = fn.nextLabel("ilog.rhs");
            String doneLbl = fn.nextLabel("ilog.done");
            String startBlock = fn.currentBlock();
            if (isAnd) {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + rhsLbl + ", label %" + doneLbl);
            } else {
                fn.emitTerminator("br i1 " + cur.operand() + ", label %" + doneLbl + ", label %" + rhsLbl);
            }

            fn.startBlock(rhsLbl);
            LlvmValue rhs = eval(expr.value(), ctx);
            emitProtocolCall(recv, plan.setter(), List.of(keyVal, rhs), fn);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("ilog");
            fn.emit(phi + " = phi i1 [ " + cur.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
        }

        LlvmValue cur = emitProtocolCall(recv, plan.getter(), List.of(keyVal), fn);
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
        LlvmValue converted = opGen.convertValue(opGen.emitBinaryOp(binOp, cur, rhs, targetType, fn), targetType, fn);
        emitProtocolCall(recv, plan.setter(), List.of(keyVal, converted), fn);
        return converted;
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
                    : opGen.convertValue(eval(expr.value(), ctx), targetType, fn);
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
            LlvmValue rhs = opGen.convertValue(eval(expr.value(), ctx), targetType, fn);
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
        LlvmValue converted = opGen.convertValue(opGen.emitBinaryOp(binOp, cur, rhs, targetType, fn), targetType, fn);
        emitPropertySetWithReceiver(prop, recv, converted, fn);
        return converted;
    }

    void emitCompositeFieldInitializer(CompositeSemanticType owner, List<Statement> members) {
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
        boolean isPriv = owner.modifiers().contains(TokenType.KW_PRIVATE) && model.moduleId().isAnonymous();
        FunctionBuilder fn = new FunctionBuilder(
                buildFunctionHeader("void", fnName, "ptr %this", isPriv, isLinkonceType(owner), false)
        );
        CodegenContext ctx = new CodegenContext(fn, new IdentityHashMap<>(), PrimitiveType.VOID, "%this", owner, owner.isEnum());
        String fiArcMark = arcGen.initFunctionEntryArcMark(fn);
        ctx.hasFunctionArcMark = true;

        for (Statement member : members) {
            if (!PlatformFilter.isActive(member, targetPlatform())) {
                continue;
            }
            if (member instanceof VariableDeclarationStatement fieldDecl) {
                for (VariableDeclarator declarator : fieldDecl.declarators()) {
                    if (declarator.initializer() == null) {
                        continue;
                    }
                    FieldSymbol field = model.getFieldDeclaration(declarator).orElseThrow();
                    if (!field.isStatic()) {
                        storeInitializedSlot(
                                declarator.initializer(), field.type(), emitFieldPtr("%this", owner, field, fn),
                                owner.isPacked(), field.modifiers().contains(TokenType.KW_WEAK), ctx
                        );
                    }
                }
            } else if (member instanceof PropertyDeclarationStatement propDecl && propDecl.initializer() != null) {
                Optional<CompositeSemanticType.PropertyInfo> propOpt = model.getPropertyDeclaration(propDecl);
                if (propOpt.isPresent() && !propOpt.get().isStatic() && propOpt.get().hasBackingField()) {
                    FieldSymbol bf = propOpt.get().backingField().orElseThrow();
                    storeInitializedSlot(
                            propDecl.initializer(), bf.type(), emitFieldPtr("%this", owner, bf, fn),
                            owner.isPacked(), bf.modifiers().contains(TokenType.KW_WEAK), ctx
                    );
                }
            }
        }

        if (!fn.isTerminated()) {
            arcGen.emitArcUnwindTo(fiArcMark, fn);
            fn.emitTerminator("ret void");
        }
        module.addFunction(fn);
    }

    void emitFieldInitializerCall(CompositeSemanticType owner, String targetPtr, FunctionBuilder fn) {
        String initFn = NameMangler.mangleFieldInitializer(owner);
        if (!isDefinedInThisModule(owner)) {
            module.declareExtern(initFn, "declare void @" + initFn + "(ptr)");
        }
        fn.emit("call void @" + initFn + "(ptr " + targetPtr + ")");
    }

    void emitDummyFieldInitChain(CompositeSemanticType owner, String targetPtr, FunctionBuilder fn) {
        if (owner.superClass().isPresent()) {
            emitDummyFieldInitChain(owner.superClass().get(), targetPtr, fn);
        }
        if (owner.hasInstanceFieldInitializers()) {
            emitFieldInitializerCall(owner, targetPtr, fn);
        }
    }

    boolean hasAnyFieldInitializersInHierarchy(CompositeSemanticType owner) {
        for (CompositeSemanticType cur = owner; cur != null; cur = cur.superClass().orElse(null)) {
            if (cur.hasInstanceFieldInitializers()) {
                return true;
            }
        }
        return false;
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
            List<LlvmValue> args = evalArgsForSignature(rawArgs, ctorOpt.get().signature(), ctx);
            CallExpression callNode = (node instanceof CallExpression c) ? c : null;
            emitInstanceMethodCall(owner, ctorOpt.get(), targetPtr, args, callNode, ctx.fn());
        }
    }

    String emitLValueAddress(Expression expr, CodegenContext ctx) {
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
                SemanticType targetSemType = exprType(idx.target());
                if (QualifiedSemanticType.unwrap(targetSemType) instanceof RectangularArraySemanticType rectType) {
                    yield emitRectangularIndexAddress(idx, rectType, ctx);
                }
                String basePtr;
                String lenOperand = null;
                SemanticType elemType;
                if (targetSemType instanceof FixedArraySemanticType fa) {
                    basePtr = isAddressableForCodegen(idx.target())
                            ? emitLValueAddress(idx.target(), ctx)
                            : spillToTempSlot(eval(idx.target(), ctx), fn);
                    lenOperand = Long.toString(fa.length());
                    elemType = fa.elementType();
                } else if (targetSemType instanceof SliceViewSemanticType(SemanticType elementType)) {
                    LlvmValue target = eval(idx.target(), ctx);
                    basePtr = fn.nextTemp("idx.base");
                    lenOperand = fn.nextTemp("idx.len");
                    fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + target.operand() + ", 0");
                    fn.emit(lenOperand + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + target.operand() + ", 1");
                    elemType = elementType;
                } else if (targetSemType instanceof SliceSemanticType(SemanticType elementType)) {
                    LlvmValue target = eval(idx.target(), ctx);
                    basePtr = fn.nextTemp("idx.base");
                    lenOperand = fn.nextTemp("idx.len");
                    fn.emit(basePtr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 0");
                    fn.emit(lenOperand + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + target.operand() + ", 1");
                    elemType = elementType;
                } else {
                    LlvmValue target = eval(idx.target(), ctx);
                    basePtr = target.operand();
                    elemType = ((PointerSemanticType) target.semanticType()).pointee();
                }
                int baseSpill = (ctx.isAsyncPoll() && LlvmAsyncCodegen.containsAwait(idx.index()))
                        ? asyncGen.spillRawPtr(basePtr, ctx) : -1;
                LlvmAsyncCodegen.SpillSlot lenSpill = (baseSpill >= 0 && lenOperand != null && lenOperand.startsWith("%"))
                        ? asyncGen.spillValue(new LlvmValue("i64", lenOperand, PrimitiveType.ULONG), ctx) : null;
                LlvmValue index = opGen.convertValue(eval(idx.index(), ctx), PrimitiveType.LONG, fn);
                if (baseSpill >= 0) {
                    basePtr = asyncGen.reloadRawPtr(baseSpill, ctx);
                }
                if (lenSpill != null) {
                    lenOperand = asyncGen.reloadSpilled(lenSpill, ctx).operand();
                }
                if (lenOperand != null && !ctx.inUnsafe && !model.isUnchecked(idx)) {
                    String oob = fn.nextTemp("idx.is_oob");
                    String oobLbl = fn.nextLabel("idx.oob");
                    String okLbl = fn.nextLabel("idx.ok");
                    fn.emit(oob + " = icmp uge i64 " + index.operand() + ", " + lenOperand);
                    fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);

                    fn.startBlock(oobLbl);
                    runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Array index out of bounds", fn);

                    fn.startBlock(okLbl);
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
                String basePtr = (member.autoDereferenced() || isPointerOrManagedRefExpr(mem.object()))
                        ? eval(mem.object(), ctx).operand()
                        : emitLValueAddress(mem.object(), ctx);
                yield emitFieldPtr(basePtr, field.owner(), field, fn);
            }
            default -> throw new IllegalStateException("Expression is not an addressable lvalue: " + expr.getClass().getSimpleName());
        };
    }

    boolean isAddressableForCodegen(Expression expr) {
        return switch (expr) {
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(s -> s instanceof VariableSymbol || s instanceof FieldSymbol)
                    .orElse(false);
            case UnaryExpression u -> u.operator().type() == TokenType.STAR;
            case IndexExpression idx -> model.getStackArrayAllocation(idx).isEmpty()
                    && model.getIndexProtocolPlan(idx).isEmpty();
            case MemberAccessExpression mem -> {
                Optional<ResolvedMember> rm = model.getResolvedMember(mem);
                if (rm.isPresent() && rm.get().kind() == MemberKind.ENUM_FIELD) {
                    yield false;
                }
                if (rm.isPresent() && (rm.get().kind() == MemberKind.MODULE_VARIABLE
                        || rm.get().kind() == MemberKind.CLASS_FIELD)) {
                    yield true;
                }
                Optional<FieldSymbol> rfOpt = model.getResolvedField(mem);
                if (rfOpt.isPresent()) {
                    FieldSymbol rf = rfOpt.get();
                    if (rf.isStatic() && (rf.owner() == BuiltinTypes.TARGET_PLATFORM
                            || (rf.isConst() && BuiltinTypes.isPrimitiveCompanion(rf.owner())))) {
                        yield false;
                    }
                    yield rf.isStatic()
                            || rm.map(ResolvedMember::autoDereferenced).orElse(false)
                            || isAddressableForCodegen(mem.object());
                }
                yield false;
            }
            default -> false;
        };
    }

    String emitClassReceiverPtr(Expression objExpr, boolean autoDeref, CodegenContext ctx) {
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

    String loadPtr(String ptrSlot, FunctionBuilder fn) {
        String tmp = fn.nextTemp("ptr.deref");
        fn.emit(tmp + " = load ptr, ptr " + ptrSlot);
        return tmp;
    }

    private boolean isPointerOrManagedRefExpr(Expression expr) {
        SemanticType t = QualifiedSemanticType.unwrap(exprType(expr));
        return t instanceof PointerSemanticType || t instanceof ManagedRefSemanticType;
    }

    String emitCompositeAddress(Expression expr, boolean autoDeref, CodegenContext ctx) {
        if (autoDeref || isPointerOrManagedRefExpr(expr)) {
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
        LlvmValue size = opGen.convertValue(eval(sizeExpr, ctx), PrimitiveType.ULONG, fn);
        String buf = fn.nextTemp("stack.arr");
        fn.emit(buf + " = alloca " + elemLlvm + ", i64 " + size.operand());
        if (arcGen.needsArc(elemType)) {
            long elemSize = model.layout().sizeOf(elemType).orElseThrow();
            module.declareExtern("llvm.memset.p0.i64", "declare void @llvm.memset.p0.i64(ptr, i8, i64, i1)");
            String totalBytes = fn.nextTemp("sarr.bytes");
            fn.emit(totalBytes + " = mul i64 " + size.operand() + ", " + elemSize);
            fn.emit("call void @llvm.memset.p0.i64(ptr " + buf + ", i8 0, i64 " + totalBytes + ", i1 false)");
            arcGen.registerStackArrayCleanup(buf, size.operand(), elemType, ctx);
        }
        String packed = LlvmRuntimeEmitter.packSlice(fn, buf, size.operand(), "slice");
        return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, sliceType);
    }

    LlvmValue unwrapOptionalIfPresent(LlvmValue val, FunctionBuilder fn) {
        if (val.semanticType() instanceof OptionalSemanticType(SemanticType inner)) {
            String raw = fn.nextTemp("opt.unw");
            fn.emit(raw + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
            return new LlvmValue(LlvmTypeMapper.map(inner), raw, inner);
        }
        return val;
    }

    String emitIsNull(LlvmValue val, FunctionBuilder fn) {
        SemanticType st = val.semanticType();
        if (st instanceof QualifiedSemanticType q) {
            st = q.innerType();
        }
        if (st instanceof OptionalSemanticType) {
            String hv = fn.nextTemp("opt.hv");
            String isNull = fn.nextTemp("opt.isnull");
            fn.emit(hv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 0");
            fn.emit(isNull + " = xor i1 " + hv + ", true");
            return isNull;
        }
        if (st == DynamicValueType.INSTANCE) {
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

    String extractNullablePtr(LlvmValue val, FunctionBuilder fn) {
        if (LlvmTypeMapper.IFACE_LLVM_TYPE.equals(val.llvmType())) {
            String obj = fn.nextTemp("if.ptr");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            return obj;
        }
        return val.operand();
    }

    LlvmValue emitSafeNullGuard(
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
        LlvmValue rawResult = nonNullAction.get();
        LlvmValue result = opGen.convertValue(rawResult, resultType, fn);
        String nonNullEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String resLlvm = LlvmTypeMapper.map(resultType);
        String zero = LlvmTypeMapper.zeroValue(resultType);
        String phi = fn.nextTemp("safe.val");
        fn.emit(phi + " = phi " + resLlvm + " [ " + zero + ", %" + startBlock + " ], [ " + result.operand() + ", %" + nonNullEnd + " ]");
        return new LlvmValue(resLlvm, phi, resultType);
    }

    static boolean isPackedValueType(SemanticType type) {
        return type instanceof CompositeSemanticType c && c.isValueType() && c.isPacked();
    }

    boolean isPackedLValue(Expression expr) {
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

    LlvmValue loadSlot(String ptr, SemanticType type, String hint, FunctionBuilder fn) {
        return loadSlot(ptr, type, hint, isPackedValueType(type), fn);
    }

    LlvmValue loadSlot(String ptr, SemanticType type, String hint, boolean unaligned, FunctionBuilder fn) {
        String llvmType = LlvmTypeMapper.map(type);
        String val = fn.nextTemp(sanitizeHint(hint));
        String alignSuffix = (unaligned || isPackedValueType(type)) ? ", align 1" : "";
        fn.emit(val + " = load " + llvmType + ", ptr " + ptr + alignSuffix);
        return new LlvmValue(llvmType, val, type);
    }

    void emitStore(String llvmType, String operand, String ptr, boolean unaligned, FunctionBuilder fn) {
        String alignSuffix = unaligned ? ", align 1" : "";
        fn.emit("store " + llvmType + " " + operand + ", ptr " + ptr + alignSuffix);
    }

    void storeInitializedSlot(Expression init, SemanticType targetType, String slotPtr, CodegenContext ctx) {
        storeInitializedSlot(init, targetType, slotPtr, isPackedValueType(targetType), false, ctx);
    }

    void storeInitializedSlot(Expression init, SemanticType targetType, String slotPtr, boolean unaligned, CodegenContext ctx) {
        storeInitializedSlot(init, targetType, slotPtr, unaligned, false, ctx);
    }

    void storeInitializedSlot(
            Expression init,
            SemanticType targetType,
            String slotPtr,
            boolean unaligned,
            boolean isWeak,
            CodegenContext ctx
    ) {
        String llvmType = LlvmTypeMapper.map(targetType);
        boolean unal = unaligned || isPackedValueType(targetType);
        if (model.isZeroInitialized(init)) {
            emitStore(llvmType, LlvmTypeMapper.zeroValue(targetType), slotPtr, unal, ctx.fn());
        } else {
            LlvmValue val = arcGen.evalInTempScopeAndRetain(
                    ctx, targetType, isWeak,
                    () -> evalConverted(init, targetType, ctx)
            );
            if (!ctx.fn().isTerminated()) {
                emitStore(llvmType, val.operand(), slotPtr, unal, ctx.fn());
            }
        }
    }


    private String emitRectangularIndexAddress(
            IndexExpression idx,
            RectangularArraySemanticType rectType,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        int rank = rectType.rank();
        String rectLlvm = LlvmTypeMapper.map(rectType);
        LlvmValue target = eval(idx.target(), ctx);
        boolean hasAwaitInIndices = ctx.isAsyncPoll()
                && idx.indices().stream().anyMatch(LlvmAsyncCodegen::containsAwait);
        LlvmAsyncCodegen.SpillSlot targetSpill = hasAwaitInIndices ? asyncGen.spillValue(target, ctx) : null;

        List<String> idxOps = new ArrayList<>(rank);
        List<LlvmAsyncCodegen.SpillSlot> idxSpills = hasAwaitInIndices ? new ArrayList<>(rank) : null;
        for (int k = 0; k < rank; k++) {
            LlvmValue iv = opGen.convertValue(eval(idx.indices().get(k), ctx), PrimitiveType.ULONG, fn);
            if (hasAwaitInIndices && k < rank - 1) {
                idxSpills.add(asyncGen.spillValue(iv, ctx));
                idxOps.add(null);
            } else {
                idxOps.add(iv.operand());
            }
        }
        if (hasAwaitInIndices) {
            target = asyncGen.reloadSpilled(targetSpill, ctx);
            for (int k = 0; k < rank - 1; k++) {
                idxOps.set(k, asyncGen.reloadSpilled(idxSpills.get(k), ctx).operand());
            }
        }

        String basePtr = fn.nextTemp("ridx.base");
        fn.emit(basePtr + " = extractvalue " + rectLlvm + " " + target.operand() + ", 0");
        boolean checkBounds = !ctx.inUnsafe && !model.isUnchecked(idx);
        String linear = null;
        for (int k = 0; k < rank; k++) {
            String dk = fn.nextTemp("ridx.d" + k);
            fn.emit(dk + " = extractvalue " + rectLlvm + " " + target.operand() + ", 1, " + k);
            String ik = idxOps.get(k);
            if (checkBounds) {
                String oob = fn.nextTemp("ridx.oob" + k);
                String oobLbl = fn.nextLabel("ridx.trap" + k);
                String okLbl = fn.nextLabel("ridx.ok" + k);
                fn.emit(oob + " = icmp uge i64 " + ik + ", " + dk);
                fn.emitTerminator("br i1 " + oob + ", label %" + oobLbl + ", label %" + okLbl);
                fn.startBlock(oobLbl);
                runtime.emitThrowBuiltin(BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION, "Rectangular array index out of bounds", fn);
                fn.startBlock(okLbl);
            }
            if (k == 0) {
                linear = ik;
            } else {
                String mul = fn.nextTemp("ridx.m" + k);
                String add = fn.nextTemp("ridx.a" + k);
                fn.emit(mul + " = mul i64 " + linear + ", " + dk);
                fn.emit(add + " = add i64 " + mul + ", " + ik);
                linear = add;
            }
        }
        String elemAddr = fn.nextTemp("ridx.ptr");
        fn.emit(elemAddr + " = getelementptr " + LlvmTypeMapper.map(rectType.elementType()) + ", ptr " + basePtr + ", i64 " + linear);
        return elemAddr;
    }

    boolean isWeakLValue(Expression expr) {
        if (expr instanceof IdentifierExpression id) {
            Symbol sym = model.getSymbol(id).orElse(null);
            if (sym instanceof VariableSymbol vs) return vs.modifiers().contains(TokenType.KW_WEAK);
            if (sym instanceof FieldSymbol fs) return fs.modifiers().contains(TokenType.KW_WEAK);
        } else if (expr instanceof MemberAccessExpression mem) {
            return model.getResolvedField(mem).map(f -> f.modifiers().contains(TokenType.KW_WEAK)).orElse(false);
        } else if (expr instanceof IndexExpression idx) {
            SemanticType t = model.getExpressionType(idx.target()).orElse(ErrorType.INSTANCE);
            if (t instanceof SliceSemanticType(SemanticType se)) return QualifiedSemanticType.isWeak(se);
            if (t instanceof RectangularArraySemanticType(SemanticType re, int _)) return QualifiedSemanticType.isWeak(re);
            if (t instanceof SliceViewSemanticType(SemanticType ve)) return QualifiedSemanticType.isWeak(ve);
            if (t instanceof FixedArraySemanticType(SemanticType fe, long _)) return QualifiedSemanticType.isWeak(fe);
        }
        return false;
    }

    boolean isVolatileLValue(Expression expr) {
        if (expr instanceof IdentifierExpression id) {
            Symbol sym = model.getSymbol(id).orElse(null);
            if (sym instanceof VariableSymbol vs) return vs.modifiers().contains(TokenType.KW_VOLATILE);
            if (sym instanceof FieldSymbol fs) return fs.modifiers().contains(TokenType.KW_VOLATILE);
        } else if (expr instanceof MemberAccessExpression mem) {
            Optional<ResolvedMember> rm = model.getResolvedMember(mem);
            if (rm.map(m -> m.kind() == MemberKind.MODULE_VARIABLE).orElse(false)) {
                return model.getSymbol(mem)
                        .filter(VariableSymbol.class::isInstance)
                        .map(VariableSymbol.class::cast)
                        .map(v -> v.modifiers().contains(TokenType.KW_VOLATILE))
                        .orElse(false);
            }
            return model.getResolvedField(mem).map(f -> f.modifiers().contains(TokenType.KW_VOLATILE)).orElse(false);
        }
        return false;
    }

    private int singleWordAtomicAlign(SemanticType type) {
        if (type instanceof PrimitiveType p) {
            return switch (p) {
                case BOOLEAN, BYTE, UBYTE -> 1;
                case SHORT, USHORT, HALF -> 2;
                case INT, UINT, CHAR, FLOAT -> 4;
                case LONG, ULONG, DOUBLE -> 8;
                default -> -1;
            };
        }
        if (type instanceof PointerSemanticType || type instanceof FunctionSemanticType
                || type == ObjectSemanticType.INSTANCE || type instanceof DummySemanticType) {
            return 8;
        }
        if (type instanceof ManagedRefSemanticType(SemanticType inner) && !(inner instanceof FunctionSemanticType)) {
            return 8;
        }
        if (type instanceof CompositeSemanticType comp) {
            if (comp.isClass() || comp.isDummy()) return 8;
            if (comp.isEnum()) return singleWordAtomicAlign(comp.enumBackingType());
        }
        return -1;
    }

    LlvmValue emitVolatileLoadSlot(
            String addr,
            SemanticType type,
            String hint,
            boolean isWeak,
            boolean trackOwnedTemp,
            FunctionBuilder fn
    ) {
        int align = singleWordAtomicAlign(type);
        if (align > 0) {
            String llvmType = LlvmTypeMapper.map(type);
            if ("i1".equals(llvmType)) {
                String raw = fn.nextTemp("vload.b");
                String b = fn.nextTemp(sanitizeHint(hint));
                fn.emit(raw + " = load atomic i8, ptr " + addr + " seq_cst, align 1");
                fn.emit(b + " = trunc i8 " + raw + " to i1");
                return new LlvmValue("i1", b, type);
            }
            String loaded = fn.nextTemp(sanitizeHint(hint));
            fn.emit(loaded + " = load atomic " + llvmType + ", ptr " + addr + " seq_cst, align " + align);
            if ("ptr".equals(llvmType) && arcGen.needsArc(type)) {
                runtime.requireArcRuntime();
                if (isWeak) {
                    String locked = fn.nextTemp("vwlock");
                    fn.emit(locked + " = call ptr @" + LlvmRuntimeEmitter.ARC_WEAK_LOCK_FN + "(ptr " + loaded + ")");
                    LlvmValue lv = new LlvmValue("ptr", locked, type);
                    return trackOwnedTemp ? arcGen.trackOwnedTemp(lv, fn) : lv;
                }
                fn.emit("call void @" + LlvmRuntimeEmitter.ARC_RETAIN_FN + "(ptr " + loaded + ")");
                LlvmValue lv = new LlvmValue("ptr", loaded, type);
                return trackOwnedTemp ? arcGen.trackOwnedTemp(lv, fn) : lv;
            }
            return new LlvmValue(llvmType, loaded, type);
        }
        // Multi-word volatile load (string, slice, interface, struct, decimal, cent): full seq_cst fence
        fn.emit("fence seq_cst");
        LlvmValue val = arcGen.emitLoadSlot(addr, type, hint, false, isWeak, trackOwnedTemp, fn);
        fn.emit("fence seq_cst");
        return val;
    }

    void emitVolatileStoreSlot(
            String addr,
            SemanticType type,
            LlvmValue val,
            boolean isWeak,
            boolean releaseOld,
            FunctionBuilder fn
    ) {
        int align = singleWordAtomicAlign(type);
        if (align > 0) {
            String llvmType = LlvmTypeMapper.map(type);
            if ("i1".equals(llvmType)) {
                String ext = fn.nextTemp("vstore.b");
                fn.emit(ext + " = zext i1 " + val.operand() + " to i8");
                fn.emit("store atomic i8 " + ext + ", ptr " + addr + " seq_cst, align 1");
                return;
            }
            if ("ptr".equals(llvmType) && arcGen.needsArc(type)) {
                runtime.requireArcRuntime();
                arcGen.emitRetainValue(val.operand(), type, isWeak, fn);
                String newI64 = fn.nextTemp("vs.ni");
                String oldI64 = fn.nextTemp("vs.oi");
                fn.emit(newI64 + " = ptrtoint ptr " + val.operand() + " to i64");
                fn.emit(oldI64 + " = atomicrmw xchg ptr " + addr + ", i64 " + newI64 + " seq_cst, align 8");
                if (releaseOld) {
                    String oldPtr = fn.nextTemp("vs.op");
                    fn.emit(oldPtr + " = inttoptr i64 " + oldI64 + " to ptr");
                    arcGen.emitReleaseValue(oldPtr, type, isWeak, fn);
                }
                return;
            }
            fn.emit("store atomic " + llvmType + " " + val.operand() + ", ptr " + addr + " seq_cst, align " + align);
            return;
        }
        fn.emit("fence seq_cst");
        arcGen.emitStoreManagedSlot(addr, type, val, isWeak, false, releaseOld, fn);
        fn.emit("fence seq_cst");
    }

    boolean isRuntimeToStringType(SemanticType type) {
        if (type instanceof OptionalSemanticType(SemanticType inner)) {
            return isRuntimeToStringType(inner);
        }
        return isRuntimeToStringTypeInner(QualifiedSemanticType.unwrap(type));
    }

    private boolean isRuntimeToStringTypeInner(SemanticType type) {
        return type instanceof PrimitiveType
                || type instanceof PointerSemanticType
                || type instanceof SliceSemanticType
                || type instanceof RectangularArraySemanticType
                || type instanceof SliceViewSemanticType
                || type instanceof FixedArraySemanticType
                || type == DynamicValueType.INSTANCE
                || type instanceof DummySemanticType
                || (type instanceof CompositeSemanticType c && c.isDummy());
    }

    private SemanticType unwrapRefOrPtr(SemanticType type) {
        SemanticType u = QualifiedSemanticType.unwrap(type);
        if (u instanceof OptionalSemanticType(SemanticType inner)) u = QualifiedSemanticType.unwrap(inner);
        return switch (u) {
            case ManagedRefSemanticType(SemanticType t) -> QualifiedSemanticType.unwrap(t);
            case PointerSemanticType(SemanticType p) -> QualifiedSemanticType.unwrap(p);
            default -> u;
        };
    }

    void emitTraceFrameEntry(String fnDisplayName, Position pos, ModuleId originModule, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        runtime.requireTraceRuntime();
        String traceTy = LlvmRuntimeEmitter.TRACE_FRAME_LLVM_TYPE;
        String frame = fn.emitEntryAlloca(traceTy, "trace.frame");
        String node = fn.emitEntryAlloca(LlvmRuntimeEmitter.ARC_NODE_LLVM_TYPE, "trace.node");

        ModuleId effectiveMod = (originModule != null && (!originModule.isAnonymous() || originModule.sourceFile() != null))
                ? originModule
                : model.moduleId();
        StringGlobal fnStr = module.internString(fnDisplayName != null ? fnDisplayName : "<unknown>");
        String modName = effectiveMod.qualifiedName();
        StringGlobal modStr = module.internString(modName != null ? modName : "");
        String resolvedFileName = model.resolveSourceFileName(effectiveMod, pos).orElse(null);
        if (resolvedFileName == null && effectiveMod.sourceFile() != null && effectiveMod.sourceFile().getFileName() != null) {
            resolvedFileName = effectiveMod.sourceFile().getFileName().toString();
        }
        String filePtrOperand = "null";
        if (resolvedFileName != null && !resolvedFileName.isEmpty()) {
            StringGlobal fileStr = module.internString(resolvedFileName);
            filePtrOperand = fileStr.globalName();
        }
        int initialLine = (pos != null && pos.row() > 0) ? pos.row() : 0;

        String prev = fn.nextTemp("tf.prev");
        String p1 = fn.nextTemp("tf.fnp"), p2 = fn.nextTemp("tf.fnl");
        String p3 = fn.nextTemp("tf.mp"), p4 = fn.nextTemp("tf.ml");
        String p5 = fn.nextTemp("tf.fp"), p6 = fn.nextTemp("tf.ln");
        fn.emit(prev + " = load ptr, ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("store ptr " + prev + ", ptr " + frame);
        fn.emit(p1 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 1");
        fn.emit("store ptr " + fnStr.globalName() + ", ptr " + p1);
        fn.emit(p2 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 2");
        fn.emit("store i64 " + fnStr.utf8ByteLength() + ", ptr " + p2);
        fn.emit(p3 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 3");
        fn.emit("store ptr " + modStr.globalName() + ", ptr " + p3);
        fn.emit(p4 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 4");
        fn.emit("store i64 " + modStr.utf8ByteLength() + ", ptr " + p4);
        fn.emit(p5 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 5");
        fn.emit("store ptr " + filePtrOperand + ", ptr " + p5);
        fn.emit(p6 + " = getelementptr " + traceTy + ", ptr " + frame + ", i32 0, i32 6");
        fn.emit("store i32 " + initialLine + ", ptr " + p6);
        fn.emit("store ptr " + frame + ", ptr @" + LlvmRuntimeEmitter.TRACE_TOP_GLOBAL);
        fn.emit("call void @" + LlvmRuntimeEmitter.ARC_SCOPE_PUSH_FN
                + "(ptr " + node + ", ptr " + frame + ", ptr @" + LlvmRuntimeEmitter.TRACE_POP_FRAME_FN + ")");
        ctx.traceLinePtr = p6;
    }

    void emitTraceLineUpdate(Position pos, CodegenContext ctx) {
        if (ctx.traceLinePtr != null && pos != null && pos.row() > 0 && !ctx.fn().isTerminated()) {
            ctx.fn().emit("store i32 " + pos.row() + ", ptr " + ctx.traceLinePtr);
        }
    }

    void emitStatementList(List<Statement> statements, CodegenContext ctx) {
        for (Statement stmt : statements) {
            if (ctx.fn().isTerminated()) {
                break;
            }
            emitTraceLineUpdate(stmt.pos(), ctx);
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
        int depth = ctx.cleanupDepth();
        CodegenContext.JumpTarget breakTarget = new CodegenContext.JumpTarget(breakLabel, depth);
        CodegenContext.JumpTarget contTarget = new CodegenContext.JumpTarget(continueLabel, depth);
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

    LlvmValue negateBooleanIfNeeded(String i1Operand, boolean negate, String hint, FunctionBuilder fn) {
        if (!negate) {
            return new LlvmValue("i1", i1Operand, PrimitiveType.BOOLEAN);
        }
        String ne = fn.nextTemp(hint);
        fn.emit(ne + " = xor i1 " + i1Operand + ", true");
        return new LlvmValue("i1", ne, PrimitiveType.BOOLEAN);
    }

    SemanticType resolveCommonComparisonType(SemanticType left, SemanticType right) {
        if (left.equals(right)) {
            return left;
        }
        Optional<PrimitiveType> common = TypeCompatibility.commonNumericType(left, right);
        if (common.isPresent()) {
            return common.get();
        }
        if (left instanceof PrimitiveType lp && right instanceof PrimitiveType rp) {
            if (lp.isChar() && rp.isUnsignedInteger()) {
                return rp.rank() >= PrimitiveType.UINT.rank() ? rp : PrimitiveType.UINT;
            }
            if (rp.isChar() && lp.isUnsignedInteger()) {
                return lp.rank() >= PrimitiveType.UINT.rank() ? lp : PrimitiveType.UINT;
            }
            if (lp.isUnsignedInteger() && rp.isSignedInteger()) {
                return lp.rank() >= rp.rank() ? lp : rp;
            }
            if (rp.isUnsignedInteger() && lp.isSignedInteger()) {
                return rp.rank() >= lp.rank() ? rp : lp;
            }
        }
        return left;
    }

    LlvmValue eval(Expression expr, CodegenContext ctx) {
        return expr.accept(this, ctx);
    }

    LlvmValue evalConverted(Expression expr, SemanticType targetType, CodegenContext ctx) {
        SemanticType srcType = exprType(expr);
        if (srcType instanceof FixedArraySemanticType fa && isAddressableForCodegen(expr)) {
            if (targetType instanceof SliceSemanticType) {
                String ptr = emitLValueAddress(expr, ctx);
                String packed = LlvmRuntimeEmitter.packSlice(ctx.fn(), ptr, Long.toString(fa.length()), "fa2sl");
                return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, targetType);
            }
            if (targetType instanceof SliceViewSemanticType) {
                String ptr = emitLValueAddress(expr, ctx);
                String packed = LlvmRuntimeEmitter.packSliceView(ctx.fn(), ptr, Long.toString(fa.length()), "null", "fa2sv");
                return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, targetType);
            }
        }
        return opGen.convertValue(eval(expr, ctx), targetType, ctx.fn());
    }

    List<LlvmValue> evalArgs(List<Expression> exprs, CodegenContext ctx) {
        if (ctx.isAsyncPoll() && exprs.size() > 1) {
            int lastAwaitIdx = -1;
            for (int i = 1; i < exprs.size(); i++) {
                if (LlvmAsyncCodegen.containsAwait(exprs.get(i))) {
                    lastAwaitIdx = i;
                }
            }
            if (lastAwaitIdx >= 1) {
                LlvmAsyncCodegen.SpillSlot[] spills = new LlvmAsyncCodegen.SpillSlot[exprs.size()];
                List<LlvmValue> args = new ArrayList<>(exprs.size());
                for (int i = 0; i < exprs.size(); i++) {
                    LlvmValue v = eval(exprs.get(i), ctx);
                    if (i < lastAwaitIdx) {
                        spills[i] = asyncGen.spillValue(v, ctx);
                        args.add(null);
                    } else {
                        args.add(v);
                    }
                }
                for (int i = 0; i < lastAwaitIdx; i++) {
                    args.set(i, asyncGen.reloadSpilled(spills[i], ctx));
                }
                return args;
            }
        }
        List<LlvmValue> args = new ArrayList<>(exprs.size());
        for (Expression arg : exprs) {
            args.add(eval(arg, ctx));
        }
        return args;
    }

    List<LlvmValue> evalArgsForSignature(List<Expression> exprs, FunctionSemanticType sig, CodegenContext ctx) {
        List<SemanticType> params = sig.parameterTypes();
        int fixedCount = sig.variadic() ? params.size() - 1 : params.size();
        if (ctx.isAsyncPoll() && exprs.size() > 1) {
            int lastAwaitIdx = -1;
            for (int i = 1; i < exprs.size(); i++) {
                if (LlvmAsyncCodegen.containsAwait(exprs.get(i))) {
                    lastAwaitIdx = i;
                }
            }
            if (lastAwaitIdx >= 1) {
                LlvmAsyncCodegen.SpillSlot[] spills = new LlvmAsyncCodegen.SpillSlot[exprs.size()];
                List<LlvmValue> args = new ArrayList<>(exprs.size());
                for (int i = 0; i < exprs.size(); i++) {
                    Expression arg = exprs.get(i);
                    SemanticType expected = (i < fixedCount) ? params.get(i) : null;
                    LlvmValue v = (expected != null && exprType(arg) instanceof FixedArraySemanticType
                            && (expected instanceof SliceSemanticType || expected instanceof SliceViewSemanticType))
                            ? evalConverted(arg, expected, ctx)
                            : eval(arg, ctx);
                    if (i < lastAwaitIdx) {
                        spills[i] = asyncGen.spillValue(v, ctx);
                        args.add(null);
                    } else {
                        args.add(v);
                    }
                }
                for (int i = 0; i < lastAwaitIdx; i++) {
                    args.set(i, asyncGen.reloadSpilled(spills[i], ctx));
                }
                return args;
            }
        }
        List<LlvmValue> args = new ArrayList<>(exprs.size());
        for (int i = 0; i < exprs.size(); i++) {
            Expression arg = exprs.get(i);
            SemanticType expected = (i < fixedCount) ? params.get(i) : null;
            if (expected != null && exprType(arg) instanceof FixedArraySemanticType
                    && (expected instanceof SliceSemanticType || expected instanceof SliceViewSemanticType)) {
                args.add(evalConverted(arg, expected, ctx));
            } else {
                args.add(eval(arg, ctx));
            }
        }
        return args;
    }

    SemanticType exprType(Expression expr) {
        return model.getExpressionType(expr).orElseThrow(
                () -> new IllegalStateException("Missing semantic type for expression at " + expr.pos())
        );
    }

    FunctionSymbol getFunctionSymbol(FunctionDeclarationStatement decl) {
        return (FunctionSymbol) model.getSymbol(decl).orElseThrow(
                () -> new IllegalStateException("Missing FunctionSymbol for '" + decl.name().lexeme() + "'")
        );
    }

    CompositeSemanticType getCompositeOwner(Statement typeDecl) {
        return ((TypeSymbol) model.getSymbol(typeDecl).orElseThrow()).type();
    }

    private CompositeSemanticType extractCompositeOwner(SemanticType rawType) {
        SemanticType u = QualifiedSemanticType.unwrap(rawType);
        if (u instanceof OptionalSemanticType(SemanticType inner)) {
            u = QualifiedSemanticType.unwrap(inner);
        }
        if (u instanceof CompositeSemanticType c) return c;
        if (u instanceof PointerSemanticType(SemanticType p) && QualifiedSemanticType.unwrap(p) instanceof CompositeSemanticType c) return c;
        if (u instanceof ManagedRefSemanticType(SemanticType t) && QualifiedSemanticType.unwrap(t) instanceof CompositeSemanticType c) return c;
        return null;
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

    String emitFieldPtr(String basePtr, CompositeSemanticType owner, FieldSymbol field, FunctionBuilder fn) {
        if (owner.isUnion()) {
            return basePtr;
        }
        String structType = owner.isEnum() ? owner.enumDataLlvmTypeName() : owner.llvmTypeName();
        String ptr = fn.nextTemp("f." + sanitizeHint(field.name()));
        fn.emit(ptr + " = getelementptr " + structType + ", ptr " + basePtr + ", i32 0, i32 " + field.fieldIndex());
        return ptr;
    }

    String spillToTempSlot(LlvmValue val, FunctionBuilder fn) {
        ensureTypeDefinitionsFor(val.semanticType());
        String slot = fn.emitEntryAlloca(val.llvmType(), "tmp.comp");
        fn.emit("store " + val.typed() + ", ptr " + slot);
        return slot;
    }

    String resolveVariableAddress(VariableSymbol varSym, CodegenContext ctx) {
        String cellPtrSlot = ctx.boxedLocalPtrSlots.get(varSym);
        if (cellPtrSlot != null) {
            String cell = ctx.fn().nextTemp(sanitizeHint(varSym.name()) + ".cellp");
            ctx.fn().emit(cell + " = load ptr, ptr " + cellPtrSlot);
            return cell;
        }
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

    void ensureFunctionDeclared(FunctionSymbol target) {
        if (target.isIntrinsic() || locallyEmittedSpecializedFunctions.contains(target)) {
            return;
        }
        Optional<CompositeSemanticType> ownerOpt = model.getMemberOwner(target);
        if (ownerOpt.isPresent()) {
            CompositeSemanticType owner = ownerOpt.get();
            if (owner.isBuiltin() && BuiltinTypes.declarationAstOf(owner).isPresent()) {
                requireBuiltinType(owner);
                return;
            }
            if (isDefinedInThisModule(owner)) {
                return;
            }
            declareFunctionSignature(target);
            return;
        }
        if (target.isExtern()) {
            if (!target.name().startsWith("__mar_")) {
                declareFunctionSignature(target);
            }
            return;
        }
        if (BuiltinTypes.declarationAstOf(target).isPresent()) {
            requireBuiltinFunction(target);
            return;
        }
        ModuleId ownerMod = model.getOwnerModule(target);
        if (ownerMod.equals(model.moduleId()) && !model.isExternalSymbol(target)) {
            return;
        }
        declareFunctionSignature(target);
    }

    void ensureMemberFunctionDeclared(
            CompositeSemanticType owner,
            FunctionSymbol target,
            boolean isConstructor,
            boolean isStatic
    ) {
        if (owner.isBuiltin() && BuiltinTypes.declarationAstOf(owner).isPresent()) {
            requireBuiltinType(owner);
            return;
        }
        if (isDefinedInThisModule(owner) || locallyEmittedSpecializedFunctions.contains(target)) {
            return;
        }
        ensureTypeDefinitionsFor(owner);
        ensureTypeDefinitionsFor(target.signature());
        String mangled = NameMangler.mangleMemberFunction(owner, target, isConstructor, isStatic);
        FunctionSemanticType sig = target.signature();
        String retType = LlvmTypeMapper.map(sig.returnType());
        StringBuilder params = new StringBuilder();
        if (!isStatic) {
            params.append(owner.isInterface() ? LlvmTypeMapper.IFACE_LLVM_TYPE : "ptr");
        }
        for (String pType : ooMeta.llvmParamTypes(sig)) {
            if (!params.isEmpty()) params.append(", ");
            params.append(pType);
        }
        module.declareExtern(mangled, "declare " + retType + " @" + mangled + "(" + params + ")");
    }

    private void declareFunctionSignature(FunctionSymbol target) {
        ensureTypeDefinitionsFor(target.signature());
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
            for (String pType : ooMeta.llvmParamTypes(sig)) {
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

    String sanitizeHint(String name) {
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
