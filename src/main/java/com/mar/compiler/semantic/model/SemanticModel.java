package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.ConstructorDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.DeferStatement;
import com.mar.compiler.ast.concrete.statement.PropertyDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.IfStatement;
import com.mar.compiler.ast.concrete.statement.ForEachStatement;
import com.mar.compiler.ast.concrete.statement.TryStatement;
import com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.pass.ConstExpressionEvaluator;
import com.mar.compiler.semantic.pass.GenericInstantiator;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;

import java.lang.reflect.RecordComponent;
import java.nio.file.Path;
import java.util.*;

public final class SemanticModel {

    private final TargetLayout layout;
    private final DiagnosticBag diagnostics = new DiagnosticBag();
    private final Scope builtinScope = new Scope(ScopeKind.MODULE, null);
    private final Scope moduleScope = new Scope(ScopeKind.MODULE, builtinScope);
    private final ModuleId moduleId;

    private final Map<Expression, SemanticType> expressionTypes = new IdentityHashMap<>();
    private final Map<MarType, SemanticType> resolvedTypes = new IdentityHashMap<>();
    private final Map<ASTNode, Symbol> resolvedSymbols = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, ResolvedMember> resolvedMembers = new IdentityHashMap<>();
    private final Map<CastExpression, CastKind> castKinds = new IdentityHashMap<>();
    private final Map<LiteralExpression, DecodedLiteral> decodedLiterals = new IdentityHashMap<>();
    private final Map<BinaryExpression, String> foldedStrings = new IdentityHashMap<>();
    private final Map<StringInterpolationExpression, List<String>> decodedInterpolationParts = new IdentityHashMap<>();
    private final Map<LiteralExpression, PrimitiveType> adaptedFloatLiterals = new IdentityHashMap<>();
    private final Map<SizeofExpression, SemanticType> sizeofTypes = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, PrimitiveStaticMember> primitiveStaticMembers = new IdentityHashMap<>();
    private final Map<InitializerExpression, InitializerPlan> initializerPlans = new IdentityHashMap<>();
    private final Map<InitializerExpression, FixedArrayInitPlan> fixedArrayInitPlans = new IdentityHashMap<>();
    private final Map<InitializerExpression, SliceInitPlan> sliceInitPlans = new IdentityHashMap<>();
    private final Map<IndexExpression, IndexProtocolPlan> indexProtocolPlans = new IdentityHashMap<>();
    private final Map<ForEachStatement, ForEachPlan> forEachPlans = new IdentityHashMap<>();
    private final Map<SliceExpression, SliceProtocolPlan> sliceProtocolPlans = new IdentityHashMap<>();
    private final Set<ASTNode> uncheckedNodes = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<VariableSymbol, CompositeSemanticType> exactLocalTypes = new IdentityHashMap<>();
    private final Map<FunctionSymbol, FunctionSymbol> unsafeFunctionVariants = new IdentityHashMap<>();
    private final Map<LambdaExpression, LambdaPlan> lambdaPlans = new IdentityHashMap<>();
    private final Map<SwapExpression, SwapPlan> swapPlans = new IdentityHashMap<>();
    private final Map<FunctionSymbol, AsyncCallableInfo> asyncCallables = new IdentityHashMap<>();
    private final Map<AsyncBlockExpression, AsyncBlockPlan> asyncBlockPlans = new IdentityHashMap<>();
    private final Map<AwaitExpression, AwaitInfo> awaitInfos = new IdentityHashMap<>();
    private int nextAsyncId = 0;
    private final Map<DeferStatement, DeferPlan> deferPlans = new IdentityHashMap<>();
    private final Map<AsmExpression, AsmPlan> asmPlans = new IdentityHashMap<>();
    private final Map<TypeOfExpression, TypeOfPlan> typeOfPlans = new IdentityHashMap<>();
    private final Map<Object, String> constStringValues = new IdentityHashMap<>();
    private final Map<Object, ConstExpressionEvaluator.ConstValue> constValues = new IdentityHashMap<>();
    private final Map<IfStatement, Boolean> constIfDecisions = new IdentityHashMap<>();
    private final Map<CallExpression, Boolean> isUnsafeCallResults = new IdentityHashMap<>();
    private List<Path> resourceRoots = List.of();
    private final Map<CallExpression, EmbeddedAsset> embeddedAssets = new IdentityHashMap<>();
    private final Set<Path> embeddedSourceFiles = new LinkedHashSet<>();

    public enum EmbeddedKind {
        BYTES,
        STRING,
        DIR,
        FS
    }

    public record EmbeddedFileData(String logicalPath, Path sourceFile, byte[] bytes) {
    }

    public record EmbeddedAsset(EmbeddedKind kind, String requestedPath, List<EmbeddedFileData> files) {
    }
    private final Map<Expression, IntLiteralRange> literalRanges = new IdentityHashMap<>();
    private final Map<Expression, FloatLiteralGroup> floatLiteralGroups = new IdentityHashMap<>();
    private final Map<Expression, List<Expression>> blockYieldExpressions = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, Map<String, TypeSymbol>> nestedTypes = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, Map<String, GenericTypeTemplate>> nestedGenericTypes = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, CompositeSemanticType> enclosingTypes = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, String> nestedSimpleNames = new IdentityHashMap<>();
    private final Map<Object, DeprecatedInfo> deprecatedSymbols = new IdentityHashMap<>();
    private DocComment moduleDocComment;
    private final Map<Object, DocComment> astDocComments = new IdentityHashMap<>();
    private final Map<Object, DocComment> symbolDocComments = new IdentityHashMap<>();
    private final Map<CastExpression, CallExpression> reinterpretedCastCalls = new IdentityHashMap<>();
    private final Map<VariableDeclarationStatement, BinaryExpression> reinterpretedBinaryStatements = new IdentityHashMap<>();
    private int nextSwapId = 0;
    private int nextDeferId = 0;
    private final Set<VariableSymbol> capturedVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> mutatedVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> mutatedInsideLambdaVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> forLoopHeaderVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private int nextLambdaId = 0;
    private final Map<DummyLiteralExpression, DummyLiteralPlan> dummyLiteralPlans = new IdentityHashMap<>();
    private final Map<BlockExpression, SemanticType> emptyBraceTargets = new IdentityHashMap<>();
    private final Map<Parameter, DestructureBinding> destructureBindings = new IdentityHashMap<>();
    private final Map<CallExpression, FunctionSemanticType> dynamicDummyCalls = new IdentityHashMap<>();
    private final Map<TryStatement.CatchClause, CatchPlan> catchPlans = new IdentityHashMap<>();
    private final Map<VariableDeclarationStatement, VariableSymbol> tryResources = new IdentityHashMap<>();
    private final Map<NewBraceExpression, CompositeSemanticType> newBraceTargets = new IdentityHashMap<>();
    private final Map<CallExpression, SemanticType> dummySetValueTypes = new IdentityHashMap<>();
    private final Map<ASTNode, List<GenericHasBinding>> specializationHasBindings = new IdentityHashMap<>();
    private final Map<CompositeSemanticType, List<GenericHasBinding>> typeHasBindings = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, GenericHasBinding> resolvedGenericHasTargets = new IdentityHashMap<>();

    public record GenericHasBinding(
            String typeParamName,
            CompositeSemanticType concreteOwner,
            String bindingName,
            SemanticType attributeType,
            boolean writable,
            HasResolution resolution
    ) {
    }

    public record CatchPlan(List<CompositeSemanticType> exceptionTypes, VariableSymbol variableSymbol) {
        public CatchPlan {
            exceptionTypes = List.copyOf(exceptionTypes);
        }
    }

    public record InitializerPlan(CompositeSemanticType targetType, Map<FieldSymbol, Expression> fieldValues) {
        public InitializerPlan {
            fieldValues = Collections.unmodifiableMap(new LinkedHashMap<>(fieldValues));
        }
    }

    public record FixedArrayInitPlan(FixedArraySemanticType targetType, List<Expression> elements) {
        public FixedArrayInitPlan {
            elements = List.copyOf(elements);
        }
    }

    public record SliceInitPlan(SliceSemanticType targetType, List<Expression> elements) {
        public SliceInitPlan {
            elements = List.copyOf(elements);
        }
    }

    public record IndexProtocolPlan(
            CompositeSemanticType receiverType,
            boolean autoDereferenced,
            SemanticType keyType,
            SemanticType valueType,
            FunctionSymbol getter,
            FunctionSymbol setter
    ) {
        public boolean isWritable() {
            return setter != null;
        }
    }

    public record SliceProtocolPlan(
            CompositeSemanticType receiverType,
            boolean autoDereferenced,
            FunctionSymbol sliceMethod,
            FunctionSymbol sizeMethod
    ) {
    }

    public record DeprecatedInfo(String message, String since) {
        public String formatSuffix() {
            StringBuilder sb = new StringBuilder();
            if (since != null && !since.isEmpty()) sb.append(" (since ").append(since).append(')');
            if (message != null && !message.isEmpty()) sb.append(": ").append(message);
            return sb.toString();
        }
    }

    public record AsmDirectOutput(
            String name,
            String llvmConstraint,
            SemanticType type,
            Expression targetLValue,
            boolean isReturnValue
    ) {}

    public record AsmIndirectOperand(
            String name,
            String llvmConstraint,
            SemanticType elementType,
            Expression addressTarget
    ) {}

    public record AsmDirectInput(
            String name,
            String llvmConstraint,
            SemanticType type,
            Expression valueExpr,
            java.math.BigInteger immediateConstant
    ) {}

    public record TypeOfPlan(
            SemanticType staticType,
            Expression dynamicExpression,
            boolean isDynamicRuntimeLookup
    ) {}

    public record AsmPlan(
            String llvmTemplate,
            String llvmConstraints,
            SemanticType returnType,
            boolean hasSideEffect,
            boolean alignStack,
            boolean intelDialect,
            boolean noReturn,
            List<AsmDirectOutput> directOutputs,
            List<AsmIndirectOperand> indirectOutputs,
            List<AsmIndirectOperand> indirectInputs,
            List<AsmDirectInput> directInputs
    ) {
        public AsmPlan {
            directOutputs = List.copyOf(directOutputs);
            indirectOutputs = List.copyOf(indirectOutputs);
            indirectInputs = List.copyOf(indirectInputs);
            directInputs = List.copyOf(directInputs);
        }
    }

    public record DeferPlan(
            DeferStatement ast,
            List<VariableSymbol> capturedVariables,
            boolean capturesThis,
            CompositeSemanticType capturedThisOwner,
            boolean capturedThisIsEnumStorage,
            String uniqueId
    ) {
        public DeferPlan {
            capturedVariables = List.copyOf(capturedVariables);
        }
    }

    public record SwapPlan(
            SwapExpression ast,
            SemanticType resultType,
            List<VariableSymbol> capturedVariables,
            boolean capturesThis,
            CompositeSemanticType capturedThisOwner,
            boolean capturedThisIsEnumStorage,
            String uniqueId
    ) {
        public SwapPlan {
            capturedVariables = List.copyOf(capturedVariables);
        }
    }

    public record AsyncCallableInfo(
            SemanticType logicalReturnType,
            SemanticType promiseElemType,
            CompositeSemanticType promiseType,
            CompositeSemanticType pollType
    ) {
    }

    public record AwaitInfo(
            CompositeSemanticType promiseType,
            SemanticType promiseElemType,
            CompositeSemanticType pollType,
            SemanticType resultType
    ) {
    }

    public record AsyncBlockPlan(
            AsyncBlockExpression ast,
            SemanticType logicalReturnType,
            SemanticType promiseElemType,
            CompositeSemanticType promiseType,
            CompositeSemanticType pollType,
            List<VariableSymbol> capturedVariables,
            boolean capturesThis,
            CompositeSemanticType capturedThisOwner,
            boolean capturedThisIsEnumStorage,
            String uniqueId
    ) {
        public AsyncBlockPlan {
            capturedVariables = List.copyOf(capturedVariables);
        }

        public boolean hasCaptures() {
            return !capturedVariables.isEmpty() || capturesThis;
        }
    }

    public record LambdaPlan(
            LambdaExpression ast,
            FunctionSemanticType signature,
            List<VariableSymbol> parameterSymbols,
            List<VariableSymbol> capturedVariables,
            boolean capturesThis,
            CompositeSemanticType capturedThisOwner,
            boolean capturedThisIsEnumStorage,
            boolean isDelegate,
            String uniqueId,
            AsyncCallableInfo asyncInfo
    ) {
        public LambdaPlan {
            parameterSymbols = List.copyOf(parameterSymbols);
            capturedVariables = List.copyOf(capturedVariables);
        }

        public LambdaPlan(
                LambdaExpression ast,
                FunctionSemanticType signature,
                List<VariableSymbol> parameterSymbols,
                List<VariableSymbol> capturedVariables,
                boolean capturesThis,
                CompositeSemanticType capturedThisOwner,
                boolean capturedThisIsEnumStorage,
                boolean isDelegate,
                String uniqueId
        ) {
            this(ast, signature, parameterSymbols, capturedVariables, capturesThis,
                    capturedThisOwner, capturedThisIsEnumStorage, isDelegate, uniqueId, null);
        }

        public boolean isAsync() {
            return asyncInfo != null;
        }

        public boolean hasCaptures() {
            return !capturedVariables.isEmpty() || capturesThis;
        }
    }

    public record DummyLiteralPlan(SemanticType targetType, List<DummyFieldPlan> fields) {
        public record DummyFieldPlan(String name, SemanticType fieldType, FieldSymbol staticField, Expression value) {
        }

        public DummyLiteralPlan {
            fields = List.copyOf(fields);
        }
    }

    public record DestructureBinding(
            Parameter.DestructureKind kind,
            SemanticType paramType,
            List<DestructuredFieldBinding> fields
    ) {
        public record DestructuredFieldBinding(
                String fieldName,
                SemanticType fieldType,
                FieldSymbol staticField,
                VariableSymbol localSymbol
        ) {
        }

        public DestructureBinding {
            fields = List.copyOf(fields);
        }
    }
    private final Map<CallExpression, CVariadicCallInfo> cVariadicCalls = new IdentityHashMap<>();
    private final Map<CallExpression, MarVariadicCallInfo> marVariadicCalls = new IdentityHashMap<>();
    private final Set<ASTNode> zeroInitializedTargets = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<VariableDeclarator, VariableSymbol> declaredVariables = new IdentityHashMap<>();
    private final Map<Parameter, VariableSymbol> declaredParameters = new IdentityHashMap<>();
    private final List<CompositeSemanticType> declaredTypes = new ArrayList<>();
    private final Map<FunctionSymbol, CompositeSemanticType> memberOwners = new IdentityHashMap<>();
    private final Set<FunctionSymbol> staticMethods = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<FunctionSymbol> constructors = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<VariableDeclarator, FieldSymbol> declaredFields = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, FieldSymbol> resolvedFields = new IdentityHashMap<>();
    private final Map<ASTNode, FunctionSymbol> resolvedConstructors = new IdentityHashMap<>();
    private final Map<ASTNode, CompositeSemanticType> implicitDefaultConstructors = new IdentityHashMap<>();
    private final Map<ConstructorDeclarationStatement, FunctionSymbol> implicitSuperConstructors = new IdentityHashMap<>();
    private final Set<CallExpression> superCalls = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<CallExpression> thisCalls = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<FunctionSymbol, FunctionSymbol> constructorDelegations = new IdentityHashMap<>();
    private final Map<ConstructorDeclarationStatement, Integer> constructorExplicitCallIndices = new IdentityHashMap<>();
    private final Map<Object, Integer> symbolPlatformMasks = new IdentityHashMap<>();
    private final Set<FunctionSymbol> expectFunctions = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<FunctionSymbol> fulfilledExpectFunctions = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> expectVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<VariableSymbol> fulfilledExpectVariables = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<AnnotationUse, CompositeSemanticType> resolvedAnnotations = new IdentityHashMap<>();
    private final Set<FieldSymbol> fieldsWithDefaultValue = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<EnumVariant, FunctionSymbol> resolvedVariantConstructors = new IdentityHashMap<>();
    private final Map<Expression, CompositeSemanticType.EnumVariantInfo> resolvedEnumVariants = new IdentityHashMap<>();
    private final Map<ASTNode, CompositeSemanticType.EnumVariantInfo> variantMethodOwners = new IdentityHashMap<>();
    private final Map<FieldSymbol, CompositeSemanticType.EnumVariantInfo> variantFieldOwners = new IdentityHashMap<>();
    private final Map<TypeCheckExpression, TypeCheckKind> typeCheckKinds = new IdentityHashMap<>();
    private final Map<Expression, VariableSymbol> patternBindings = new IdentityHashMap<>();
    private final Map<SwitchCase, SwitchTypePatternPlan> switchTypePatternPlans = new IdentityHashMap<>();

    public record SwitchTypePatternPlan(
            SemanticType targetType,
            TypeCheckKind checkKind,
            VariableSymbol bindingSymbol
    ) {
    }
    private final Map<PropertyDeclarationStatement, CompositeSemanticType.PropertyInfo> declaredProperties = new IdentityHashMap<>();
    private final Map<ASTNode, CompositeSemanticType.PropertyInfo> resolvedProperties = new IdentityHashMap<>();
    private final Map<PropertyAccessor, VariableSymbol> setterValueParameters = new IdentityHashMap<>();
    private final Set<ASTNode> directPropertyBackingWrites = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<HasCheckExpression, HasResolution> hasResolutions = new IdentityHashMap<>();
    private final Map<HasCheckExpression, HasSetBinding> hasSetBindingsByCheck = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, HasSetBinding> resolvedHasSetTargets = new IdentityHashMap<>();
    private final Map<IndexExpression, SemanticType> stackArrayIndexAllocations = new IdentityHashMap<>();
    private final Map<String, GenericTypeTemplate> builtinGenericTypes = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> builtinGenericFunctions = new LinkedHashMap<>();
    private final Map<String, GenericTypeTemplate> genericTypes = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> genericFunctions = new LinkedHashMap<>();
    private final Map<String, List<GenericTypeTemplate>> explicitImportedGenericTypes = new LinkedHashMap<>();
    private final Map<String, List<GenericTypeTemplate>> importedGenericTypes = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> explicitImportedGenericFunctions = new LinkedHashMap<>();
    private final Map<String, List<GenericFunctionTemplate>> importedGenericFunctions = new LinkedHashMap<>();
    private final List<GenericSpecialization.TypeSpecialization> typeSpecializations = new ArrayList<>();
    private final List<GenericSpecialization.FunctionSpecialization> functionSpecializations = new ArrayList<>();
    private final Deque<GenericSpecialization.TypeSpecialization> pendingTypeSpecializations = new ArrayDeque<>();
    private final Deque<GenericSpecialization.FunctionSpecialization> pendingFunctionSpecializations = new ArrayDeque<>();
    private final Map<FunctionSymbol, GenericSpecialization.FunctionSpecialization> functionSpecBySymbol = new IdentityHashMap<>();
    private final GenericInstantiator genericInstantiator = new GenericInstantiator(this);
    private final Deque<SemanticModel> templateContextStack = new ArrayDeque<>();
    private final Map<Symbol, ModuleId> externalSymbolModules = new IdentityHashMap<>();
    private final Map<String, SemanticModel> importedModuleAliases = new LinkedHashMap<>();
    private final Map<ModuleId, SemanticModel> referencedModelsById = new HashMap<>();
    private final Map<String, List<Statement>> sourceFileStatements = new LinkedHashMap<>();
    private Map<Position, String> sourceFileByPosIdentity;
    private Map<Position, String> sourceFileByPosValue;
    private final Map<String, List<VariableSymbol>> explicitImportedVariables = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> explicitImportedFunctions = new LinkedHashMap<>();
    private final Map<String, List<TypeSymbol>> explicitImportedTypes = new LinkedHashMap<>();
    private final Map<String, List<VariableSymbol>> importedVariables = new LinkedHashMap<>();
    private final Map<String, List<FunctionSymbol>> importedFunctions = new LinkedHashMap<>();
    private final Map<String, List<TypeSymbol>> importedTypes = new LinkedHashMap<>();
    private final Set<CompositeSemanticType> importedComposites = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<CompositeSemanticType> importedCompositeFullMetadata = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<CompositeSemanticType, SemanticModel> importedTypeSourceModels = new IdentityHashMap<>();

    // Re-exported symbols via 'public import' (preserving true defining owner module & model for linking/visibility).
    public record ExportedVariable(String exportedName, VariableSymbol symbol, ModuleId ownerModule) {}
    public record ExportedFunction(String exportedName, FunctionSymbol symbol, ModuleId ownerModule) {}
    public record ExportedType(String exportedName, TypeSymbol symbol, SemanticModel sourceModel) {}
    public record ExportedGenericType(String exportedName, GenericTypeTemplate template) {}
    public record ExportedGenericFunction(String exportedName, GenericFunctionTemplate template) {}

    private final Map<String, List<ExportedVariable>> reExportedVariables = new LinkedHashMap<>();
    private final Map<String, List<ExportedFunction>> reExportedFunctions = new LinkedHashMap<>();
    private final Map<String, List<ExportedType>> reExportedTypes = new LinkedHashMap<>();
    private final Map<String, List<ExportedGenericType>> reExportedGenericTypes = new LinkedHashMap<>();
    private final Map<String, List<ExportedGenericFunction>> reExportedGenericFunctions = new LinkedHashMap<>();
    private final List<String> dependencyInitFunctions = new ArrayList<>();

    private FunctionSymbol mainFunction;
    private boolean mainFullArgs;
    private String moduleInitFunctionName;
    private boolean entryModule = true;

    private SemanticModel(TargetLayout layout, ModuleId moduleId, boolean populateBuiltins) {
        this.layout = Objects.requireNonNull(layout, "layout cannot be null");
        this.moduleId = Objects.requireNonNull(moduleId, "moduleId cannot be null");
        if (populateBuiltins) {
            BuiltinTypes.populateBuiltins(builtinScope, this);
        }
    }

    public static SemanticModel createBootstrapModel(TargetLayout layout, ModuleId moduleId) {
        return new SemanticModel(layout, moduleId, false);
    }

    public SemanticModel(TargetLayout layout, ModuleId moduleId) {
        this(layout, moduleId, true);
    }

    public SemanticModel(TargetLayout layout) {
        this(layout, ModuleId.ANONYMOUS);
    }

    public SemanticModel() {
        this(TargetLayout.DEFAULT_64BIT);
    }

    public TargetLayout layout() {
        return layout;
    }

    public DiagnosticBag diagnostics() {
        return diagnostics;
    }

    public Scope moduleScope() {
        return moduleScope;
    }

    public ModuleId moduleId() {
        return moduleId;
    }

    public boolean hasErrors() {
        return diagnostics.hasErrors();
    }

    public void recordExpressionType(Expression expression, SemanticType type) {
        expressionTypes.put(expression, type);
    }

    public Optional<SemanticType> getExpressionType(Expression expression) {
        return Optional.ofNullable(expressionTypes.get(expression));
    }

    public void recordType(MarType marType, SemanticType semanticType) {
        resolvedTypes.put(marType, semanticType);
    }

    public Optional<SemanticType> getResolvedType(MarType marType) {
        return Optional.ofNullable(resolvedTypes.get(marType));
    }

    public void recordSymbol(ASTNode node, Symbol symbol) {
        resolvedSymbols.put(node, symbol);
    }

    public Optional<Symbol> getSymbol(ASTNode node) {
        return Optional.ofNullable(resolvedSymbols.get(node));
    }

    public void recordMember(MemberAccessExpression expr, ResolvedMember member) {
        resolvedMembers.put(expr, member);
    }

    public Optional<ResolvedMember> getResolvedMember(MemberAccessExpression expr) {
        return Optional.ofNullable(resolvedMembers.get(expr));
    }

    public void recordCastKind(CastExpression expr, CastKind kind) {
        castKinds.put(expr, kind);
    }

    public Optional<CastKind> getCastKind(CastExpression expr) {
        return Optional.ofNullable(castKinds.get(expr));
    }

    public void recordLiteral(LiteralExpression expr, DecodedLiteral decoded) {
        decodedLiterals.put(expr, decoded);
    }

    public Optional<DecodedLiteral> getDecodedLiteral(LiteralExpression expr) {
        return Optional.ofNullable(decodedLiterals.get(expr));
    }

    public void recordFoldedString(BinaryExpression expr, String value) {
        foldedStrings.put(expr, value);
    }

    public Optional<String> getFoldedString(BinaryExpression expr) {
        return Optional.ofNullable(foldedStrings.get(expr));
    }

    public void recordInterpolatedParts(StringInterpolationExpression expr, List<String> parts) {
        decodedInterpolationParts.put(expr, List.copyOf(parts));
    }

    public Optional<List<String>> getInterpolatedParts(StringInterpolationExpression expr) {
        return Optional.ofNullable(decodedInterpolationParts.get(expr));
    }

    public void recordAdaptedFloatLiteral(LiteralExpression expr, PrimitiveType targetType) {
        adaptedFloatLiterals.put(expr, targetType);
    }

    public Optional<PrimitiveType> getAdaptedFloatLiteral(LiteralExpression expr) {
        return Optional.ofNullable(adaptedFloatLiterals.get(expr));
    }

    public void recordSizeofType(SizeofExpression expr, SemanticType type) {
        sizeofTypes.put(expr, type);
    }

    public Optional<SemanticType> getSizeofType(SizeofExpression expr) {
        return Optional.ofNullable(sizeofTypes.get(expr));
    }

    public void recordPrimitiveStaticMember(MemberAccessExpression expr, PrimitiveStaticMember member) {
        primitiveStaticMembers.put(expr, member);
    }

    public Optional<PrimitiveStaticMember> getPrimitiveStaticMember(MemberAccessExpression expr) {
        return Optional.ofNullable(primitiveStaticMembers.get(expr));
    }

    public void recordInitializerPlan(InitializerExpression expr, InitializerPlan plan) {
        initializerPlans.put(expr, plan);
    }

    public Optional<InitializerPlan> getInitializerPlan(InitializerExpression expr) {
        return Optional.ofNullable(initializerPlans.get(expr));
    }

    public void recordFixedArrayInitPlan(InitializerExpression expr, FixedArrayInitPlan plan) {
        fixedArrayInitPlans.put(expr, plan);
    }

    public Optional<FixedArrayInitPlan> getFixedArrayInitPlan(InitializerExpression expr) {
        return Optional.ofNullable(fixedArrayInitPlans.get(expr));
    }

    public void recordSliceInitPlan(InitializerExpression expr, SliceInitPlan plan) {
        sliceInitPlans.put(expr, plan);
    }

    public Optional<SliceInitPlan> getSliceInitPlan(InitializerExpression expr) {
        return Optional.ofNullable(sliceInitPlans.get(expr));
    }

    public void recordIndexProtocolPlan(IndexExpression expr, IndexProtocolPlan plan) {
        indexProtocolPlans.put(expr, plan);
    }

    public Optional<IndexProtocolPlan> getIndexProtocolPlan(IndexExpression expr) {
        return Optional.ofNullable(indexProtocolPlans.get(expr));
    }

    public void recordSliceProtocolPlan(SliceExpression expr, SliceProtocolPlan plan) {
        sliceProtocolPlans.put(expr, plan);
    }

    public Optional<SliceProtocolPlan> getSliceProtocolPlan(SliceExpression expr) {
        return Optional.ofNullable(sliceProtocolPlans.get(expr));
    }

    public void markUnchecked(ASTNode node) {
        uncheckedNodes.add(node);
    }

    public void recordExactLocalType(VariableSymbol symbol, CompositeSemanticType exactClass) {
        if (symbol != null && exactClass != null) {
            exactLocalTypes.put(symbol, exactClass);
        }
    }

    public Optional<CompositeSemanticType> getExactLocalType(VariableSymbol symbol) {
        return Optional.ofNullable(exactLocalTypes.get(symbol));
    }

    public boolean isUnchecked(ASTNode node) {
        return uncheckedNodes.contains(node);
    }

    public void recordUnsafeFunctionVariant(FunctionSymbol safeFn, FunctionSymbol unsafeFn) {
        unsafeFunctionVariants.put(safeFn, unsafeFn);
    }

    public void recordTypeOfPlan(TypeOfExpression expr, TypeOfPlan plan) { typeOfPlans.put(expr, plan); }
    public Optional<TypeOfPlan> getTypeOfPlan(TypeOfExpression expr) { return Optional.ofNullable(typeOfPlans.get(expr)); }

    public void recordAsmPlan(AsmExpression expr, AsmPlan plan) { asmPlans.put(expr, plan); }
    public Optional<AsmPlan> getAsmPlan(AsmExpression expr) { return Optional.ofNullable(asmPlans.get(expr)); }

    public void recordConstStringValue(Object symbol, String value) {
        if (symbol != null && value != null) constStringValues.put(symbol, value);
    }

    public Optional<String> getConstStringValue(Object symbol) {
        return symbol == null ? Optional.empty() : Optional.ofNullable(constStringValues.get(symbol));
    }

    public void recordConstValue(Object symbol, ConstExpressionEvaluator.ConstValue value) {
        if (symbol != null && value != null) {
            constValues.put(symbol, value);
        }
    }

    public Optional<ConstExpressionEvaluator.ConstValue> getConstValue(Object symbol) {
        return symbol == null ? Optional.empty() : Optional.ofNullable(constValues.get(symbol));
    }

    public Optional<ConstExpressionEvaluator.ConstValue> findConstValue(Object symbol) {
        if (symbol == null) {
            return Optional.empty();
        }
        ConstExpressionEvaluator.ConstValue local = constValues.get(symbol);
        if (local != null) {
            return Optional.of(local);
        }
        if (this != BuiltinTypes.coreModel()) {
            ConstExpressionEvaluator.ConstValue coreVal = BuiltinTypes.coreModel().constValues.get(symbol);
            if (coreVal != null) {
                return Optional.of(coreVal);
            }
        }
        for (SemanticModel ref : referencedModelsById.values()) {
            ConstExpressionEvaluator.ConstValue refVal = ref.constValues.get(symbol);
            if (refVal != null) {
                return Optional.of(refVal);
            }
        }
        return Optional.empty();
    }

    public void recordConstIfDecision(IfStatement stmt, boolean taken) {
        constIfDecisions.put(stmt, taken);
    }

    public Optional<Boolean> getConstIfDecision(IfStatement stmt) {
        return Optional.ofNullable(constIfDecisions.get(stmt));
    }

    public void recordIsUnsafeCall(CallExpression call, boolean unsafeContext) {
        isUnsafeCallResults.put(call, unsafeContext);
    }

    public Optional<Boolean> getIsUnsafeCall(CallExpression call) {
        return Optional.ofNullable(isUnsafeCallResults.get(call));
    }

    public void setResourceRoots(List<Path> roots) {
        this.resourceRoots = roots != null ? List.copyOf(roots) : List.of();
    }

    public List<Path> resourceRoots() {
        return resourceRoots;
    }

    public void recordEmbeddedAsset(CallExpression call, EmbeddedAsset asset) {
        if (call != null && asset != null) {
            embeddedAssets.put(call, asset);
            for (EmbeddedFileData f : asset.files()) {
                if (f.sourceFile() != null) {
                    embeddedSourceFiles.add(f.sourceFile().toAbsolutePath().normalize());
                }
            }
        }
    }

    public Optional<EmbeddedAsset> getEmbeddedAsset(CallExpression call) {
        return Optional.ofNullable(embeddedAssets.get(call));
    }

    public Set<Path> embeddedSourceFiles() {
        return Collections.unmodifiableSet(embeddedSourceFiles);
    }

    public void recordLiteralRange(Expression expr, IntLiteralRange range) {
        if (expr != null && range != null) {
            literalRanges.put(expr, range);
        }
    }

    public Optional<IntLiteralRange> getLiteralRange(Expression expr) {
        return Optional.ofNullable(literalRanges.get(expr));
    }

    public void recordFloatLiteralGroup(Expression expr, FloatLiteralGroup group, List<Expression> yieldedExprs) {
        if (expr != null && group != null) {
            floatLiteralGroups.put(expr, group);
            if (yieldedExprs != null && !yieldedExprs.isEmpty()) {
                blockYieldExpressions.put(expr, List.copyOf(yieldedExprs));
            }
        }
    }

    public Optional<FloatLiteralGroup> getFloatLiteralGroup(Expression expr) {
        return Optional.ofNullable(floatLiteralGroups.get(expr));
    }

    public List<Expression> getBlockYieldExpressions(Expression expr) {
        return blockYieldExpressions.getOrDefault(expr, List.of());
    }

    public String allocateDeferId() { return "D" + (nextDeferId++); }
    public void recordDeferPlan(DeferStatement stmt, DeferPlan plan) { deferPlans.put(stmt, plan); }
    public Optional<DeferPlan> getDeferPlan(DeferStatement stmt) { return Optional.ofNullable(deferPlans.get(stmt)); }

    public boolean declareNestedType(CompositeSemanticType enclosing, String simpleName, TypeSymbol nestedSym) {
        Map<String, TypeSymbol> map = nestedTypes.computeIfAbsent(enclosing, k -> new LinkedHashMap<>());
        if (map.containsKey(simpleName) || nestedGenericTypes.getOrDefault(enclosing, Map.of()).containsKey(simpleName)) {
            return false;
        }
        map.put(simpleName, nestedSym);
        enclosingTypes.put(nestedSym.type(), enclosing);
        nestedSimpleNames.put(nestedSym.type(), simpleName);
        return true;
    }

    public boolean declareNestedGenericType(CompositeSemanticType enclosing, String simpleName, GenericTypeTemplate tpl) {
        Map<String, GenericTypeTemplate> map = nestedGenericTypes.computeIfAbsent(enclosing, k -> new LinkedHashMap<>());
        if (map.containsKey(simpleName) || nestedTypes.getOrDefault(enclosing, Map.of()).containsKey(simpleName)) {
            return false;
        }
        map.put(simpleName, tpl);
        return true;
    }

    public Optional<TypeSymbol> resolveDirectNestedType(CompositeSemanticType enclosing, String simpleName) {
        Map<String, TypeSymbol> map = nestedTypes.get(enclosing);
        return map == null ? Optional.empty() : Optional.ofNullable(map.get(simpleName));
    }

    public Optional<TypeSymbol> resolveNestedTypeInHierarchy(CompositeSemanticType enclosing, String simpleName) {
        if (enclosing == null) return Optional.empty();
        for (CompositeSemanticType cur = enclosing; cur != null; cur = cur.superClass().orElse(null)) {
            Optional<TypeSymbol> found = resolveDirectNestedType(cur, simpleName);
            if (found.isPresent()) return found;
        }
        for (CompositeSemanticType supIface : enclosing.allSuperInterfaces()) {
            Optional<TypeSymbol> found = resolveDirectNestedType(supIface, simpleName);
            if (found.isPresent()) return found;
        }
        return Optional.empty();
    }

    public Optional<GenericTypeTemplate> resolveNestedGenericTypeInHierarchy(CompositeSemanticType enclosing, String simpleName) {
        if (enclosing == null) return Optional.empty();
        for (CompositeSemanticType cur = enclosing; cur != null; cur = cur.superClass().orElse(null)) {
            Map<String, GenericTypeTemplate> map = nestedGenericTypes.get(cur);
            if (map != null && map.containsKey(simpleName)) return Optional.of(map.get(simpleName));
        }
        for (CompositeSemanticType supIface : enclosing.allSuperInterfaces()) {
            Map<String, GenericTypeTemplate> map = nestedGenericTypes.get(supIface);
            if (map != null && map.containsKey(simpleName)) return Optional.of(map.get(simpleName));
        }
        return Optional.empty();
    }

    public Optional<CompositeSemanticType> getEnclosingType(CompositeSemanticType nested) {
        return Optional.ofNullable(enclosingTypes.get(nested));
    }

    public String getSimpleTypeName(CompositeSemanticType type) {
        String s = nestedSimpleNames.get(type);
        if (s != null) return s;
        String n = type.name();
        int idx = n.lastIndexOf('$');
        return idx >= 0 ? n.substring(idx + 1) : n;
    }

    public CompositeSemanticType getTopLevelEnclosingType(CompositeSemanticType type) {
        CompositeSemanticType cur = type;
        while (enclosingTypes.containsKey(cur)) cur = enclosingTypes.get(cur);
        return cur;
    }

    public boolean areNestmates(CompositeSemanticType a, CompositeSemanticType b) {
        return a != null && b != null && getTopLevelEnclosingType(a) == getTopLevelEnclosingType(b);
    }

    public Collection<TypeSymbol> getDirectNestedTypes(CompositeSemanticType enclosing) {
        Map<String, TypeSymbol> map = nestedTypes.get(enclosing);
        return map == null ? List.of() : Collections.unmodifiableCollection(map.values());
    }

    public void recordDeprecated(Object key, String message, String since) {
        if (key != null) deprecatedSymbols.put(key, new DeprecatedInfo(message, since));
    }

    public Optional<DeprecatedInfo> getDeprecatedInfo(Object key) {
        return key == null ? Optional.empty() : Optional.ofNullable(deprecatedSymbols.get(key));
    }

    public void setModuleDocComment(DocComment doc) {
        this.moduleDocComment = doc;
    }

    public Optional<DocComment> getModuleDocComment() {
        return Optional.ofNullable(moduleDocComment);
    }

    public void registerAstDocComments(Map<Object, DocComment> docs) {
        if (docs != null && !docs.isEmpty()) {
            astDocComments.putAll(docs);
        }
    }

    public Optional<DocComment> getAstDocComment(Object astNode) {
        return astNode == null ? Optional.empty() : Optional.ofNullable(astDocComments.get(astNode));
    }

    public void recordDocComment(Object key, DocComment doc) {
        if (key != null && doc != null) {
            symbolDocComments.put(key, doc);
        }
    }

    public void bindDocFromAst(Object astNode, Object symbolKey) {
        if (astNode == null || symbolKey == null) {
            return;
        }
        DocComment doc = astDocComments.get(astNode);
        if (doc != null) {
            symbolDocComments.put(symbolKey, doc);
        }
    }

    public Optional<DocComment> getDocComment(Object key) {
        return key == null ? Optional.empty() : Optional.ofNullable(symbolDocComments.get(key));
    }

    public void recordReinterpretedCastCall(CastExpression cast, CallExpression synthCall) {
        reinterpretedCastCalls.put(cast, synthCall);
    }

    public Optional<CallExpression> getReinterpretedCastCall(CastExpression cast) {
        return Optional.ofNullable(reinterpretedCastCalls.get(cast));
    }

    public String allocateSwapId() {
        return "S" + (nextSwapId++);
    }

    public void recordSwapPlan(SwapExpression expr, SwapPlan plan) {
        swapPlans.put(expr, plan);
    }

    public Optional<SwapPlan> getSwapPlan(SwapExpression expr) {
        return Optional.ofNullable(swapPlans.get(expr));
    }

    public String allocateLambdaId() {
        return "L" + (nextLambdaId++);
    }

    public void recordLambdaPlan(LambdaExpression expr, LambdaPlan plan) {
        lambdaPlans.put(expr, plan);
    }

    public Optional<LambdaPlan> getLambdaPlan(LambdaExpression expr) {
        return Optional.ofNullable(lambdaPlans.get(expr));
    }

    public String allocateAsyncId() {
        return Integer.toString(nextAsyncId++);
    }

    public void recordAsyncCallable(FunctionSymbol fn, AsyncCallableInfo info) {
        asyncCallables.put(fn, info);
    }

    public Optional<AsyncCallableInfo> getAsyncCallable(FunctionSymbol fn) {
        return Optional.ofNullable(asyncCallables.get(fn));
    }

    public void recordAsyncBlockPlan(AsyncBlockExpression expr, AsyncBlockPlan plan) {
        asyncBlockPlans.put(expr, plan);
    }

    public Optional<AsyncBlockPlan> getAsyncBlockPlan(AsyncBlockExpression expr) {
        return Optional.ofNullable(asyncBlockPlans.get(expr));
    }

    public void recordAwaitInfo(AwaitExpression expr, AwaitInfo info) {
        awaitInfos.put(expr, info);
    }

    public Optional<AwaitInfo> getAwaitInfo(AwaitExpression expr) {
        return Optional.ofNullable(awaitInfos.get(expr));
    }

    public void markVariableCaptured(VariableSymbol var) {
        if (var != null && !var.isGlobal()) {
            capturedVariables.add(var);
        }
    }

    public void markVariableMutated(VariableSymbol var, boolean insideLambda) {
        if (var != null && !var.isGlobal()) {
            mutatedVariables.add(var);
            if (insideLambda) {
                mutatedInsideLambdaVariables.add(var);
            }
        }
    }

    public void markForLoopHeaderVariable(VariableSymbol var) {
        if (var != null && !var.isGlobal()) {
            forLoopHeaderVariables.add(var);
        }
    }

    public boolean isBoxedCaptureVariable(VariableSymbol var) {
        if (var == null || var.isGlobal() || !capturedVariables.contains(var)) {
            return false;
        }
        if (mutatedInsideLambdaVariables.contains(var)) {
            return true;
        }
        return mutatedVariables.contains(var) && !forLoopHeaderVariables.contains(var);
    }

    public Optional<FunctionSymbol> findUnsafeFunctionVariant(FunctionSymbol safeFn) {
        if (safeFn == null || safeFn.isExtern()) {
            return Optional.empty();
        }
        FunctionSymbol direct = unsafeFunctionVariants.get(safeFn);
        if (direct != null) {
            return Optional.of(direct);
        }
        ModuleId ownerMod = getOwnerModule(safeFn);
        if (ownerMod.equals(moduleId)) {
            return moduleScope.findLocalUnsafeVariant(safeFn);
        }
        for (SemanticModel imported : importedModuleAliases.values()) {
            Optional<FunctionSymbol> found = imported.findLocalOrReExportedUnsafeVariant(safeFn, ownerMod);
            if (found.isPresent()) {
                registerExternalSymbol(found.get(), ownerMod);
                return found;
            }
        }
        return Optional.empty();
    }

    public void recordDummyLiteralPlan(DummyLiteralExpression expr, DummyLiteralPlan plan) {
        dummyLiteralPlans.put(expr, plan);
    }

    public Optional<DummyLiteralPlan> getDummyLiteralPlan(DummyLiteralExpression expr) {
        return Optional.ofNullable(dummyLiteralPlans.get(expr));
    }

    public void recordEmptyBraceTarget(BlockExpression expr, SemanticType targetType) {
        emptyBraceTargets.put(expr, targetType);
    }

    public Optional<SemanticType> getEmptyBraceTarget(BlockExpression expr) {
        return Optional.ofNullable(emptyBraceTargets.get(expr));
    }

    public void recordDestructureBinding(Parameter param, DestructureBinding binding) {
        destructureBindings.put(param, binding);
    }

    public Optional<DestructureBinding> getDestructureBinding(Parameter param) {
        return Optional.ofNullable(destructureBindings.get(param));
    }

    public void recordDynamicDummyCall(CallExpression call, FunctionSemanticType sig) {
        dynamicDummyCalls.put(call, sig);
    }

    public Optional<FunctionSemanticType> getDynamicDummyCall(CallExpression call) {
        return Optional.ofNullable(dynamicDummyCalls.get(call));
    }

    public void recordCVariadicCall(CallExpression call, CVariadicCallInfo info) {
        cVariadicCalls.put(call, info);
    }

    public Optional<CVariadicCallInfo> getCVariadicCall(CallExpression call) {
        return Optional.ofNullable(cVariadicCalls.get(call));
    }

    public void recordMarVariadicCall(CallExpression call, MarVariadicCallInfo info) {
        marVariadicCalls.put(call, info);
    }

    public Optional<MarVariadicCallInfo> getMarVariadicCall(CallExpression call) {
        return Optional.ofNullable(marVariadicCalls.get(call));
    }

    public void markZeroInitialized(ASTNode target) {
        zeroInitializedTargets.add(target);
    }

    public boolean isZeroInitialized(ASTNode target) {
        return zeroInitializedTargets.contains(target);
    }

    public void setMainFunction(FunctionSymbol mainFunction) {
        this.mainFunction = mainFunction;
    }

    public Optional<FunctionSymbol> getMainFunction() {
        return Optional.ofNullable(mainFunction);
    }

    public void setMainFullArgs(boolean mainFullArgs) {
        this.mainFullArgs = mainFullArgs;
    }

    public boolean isMainFullArgs() {
        return mainFullArgs;
    }

    public boolean isEntryModule() {
        return entryModule;
    }

    public void setEntryModule(boolean entryModule) {
        this.entryModule = entryModule;
    }

    public void recordVariableDeclaration(VariableDeclarator declarator, VariableSymbol symbol) {
        declaredVariables.put(declarator, symbol);
    }

    public Optional<VariableSymbol> getVariableDeclaration(VariableDeclarator declarator) {
        return Optional.ofNullable(declaredVariables.get(declarator));
    }

    public void recordParameterDeclaration(Parameter parameter, VariableSymbol symbol) {
        declaredParameters.put(parameter, symbol);
    }

    public Optional<VariableSymbol> getParameterDeclaration(Parameter parameter) {
        return Optional.ofNullable(declaredParameters.get(parameter));
    }

    public void registerDeclaredType(CompositeSemanticType type) {
        declaredTypes.add(type);
    }

    public List<CompositeSemanticType> declaredTypes() {
        return Collections.unmodifiableList(declaredTypes);
    }

    public void recordMethodOwner(FunctionSymbol method, CompositeSemanticType owner, boolean isStatic) {
        memberOwners.put(method, owner);
        if (isStatic) {
            staticMethods.add(method);
        }
    }

    public void recordConstructorOwner(FunctionSymbol ctor, CompositeSemanticType owner) {
        memberOwners.put(ctor, owner);
        constructors.add(ctor);
    }

    public Optional<CompositeSemanticType> getMemberOwner(FunctionSymbol fn) {
        return Optional.ofNullable(memberOwners.get(fn));
    }

    public boolean isStaticMethod(FunctionSymbol fn) {
        return staticMethods.contains(fn);
    }

    public boolean isConstructor(FunctionSymbol fn) {
        return constructors.contains(fn);
    }

    public void recordFieldDeclaration(VariableDeclarator declarator, FieldSymbol field) {
        declaredFields.put(declarator, field);
    }

    public Optional<FieldSymbol> getFieldDeclaration(VariableDeclarator declarator) {
        return Optional.ofNullable(declaredFields.get(declarator));
    }

    public void recordResolvedField(MemberAccessExpression expr, FieldSymbol field) {
        resolvedFields.put(expr, field);
    }

    public Optional<FieldSymbol> getResolvedField(MemberAccessExpression expr) {
        return Optional.ofNullable(resolvedFields.get(expr));
    }

    public void recordResolvedConstructor(ASTNode node, FunctionSymbol ctor) {
        resolvedConstructors.put(node, ctor);
    }

    public Optional<FunctionSymbol> getResolvedConstructor(ASTNode node) {
        return Optional.ofNullable(resolvedConstructors.get(node));
    }

    public void recordImplicitDefaultConstructor(ASTNode node, CompositeSemanticType type) {
        implicitDefaultConstructors.put(node, type);
    }

    public Optional<CompositeSemanticType> getImplicitDefaultConstructor(ASTNode node) {
        return Optional.ofNullable(implicitDefaultConstructors.get(node));
    }

    public void recordImplicitSuperConstructor(ConstructorDeclarationStatement ctor, FunctionSymbol superCtor) {
        implicitSuperConstructors.put(ctor, superCtor);
    }

    public Optional<FunctionSymbol> getImplicitSuperConstructor(ConstructorDeclarationStatement ctor) {
        return Optional.ofNullable(implicitSuperConstructors.get(ctor));
    }

    public void markSuperCall(CallExpression call) {
        superCalls.add(call);
    }

    public boolean isSuperCall(CallExpression call) {
        return superCalls.contains(call);
    }

    public void markThisCall(CallExpression call) {
        thisCalls.add(call);
    }

    public boolean isThisCall(CallExpression call) {
        return thisCalls.contains(call);
    }

    public void recordConstructorDelegation(FunctionSymbol from, FunctionSymbol to) {
        if (from != null && to != null) {
            constructorDelegations.put(from, to);
        }
    }

    public Optional<FunctionSymbol> getConstructorDelegation(FunctionSymbol from) {
        return Optional.ofNullable(constructorDelegations.get(from));
    }

    public void recordConstructorExplicitCallIndex(ConstructorDeclarationStatement ctor, int index) {
        if (ctor != null && index >= 0) {
            constructorExplicitCallIndices.put(ctor, index);
        }
    }

    public int getConstructorExplicitCallIndex(ConstructorDeclarationStatement ctor) {
        if (ctor == null) {
            return -1;
        }
        return constructorExplicitCallIndices.getOrDefault(ctor, -1);
    }

    public void recordSymbolPlatformMask(Object symbol, int mask) {
        if (symbol != null && mask != PlatformFilter.MASK_ALL) {
            symbolPlatformMasks.put(symbol, mask);
        }
    }

    public int getSymbolPlatformMask(Object symbol) {
        if (symbol == null) {
            return PlatformFilter.MASK_ALL;
        }
        return symbolPlatformMasks.getOrDefault(symbol, PlatformFilter.MASK_ALL);
    }

    public void recordExpectFunction(FunctionSymbol fn) {
        if (fn != null) {
            expectFunctions.add(fn);
        }
    }

    public boolean isExpectFunction(FunctionSymbol fn) {
        return fn != null && expectFunctions.contains(fn);
    }

    public boolean markExpectFunctionFulfilled(FunctionSymbol fn) {
        return fn != null && fulfilledExpectFunctions.add(fn);
    }

    public Set<FunctionSymbol> expectFunctions() {
        return Collections.unmodifiableSet(expectFunctions);
    }

    public boolean isExpectFunctionFulfilled(FunctionSymbol fn) {
        return fn != null && fulfilledExpectFunctions.contains(fn);
    }

    public void recordExpectVariable(VariableSymbol v) {
        if (v != null) {
            expectVariables.add(v);
        }
    }

    public boolean isExpectVariable(VariableSymbol v) {
        return v != null && expectVariables.contains(v);
    }

    public boolean markExpectVariableFulfilled(VariableSymbol v) {
        return v != null && fulfilledExpectVariables.add(v);
    }

    public Set<VariableSymbol> expectVariables() {
        return Collections.unmodifiableSet(expectVariables);
    }

    public boolean isExpectVariableFulfilled(VariableSymbol v) {
        return v != null && fulfilledExpectVariables.contains(v);
    }

    public void recordResolvedAnnotation(AnnotationUse use, CompositeSemanticType annotationType) {
        resolvedAnnotations.put(use, annotationType);
    }

    public Optional<CompositeSemanticType> getResolvedAnnotation(AnnotationUse use) {
        return Optional.ofNullable(resolvedAnnotations.get(use));
    }

    public void markFieldHasDefault(FieldSymbol field) {
        fieldsWithDefaultValue.add(field);
    }

    public boolean hasFieldDefault(FieldSymbol field) {
        if (fieldsWithDefaultValue.contains(field)) {
            return true;
        }
        if (field != null && field.owner() != null) {
            SemanticModel ownerModel = referencedModelsById.get(field.owner().ownerModule());
            if (ownerModel != null && ownerModel.fieldsWithDefaultValue.contains(field)) {
                return true;
            }
        }
        return false;
    }

    public void recordVariantConstructor(EnumVariant variant, FunctionSymbol ctor) {
        resolvedVariantConstructors.put(variant, ctor);
    }

    public Optional<FunctionSymbol> getVariantConstructor(EnumVariant variant) {
        return Optional.ofNullable(resolvedVariantConstructors.get(variant));
    }

    public void recordResolvedEnumVariant(Expression expr, CompositeSemanticType.EnumVariantInfo variant) {
        resolvedEnumVariants.put(expr, variant);
    }

    public Optional<CompositeSemanticType.EnumVariantInfo> getResolvedEnumVariant(Expression expr) {
        return Optional.ofNullable(resolvedEnumVariants.get(expr));
    }

    public void recordVariantMethodOwner(ASTNode methodDecl, CompositeSemanticType.EnumVariantInfo variant) {
        variantMethodOwners.put(methodDecl, variant);
    }

    public Optional<CompositeSemanticType.EnumVariantInfo> getVariantMethodOwner(ASTNode methodDecl) {
        return Optional.ofNullable(variantMethodOwners.get(methodDecl));
    }

    public void recordVariantFieldOwner(FieldSymbol field, CompositeSemanticType.EnumVariantInfo variant) {
        variantFieldOwners.put(field, variant);
    }

    public Optional<CompositeSemanticType.EnumVariantInfo> getVariantFieldOwner(FieldSymbol field) {
        return Optional.ofNullable(variantFieldOwners.get(field));
    }

    public void recordTypeCheckKind(TypeCheckExpression expr, TypeCheckKind kind) {
        typeCheckKinds.put(expr, kind);
    }

    public Optional<TypeCheckKind> getTypeCheckKind(TypeCheckExpression expr) {
        return Optional.ofNullable(typeCheckKinds.get(expr));
    }

    public void recordPatternBinding(Expression expr, VariableSymbol symbol) {
        patternBindings.put(expr, symbol);
    }

    public Optional<VariableSymbol> getPatternBinding(Expression expr) {
        return Optional.ofNullable(patternBindings.get(expr));
    }

    public void recordSwitchTypePatternPlan(SwitchCase switchCase, SwitchTypePatternPlan plan) {
        if (switchCase != null && plan != null) {
            switchTypePatternPlans.put(switchCase, plan);
        }
    }

    public Optional<SwitchTypePatternPlan> getSwitchTypePatternPlan(SwitchCase switchCase) {
        return Optional.ofNullable(switchTypePatternPlans.get(switchCase));
    }

    public void recordPropertyDeclaration(PropertyDeclarationStatement decl, CompositeSemanticType.PropertyInfo info) {
        declaredProperties.put(decl, info);
    }

    public Optional<CompositeSemanticType.PropertyInfo> getPropertyDeclaration(PropertyDeclarationStatement decl) {
        return Optional.ofNullable(declaredProperties.get(decl));
    }

    public void recordResolvedProperty(ASTNode node, CompositeSemanticType.PropertyInfo info) {
        resolvedProperties.put(node, info);
    }

    public Optional<CompositeSemanticType.PropertyInfo> getResolvedProperty(ASTNode node) {
        return Optional.ofNullable(resolvedProperties.get(node));
    }

    public void recordSetterValueParameter(PropertyAccessor accessor, VariableSymbol sym) {
        setterValueParameters.put(accessor, sym);
    }

    public Optional<VariableSymbol> getSetterValueParameter(PropertyAccessor accessor) {
        return Optional.ofNullable(setterValueParameters.get(accessor));
    }

    public void markDirectPropertyBackingWrite(ASTNode target) {
        directPropertyBackingWrites.add(target);
    }

    public boolean isDirectPropertyBackingWrite(ASTNode target) {
        return directPropertyBackingWrites.contains(target);
    }

    public void recordHasResolution(HasCheckExpression expr, HasResolution resolution) {
        hasResolutions.put(expr, resolution);
    }

    public Optional<HasResolution> getHasResolution(HasCheckExpression expr) {
        return Optional.ofNullable(hasResolutions.get(expr));
    }

    public void recordHasSetBinding(HasCheckExpression expr, HasSetBinding binding) {
        hasSetBindingsByCheck.put(expr, binding);
    }

    public Optional<HasSetBinding> getHasSetBinding(HasCheckExpression expr) {
        return Optional.ofNullable(hasSetBindingsByCheck.get(expr));
    }

    public void recordHasSetTarget(MemberAccessExpression expr, HasSetBinding binding) {
        resolvedHasSetTargets.put(expr, binding);
    }

    public Optional<HasSetBinding> getHasSetTarget(MemberAccessExpression expr) {
        return Optional.ofNullable(resolvedHasSetTargets.get(expr));
    }

    public void recordStackArrayAllocation(IndexExpression idx, SemanticType elementType) {
        stackArrayIndexAllocations.put(idx, elementType);
    }

    public Optional<CompositeSemanticType> getStackArrayAllocation(IndexExpression idx) {
        SemanticType t = stackArrayIndexAllocations.get(idx);
        return t instanceof CompositeSemanticType c ? Optional.of(c) : Optional.empty();
    }

    public Optional<SemanticType> getStackArrayElementType(IndexExpression idx) {
        return Optional.ofNullable(stackArrayIndexAllocations.get(idx));
    }

    // ==================== Generics Templates & Specializations ====================

    public GenericInstantiator genericInstantiator() {
        return genericInstantiator;
    }

    public void pushTemplateContext(SemanticModel definingModel) {
        if (definingModel != null && definingModel != this) {
            templateContextStack.push(definingModel);
        }
    }

    public void popTemplateContext(SemanticModel definingModel) {
        if (definingModel != null && definingModel != this && !templateContextStack.isEmpty()) {
            templateContextStack.pop();
        }
    }

    public SemanticModel activeTemplateContext() {
        return templateContextStack.peek();
    }

    public void registerBuiltinGenericType(GenericTypeTemplate template) {
        builtinGenericTypes.put(template.name(), template);
    }

    public Optional<GenericTypeTemplate> resolveBuiltinGenericType(String name) {
        return Optional.ofNullable(builtinGenericTypes.get(name));
    }

    public void registerBuiltinGenericFunction(GenericFunctionTemplate template) {
        addUnique(builtinGenericFunctions.computeIfAbsent(template.name(), _ -> new ArrayList<>()), template);
    }

    public List<GenericFunctionTemplate> resolveBuiltinGenericFunctions(String name) {
        List<GenericFunctionTemplate> list = builtinGenericFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public boolean declareGenericType(GenericTypeTemplate template) {
        return genericTypes.putIfAbsent(template.name(), template) == null;
    }

    public Optional<GenericTypeTemplate> resolveLocalGenericType(String name) {
        return Optional.ofNullable(genericTypes.get(name));
    }

    public Collection<GenericTypeTemplate> localGenericTypes() {
        return Collections.unmodifiableCollection(genericTypes.values());
    }

    public void declareGenericFunction(GenericFunctionTemplate template) {
        genericFunctions.computeIfAbsent(template.name(), _ -> new ArrayList<>()).add(template);
    }

    public List<GenericFunctionTemplate> resolveLocalGenericFunctions(String name) {
        List<GenericFunctionTemplate> list = genericFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<GenericFunctionTemplate> localGenericFunctions() {
        List<GenericFunctionTemplate> all = new ArrayList<>();
        for (List<GenericFunctionTemplate> list : genericFunctions.values()) {
            all.addAll(list);
        }
        return Collections.unmodifiableList(all);
    }

    public void addImportedGenericType(GenericTypeTemplate template) {
        addUnique(importedGenericTypes.computeIfAbsent(template.name(), _ -> new ArrayList<>()), template);
    }

    public void addExplicitImportedGenericType(String localName, GenericTypeTemplate template) {
        addUnique(explicitImportedGenericTypes.computeIfAbsent(localName, _ -> new ArrayList<>()), template);
    }

    public List<GenericTypeTemplate> resolveExplicitImportedGenericTypes(String name) {
        List<GenericTypeTemplate> list = explicitImportedGenericTypes.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<GenericTypeTemplate> resolveImportedGenericTypes(String name) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            Optional<GenericTypeTemplate> defLocal = def.resolveLocalGenericType(name);
            if (defLocal.isPresent()) {
                return List.of(defLocal.get());
            }
            List<GenericTypeTemplate> defImp = def.resolveImportedGenericTypes(name);
            if (!defImp.isEmpty()) {
                return defImp;
            }
        }
        List<GenericTypeTemplate> explicit = explicitImportedGenericTypes.get(name);
        if (explicit != null && !explicit.isEmpty()) {
            return List.copyOf(explicit);
        }
        List<GenericTypeTemplate> list = importedGenericTypes.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public void addImportedGenericFunction(GenericFunctionTemplate template) {
        addUnique(importedGenericFunctions.computeIfAbsent(template.name(), _ -> new ArrayList<>()), template);
    }

    public void addExplicitImportedGenericFunction(String localName, GenericFunctionTemplate template) {
        addUnique(explicitImportedGenericFunctions.computeIfAbsent(localName, _ -> new ArrayList<>()), template);
    }

    public List<GenericFunctionTemplate> resolveExplicitImportedGenericFunctions(String name) {
        List<GenericFunctionTemplate> list = explicitImportedGenericFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<GenericFunctionTemplate> resolveImportedGenericFunctions(String name) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            List<GenericFunctionTemplate> defLocal = def.resolveLocalGenericFunctions(name);
            if (!defLocal.isEmpty()) {
                return defLocal;
            }
            List<GenericFunctionTemplate> defImp = def.resolveImportedGenericFunctions(name);
            if (!defImp.isEmpty()) {
                return defImp;
            }
        }
        List<GenericFunctionTemplate> explicit = explicitImportedGenericFunctions.get(name);
        if (explicit != null && !explicit.isEmpty()) {
            return List.copyOf(explicit);
        }
        List<GenericFunctionTemplate> list = importedGenericFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public void recordTypeSpecialization(GenericSpecialization.TypeSpecialization spec) {
        typeSpecializations.add(spec);
        pendingTypeSpecializations.addLast(spec);
    }

    public void recordFunctionSpecialization(GenericSpecialization.FunctionSpecialization spec) {
        functionSpecializations.add(spec);
        pendingFunctionSpecializations.addLast(spec);
        functionSpecBySymbol.put(spec.concreteSymbol(), spec);
    }

    public List<GenericSpecialization.TypeSpecialization> typeSpecializations() {
        return Collections.unmodifiableList(typeSpecializations);
    }

    public List<GenericSpecialization.FunctionSpecialization> functionSpecializations() {
        return Collections.unmodifiableList(functionSpecializations);
    }

    public Optional<GenericSpecialization.FunctionSpecialization> getFunctionSpecialization(FunctionSymbol sym) {
        return Optional.ofNullable(functionSpecBySymbol.get(sym));
    }

    public boolean hasPendingSpecializations() {
        return !pendingTypeSpecializations.isEmpty() || !pendingFunctionSpecializations.isEmpty();
    }

    public List<GenericSpecialization.TypeSpecialization> drainPendingTypeSpecializations() {
        if (pendingTypeSpecializations.isEmpty()) {
            return List.of();
        }
        List<GenericSpecialization.TypeSpecialization> out = new ArrayList<>(pendingTypeSpecializations);
        pendingTypeSpecializations.clear();
        return out;
    }

    public List<GenericSpecialization.FunctionSpecialization> drainPendingFunctionSpecializations() {
        if (pendingFunctionSpecializations.isEmpty()) {
            return List.of();
        }
        List<GenericSpecialization.FunctionSpecialization> out = new ArrayList<>(pendingFunctionSpecializations);
        pendingFunctionSpecializations.clear();
        return out;
    }

    public void registerImportedModuleAlias(String qualifier, SemanticModel target) {
        importedModuleAliases.put(qualifier, target);
        registerReferencedModel(target);
    }

    public void registerReferencedModel(SemanticModel target) {
        if (target == null || target == this) {
            return;
        }
        referencedModelsById.putIfAbsent(target.moduleId(), target);
        for (var entry : target.referencedModelsById.entrySet()) {
            if (!entry.getKey().equals(this.moduleId)) {
                referencedModelsById.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
    }

    public void registerSourceFileStatements(String displayFileName, List<Statement> stmts) {
        if (displayFileName == null || displayFileName.isEmpty() || stmts == null || stmts.isEmpty()) {
            return;
        }
        sourceFileStatements.put(displayFileName, stmts);
        sourceFileByPosIdentity = null;
        sourceFileByPosValue = null;
    }

    public Optional<String> resolveSourceFileName(Position pos) {
        if (pos == null || sourceFileStatements.isEmpty()) {
            return Optional.empty();
        }
        if (sourceFileByPosIdentity == null) {
            Map<Position, String> idMap = new IdentityHashMap<>();
            Map<Position, String> valMap = new HashMap<>();
            for (var entry : sourceFileStatements.entrySet()) {
                collectSourcePositions(
                        entry.getValue(),
                        entry.getKey(),
                        idMap,
                        valMap,
                        Collections.newSetFromMap(new IdentityHashMap<>())
                );
            }
            sourceFileByPosIdentity = idMap;
            sourceFileByPosValue = valMap;
        }
        String byId = sourceFileByPosIdentity.get(pos);
        if (byId != null) {
            return Optional.of(byId);
        }
        return Optional.ofNullable(sourceFileByPosValue.get(pos));
    }

    public Optional<String> resolveSourceFileName(ModuleId originModule, Position pos) {
        if (pos == null) {
            return Optional.empty();
        }
        if (originModule == null || originModule.equals(this.moduleId)) {
            return resolveSourceFileName(pos);
        }
        if (originModule.equals(BuiltinTypes.CORE_MODULE_ID)) {
            return BuiltinTypes.resolveSourceFileName(pos);
        }
        SemanticModel ref = referencedModelsById.get(originModule);
        if (ref != null) {
            return ref.resolveSourceFileName(pos);
        }
        return Optional.empty();
    }

    private static void collectSourcePositions(
            Object node,
            String fileName,
            Map<Position, String> idOut,
            Map<Position, String> valOut,
            Set<Object> visited
    ) {
        if (node == null || !visited.add(node)) {
            return;
        }
        if (node instanceof Position pos) {
            idOut.putIfAbsent(pos, fileName);
            valOut.putIfAbsent(pos, fileName);
            return;
        }
        if (node instanceof Token tok) {
            if (tok.pos() != null) {
                idOut.putIfAbsent(tok.pos(), fileName);
                valOut.putIfAbsent(tok.pos(), fileName);
            }
            return;
        }
        if (node instanceof Iterable<?> it) {
            for (Object child : it) {
                collectSourcePositions(child, fileName, idOut, valOut, visited);
            }
            return;
        }
        if (node instanceof ASTNode ast) {
            Position p = ast.pos();
            if (p != null) {
                idOut.putIfAbsent(p, fileName);
                valOut.putIfAbsent(p, fileName);
            }
        }
        Class<?> cls = node.getClass();
        if (cls.isRecord()) {
            for (RecordComponent rc : cls.getRecordComponents()) {
                try {
                    Object val = rc.getAccessor().invoke(node);
                    if (val instanceof ASTNode || val instanceof Token || val instanceof Position
                            || val instanceof Iterable<?> || (val != null && val.getClass().isRecord())) {
                        collectSourcePositions(val, fileName, idOut, valOut, visited);
                    }
                } catch (ReflectiveOperationException ignored) {
                }
            }
        }
    }

    public Optional<SemanticModel> getImportedModuleAlias(String qualifier) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            Optional<SemanticModel> defAlias = def.getImportedModuleAlias(qualifier);
            if (defAlias.isPresent()) {
                return defAlias;
            }
        }
        return Optional.ofNullable(importedModuleAliases.get(qualifier));
    }

    public Map<String, SemanticModel> importedModuleAliases() {
        return Collections.unmodifiableMap(importedModuleAliases);
    }

    public void registerExternalSymbol(Symbol symbol, ModuleId ownerModule) {
        externalSymbolModules.put(symbol, ownerModule);
    }

    public boolean isExternalSymbol(Symbol symbol) {
        return externalSymbolModules.containsKey(symbol);
    }

    public ModuleId getOwnerModule(Symbol symbol) {
        ModuleId ext = externalSymbolModules.get(symbol);
        if (ext != null) {
            return ext;
        }
        if (symbol instanceof FieldSymbol field) {
            return field.owner().ownerModule();
        }
        if (symbol instanceof TypeSymbol(CompositeSemanticType type)) {
            return type.ownerModule();
        }
        if (symbol instanceof FunctionSymbol fn) {
            CompositeSemanticType owner = memberOwners.get(fn);
            if (owner != null) {
                return owner.ownerModule();
            }
        }
        return moduleId;
    }

    public void registerImportedComposite(CompositeSemanticType composite) {
        registerImportedComposite(composite, null);
    }

    private void registerImportedComposite(CompositeSemanticType composite, SemanticModel sourceModel) {
        if (composite == null) {
            return;
        }
        if (sourceModel != null && sourceModel != this) {
            importedTypeSourceModels.putIfAbsent(composite, sourceModel);
        }
        boolean firstVisit = importedComposites.add(composite);
        boolean needSourceMetadata = sourceModel != null && importedCompositeFullMetadata.add(composite);
        if (!firstVisit && !needSourceMetadata) {
            return;
        }
        if (firstVisit) {
            boolean isLocalNonGeneric = !composite.isGenericSpecialization() && composite.ownerModule().equals(moduleId);
            for (FunctionSymbol ctor : composite.constructors()) {
                if (!memberOwners.containsKey(ctor)) {
                    recordConstructorOwner(ctor, composite);
                }
                if (!isLocalNonGeneric) {
                    registerExternalSymbol(ctor, composite.ownerModule());
                }
            }
            for (FunctionSymbol m : composite.allDeclaredInstanceMethods()) {
                if (!memberOwners.containsKey(m)) {
                    recordMethodOwner(m, composite, false);
                }
                if (!isLocalNonGeneric) {
                    registerExternalSymbol(m, composite.ownerModule());
                }
            }
            for (FunctionSymbol m : composite.allDeclaredStaticMethods()) {
                if (!memberOwners.containsKey(m)) {
                    recordMethodOwner(m, composite, true);
                }
                if (!isLocalNonGeneric) {
                    registerExternalSymbol(m, composite.ownerModule());
                }
            }
            for (CompositeSemanticType.PropertyInfo prop : composite.allDeclaredProperties()) {
                prop.getter().ifPresent(g -> {
                    if (!memberOwners.containsKey(g)) {
                        recordMethodOwner(g, composite, prop.isStatic());
                    }
                    if (!isLocalNonGeneric) {
                        registerExternalSymbol(g, composite.ownerModule());
                    }
                });
                prop.setter().ifPresent(s -> {
                    if (!memberOwners.containsKey(s)) {
                        recordMethodOwner(s, composite, prop.isStatic());
                    }
                    if (!isLocalNonGeneric) {
                        registerExternalSymbol(s, composite.ownerModule());
                    }
                });
            }
        }
        if (needSourceMetadata) {
            for (var entry : sourceModel.memberOwners.entrySet()) {
                if (entry.getValue() == composite) {
                    FunctionSymbol fn = entry.getKey();
                    if (sourceModel.constructors.contains(fn)) {
                        recordConstructorOwner(fn, composite);
                    } else {
                        recordMethodOwner(fn, composite, sourceModel.staticMethods.contains(fn));
                    }
                    registerExternalSymbol(fn, composite.ownerModule());
                }
            }
            for (FieldSymbol field : composite.instanceFields()) {
                if (sourceModel.fieldsWithDefaultValue.contains(field)) {
                    fieldsWithDefaultValue.add(field);
                }
            }
            for (FieldSymbol field : composite.staticFields()) {
                if (sourceModel.fieldsWithDefaultValue.contains(field)) {
                    fieldsWithDefaultValue.add(field);
                }
            }
            sourceModel.getDeprecatedInfo(composite).ifPresent(d -> deprecatedSymbols.put(composite, d));
            for (TypeSymbol nt : sourceModel.getDirectNestedTypes(composite)) {
                String sn = sourceModel.getSimpleTypeName(nt.type());
                declareNestedType(composite, sn, nt);
                registerImportedComposite(nt.type(), sourceModel);
            }
            Map<String, GenericTypeTemplate> srcNestedGen = sourceModel.nestedGenericTypes.get(composite);
            if (srcNestedGen != null) {
                for (var entry : srcNestedGen.entrySet()) {
                    declareNestedGenericType(composite, entry.getKey(), entry.getValue());
                }
            }
        }
        if (composite.superClass().isPresent()) {
            registerImportedComposite(composite.superClass().get(), sourceModel);
        }
        for (CompositeSemanticType iface : composite.interfaces()) {
            registerImportedComposite(iface, sourceModel);
        }
        for (SemanticType typeArg : composite.genericTypeArguments()) {
            registerNestedComposites(typeArg, sourceModel);
        }
        for (FieldSymbol field : composite.instanceFields()) {
            registerNestedComposites(field.type(), sourceModel);
        }
        for (FieldSymbol field : composite.staticFields()) {
            registerNestedComposites(field.type(), sourceModel);
        }
        for (CompositeSemanticType.PropertyInfo prop : composite.allDeclaredProperties()) {
            registerNestedComposites(prop.type(), sourceModel);
        }
        for (FunctionSymbol ctor : composite.constructors()) {
            registerNestedComposites(ctor.signature(), sourceModel);
        }
        for (FunctionSymbol m : composite.allDeclaredInstanceMethods()) {
            registerNestedComposites(m.signature(), sourceModel);
        }
        for (FunctionSymbol m : composite.allDeclaredStaticMethods()) {
            registerNestedComposites(m.signature(), sourceModel);
        }
    }

    private void registerNestedComposites(SemanticType type, SemanticModel sourceModel) {
        if (type == null || type.isError()) {
            return;
        }
        SemanticType unwrapped = QualifiedSemanticType.unwrap(type);
        switch (unwrapped) {
            case CompositeSemanticType nested -> registerImportedComposite(nested, sourceModel);
            case OptionalSemanticType(SemanticType inner) -> registerNestedComposites(inner, sourceModel);
            case PointerSemanticType p -> registerNestedComposites(p.pointee(), sourceModel);
            case ManagedRefSemanticType r -> registerNestedComposites(r.target(), sourceModel);
            case SliceSemanticType s -> registerNestedComposites(s.elementType(), sourceModel);
            case RectangularArraySemanticType r -> registerNestedComposites(r.elementType(), sourceModel);
            case SliceViewSemanticType sv -> registerNestedComposites(sv.elementType(), sourceModel);
            case FixedArraySemanticType fa -> registerNestedComposites(fa.elementType(), sourceModel);
            case FunctionSemanticType f -> {
                registerNestedComposites(f.returnType(), sourceModel);
                for (SemanticType p : f.parameterTypes()) {
                    registerNestedComposites(p, sourceModel);
                }
            }
            default -> {
            }
        }
    }

    public Set<CompositeSemanticType> importedComposites() {
        return Collections.unmodifiableSet(importedComposites);
    }

    public void importTypeMetadata(CompositeSemanticType composite, SemanticModel sourceModel) {
        registerImportedComposite(composite, sourceModel);
    }

    /**
     * Refreshes cached metadata (superclasses, fields, constructors, methods, properties,
     * nested types) for all imported composites after multi-phase declaration collection
     * settles across mutually importing (cyclic) modules.
     */
    public void refreshImportedTypeMetadata() {
        if (importedTypeSourceModels.isEmpty() && importedComposites.isEmpty()) {
            return;
        }
        List<Map.Entry<CompositeSemanticType, SemanticModel>> snapshot =
                new ArrayList<>(importedTypeSourceModels.entrySet());
        List<CompositeSemanticType> bareSnapshot = new ArrayList<>(importedComposites);
        importedComposites.clear();
        importedCompositeFullMetadata.clear();
        for (var entry : snapshot) {
            registerImportedComposite(entry.getKey(), entry.getValue());
        }
        for (CompositeSemanticType comp : bareSnapshot) {
            registerImportedComposite(comp, importedTypeSourceModels.get(comp));
        }
    }

    /**
     * Total count of currently bound imported and re-exported symbols/aliases; used to
     * detect fixed-point convergence during cyclic multi-module import binding.
     */
    public int importedAndExportedSymbolCount() {
        int total = importedModuleAliases.size();
        for (var l : importedVariables.values()) total += l.size();
        for (var l : explicitImportedVariables.values()) total += l.size();
        for (var l : importedFunctions.values()) total += l.size();
        for (var l : explicitImportedFunctions.values()) total += l.size();
        for (var l : importedTypes.values()) total += l.size();
        for (var l : explicitImportedTypes.values()) total += l.size();
        for (var l : importedGenericTypes.values()) total += l.size();
        for (var l : explicitImportedGenericTypes.values()) total += l.size();
        for (var l : importedGenericFunctions.values()) total += l.size();
        for (var l : explicitImportedGenericFunctions.values()) total += l.size();
        for (var l : reExportedVariables.values()) total += l.size();
        for (var l : reExportedFunctions.values()) total += l.size();
        for (var l : reExportedTypes.values()) total += l.size();
        for (var l : reExportedGenericTypes.values()) total += l.size();
        for (var l : reExportedGenericFunctions.values()) total += l.size();
        return total;
    }

    public void addImportedVariable(VariableSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        registerNestedComposites(symbol.type(), null);
        addUnique(importedVariables.computeIfAbsent(symbol.name(), _ -> new ArrayList<>()), symbol);
    }

    public void addImportedFunction(FunctionSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        registerNestedComposites(symbol.signature(), null);
        addUnique(importedFunctions.computeIfAbsent(symbol.name(), _ -> new ArrayList<>()), symbol);
    }

    public void addImportedType(TypeSymbol symbol, SemanticModel sourceModel) {
        registerExternalSymbol(symbol, symbol.type().ownerModule());
        importTypeMetadata(symbol.type(), sourceModel);
        addUnique(importedTypes.computeIfAbsent(symbol.name(), _ -> new ArrayList<>()), symbol);
    }

    public void addExplicitImportedVariable(String localName, VariableSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        registerNestedComposites(symbol.type(), null);
        addUnique(explicitImportedVariables.computeIfAbsent(localName, _ -> new ArrayList<>()), symbol);
    }

    public void addExplicitImportedFunction(String localName, FunctionSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        registerNestedComposites(symbol.signature(), null);
        addUnique(explicitImportedFunctions.computeIfAbsent(localName, _ -> new ArrayList<>()), symbol);
    }

    public void addExplicitImportedType(String localName, TypeSymbol symbol, SemanticModel sourceModel) {
        registerExternalSymbol(symbol, symbol.type().ownerModule());
        importTypeMetadata(symbol.type(), sourceModel);
        addUnique(explicitImportedTypes.computeIfAbsent(localName, _ -> new ArrayList<>()), symbol);
    }

    public List<VariableSymbol> resolveExplicitImportedVariables(String name) {
        List<VariableSymbol> list = explicitImportedVariables.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> resolveExplicitImportedFunctions(String name) {
        List<FunctionSymbol> list = explicitImportedFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<TypeSymbol> resolveExplicitImportedTypes(String name) {
        List<TypeSymbol> list = explicitImportedTypes.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<VariableSymbol> resolveImportedVariables(String name) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            Optional<VariableSymbol> defLocal = def.moduleScope().resolveLocalVariable(name);
            if (defLocal.isPresent()) {
                VariableSymbol v = defLocal.get();
                registerExternalSymbol(v, def.getOwnerModule(v));
                return List.of(v);
            }
            List<VariableSymbol> defImp = def.resolveImportedVariables(name);
            if (!defImp.isEmpty()) {
                for (VariableSymbol v : defImp) {
                    registerExternalSymbol(v, def.getOwnerModule(v));
                }
                return defImp;
            }
        }
        List<VariableSymbol> explicit = explicitImportedVariables.get(name);
        if (explicit != null && !explicit.isEmpty()) {
            return List.copyOf(explicit);
        }
        List<VariableSymbol> list = importedVariables.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<FunctionSymbol> resolveImportedFunctions(String name) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            List<FunctionSymbol> defLocal = def.moduleScope().resolveLocalFunctions(name);
            if (!defLocal.isEmpty()) {
                for (FunctionSymbol fn : defLocal) {
                    registerExternalSymbol(fn, def.getOwnerModule(fn));
                }
                return defLocal;
            }
            List<FunctionSymbol> defImp = def.resolveImportedFunctions(name);
            if (!defImp.isEmpty()) {
                for (FunctionSymbol fn : defImp) {
                    registerExternalSymbol(fn, def.getOwnerModule(fn));
                }
                return defImp;
            }
        }
        List<FunctionSymbol> explicit = explicitImportedFunctions.get(name);
        if (explicit != null && !explicit.isEmpty()) {
            return List.copyOf(explicit);
        }
        List<FunctionSymbol> list = importedFunctions.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public List<TypeSymbol> resolveImportedTypes(String name) {
        SemanticModel def = activeTemplateContext();
        if (def != null) {
            Optional<TypeSymbol> defLocal = def.moduleScope().resolveLocalType(name);
            if (defLocal.isPresent()) {
                TypeSymbol ts = defLocal.get();
                registerExternalSymbol(ts, ts.type().ownerModule());
                importTypeMetadata(ts.type(), def);
                return List.of(ts);
            }
            List<TypeSymbol> defImp = def.resolveImportedTypes(name);
            if (!defImp.isEmpty()) {
                for (TypeSymbol ts : defImp) {
                    registerExternalSymbol(ts, ts.type().ownerModule());
                    importTypeMetadata(ts.type(), def);
                }
                return defImp;
            }
        }
        List<TypeSymbol> explicit = explicitImportedTypes.get(name);
        if (explicit != null && !explicit.isEmpty()) {
            return List.copyOf(explicit);
        }
        List<TypeSymbol> list = importedTypes.get(name);
        return list == null ? List.of() : List.copyOf(list);
    }

    public Map<String, List<VariableSymbol>> allImportedVariables() {
        Map<String, List<VariableSymbol>> out = new LinkedHashMap<>(importedVariables);
        out.putAll(explicitImportedVariables);
        return Collections.unmodifiableMap(out);
    }

    public Map<String, List<FunctionSymbol>> allImportedFunctions() {
        Map<String, List<FunctionSymbol>> out = new LinkedHashMap<>(importedFunctions);
        out.putAll(explicitImportedFunctions);
        return Collections.unmodifiableMap(out);
    }

    public Map<String, List<TypeSymbol>> allImportedTypes() {
        Map<String, List<TypeSymbol>> out = new LinkedHashMap<>(importedTypes);
        out.putAll(explicitImportedTypes);
        return Collections.unmodifiableMap(out);
    }

    public Map<String, List<GenericTypeTemplate>> allImportedGenericTypes() {
        Map<String, List<GenericTypeTemplate>> out = new LinkedHashMap<>(importedGenericTypes);
        out.putAll(explicitImportedGenericTypes);
        return Collections.unmodifiableMap(out);
    }

    public Map<String, List<GenericFunctionTemplate>> allImportedGenericFunctions() {
        Map<String, List<GenericFunctionTemplate>> out = new LinkedHashMap<>(importedGenericFunctions);
        out.putAll(explicitImportedGenericFunctions);
        return Collections.unmodifiableMap(out);
    }

    public void addReExportedVariable(String exportedName, VariableSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        List<ExportedVariable> list = reExportedVariables.computeIfAbsent(exportedName, _ -> new ArrayList<>());
        for (ExportedVariable ev : list) {
            if (ev.symbol() == symbol) return;
        }
        list.add(new ExportedVariable(exportedName, symbol, ownerModule));
    }

    public void addReExportedFunction(String exportedName, FunctionSymbol symbol, ModuleId ownerModule) {
        registerExternalSymbol(symbol, ownerModule);
        List<ExportedFunction> list = reExportedFunctions.computeIfAbsent(exportedName, _ -> new ArrayList<>());
        for (ExportedFunction ef : list) {
            if (ef.symbol() == symbol) return;
        }
        list.add(new ExportedFunction(exportedName, symbol, ownerModule));
    }

    public void addReExportedType(String exportedName, TypeSymbol symbol, SemanticModel sourceModel) {
        registerExternalSymbol(symbol, symbol.type().ownerModule());
        importTypeMetadata(symbol.type(), sourceModel);
        List<ExportedType> list = reExportedTypes.computeIfAbsent(exportedName, _ -> new ArrayList<>());
        for (ExportedType et : list) {
            if (et.symbol() == symbol) return;
        }
        list.add(new ExportedType(exportedName, symbol, sourceModel));
    }

    public void addReExportedGenericType(String exportedName, GenericTypeTemplate template) {
        List<ExportedGenericType> list = reExportedGenericTypes.computeIfAbsent(exportedName, _ -> new ArrayList<>());
        for (ExportedGenericType eg : list) {
            if (eg.template() == template) return;
        }
        list.add(new ExportedGenericType(exportedName, template));
    }

    public void addReExportedGenericFunction(String exportedName, GenericFunctionTemplate template) {
        List<ExportedGenericFunction> list = reExportedGenericFunctions.computeIfAbsent(exportedName, _ -> new ArrayList<>());
        for (ExportedGenericFunction eg : list) {
            if (eg.template() == template) return;
        }
        list.add(new ExportedGenericFunction(exportedName, template));
    }

    public List<ExportedVariable> allExportedVariables() {
        List<ExportedVariable> out = new ArrayList<>();
        Set<String> localNames = new HashSet<>();
        for (VariableSymbol v : moduleScope.localVariables()) {
            localNames.add(v.name());
            out.add(new ExportedVariable(v.name(), v, moduleId));
        }
        for (List<ExportedVariable> list : reExportedVariables.values()) {
            for (ExportedVariable ev : list) {
                if (!localNames.contains(ev.exportedName())) {
                    out.add(ev);
                }
            }
        }
        return out;
    }

    public List<ExportedFunction> allExportedFunctions() {
        List<ExportedFunction> out = new ArrayList<>();
        for (FunctionSymbol f : moduleScope.localFunctions()) {
            if (!"main".equals(f.name())) {
                out.add(new ExportedFunction(f.name(), f, moduleId));
            }
        }
        for (List<ExportedFunction> list : reExportedFunctions.values()) {
            out.addAll(list);
        }
        return out;
    }

    public List<ExportedType> allExportedTypes() {
        List<ExportedType> out = new ArrayList<>();
        Set<String> localNames = new HashSet<>();
        for (TypeSymbol t : moduleScope.localTypes()) {
            localNames.add(t.name());
            out.add(new ExportedType(t.name(), t, this));
        }
        for (List<ExportedType> list : reExportedTypes.values()) {
            for (ExportedType et : list) {
                if (!localNames.contains(et.exportedName())) {
                    out.add(et);
                }
            }
        }
        return out;
    }

    public List<ExportedGenericType> allExportedGenericTypes() {
        List<ExportedGenericType> out = new ArrayList<>();
        Set<String> localNames = new HashSet<>();
        for (GenericTypeTemplate gt : localGenericTypes()) {
            localNames.add(gt.name());
            out.add(new ExportedGenericType(gt.name(), gt));
        }
        for (List<ExportedGenericType> list : reExportedGenericTypes.values()) {
            for (ExportedGenericType eg : list) {
                if (!localNames.contains(eg.exportedName())) {
                    out.add(eg);
                }
            }
        }
        return out;
    }

    public List<ExportedGenericFunction> allExportedGenericFunctions() {
        List<ExportedGenericFunction> out = new ArrayList<>();
        for (GenericFunctionTemplate gf : localGenericFunctions()) {
            out.add(new ExportedGenericFunction(gf.name(), gf));
        }
        for (List<ExportedGenericFunction> list : reExportedGenericFunctions.values()) {
            out.addAll(list);
        }
        return out;
    }

    public Optional<ExportedVariable> resolveExportedVariable(String name) {
        Optional<VariableSymbol> local = moduleScope.resolveLocalVariable(name);
        if (local.isPresent()) {
            return Optional.of(new ExportedVariable(name, local.get(), moduleId));
        }
        List<ExportedVariable> list = reExportedVariables.get(name);
        return (list != null && list.size() == 1) ? Optional.of(list.getFirst()) : Optional.empty();
    }

    public List<ExportedFunction> resolveExportedFunctions(String name) {
        List<ExportedFunction> out = new ArrayList<>();
        for (FunctionSymbol f : moduleScope.resolveLocalFunctions(name)) {
            if (!"main".equals(f.name())) {
                out.add(new ExportedFunction(name, f, moduleId));
            }
        }
        List<ExportedFunction> re = reExportedFunctions.get(name);
        if (re != null) {
            out.addAll(re);
        }
        return out;
    }

    public Optional<ExportedType> resolveExportedType(String name) {
        Optional<TypeSymbol> local = moduleScope.resolveLocalType(name);
        if (local.isPresent()) {
            return Optional.of(new ExportedType(name, local.get(), this));
        }
        List<ExportedType> list = reExportedTypes.get(name);
        return (list != null && list.size() == 1) ? Optional.of(list.getFirst()) : Optional.empty();
    }

    public Optional<GenericTypeTemplate> resolveExportedGenericType(String name) {
        Optional<GenericTypeTemplate> local = resolveLocalGenericType(name);
        if (local.isPresent()) {
            return local;
        }
        List<ExportedGenericType> list = reExportedGenericTypes.get(name);
        return (list != null && list.size() == 1) ? Optional.of(list.getFirst().template()) : Optional.empty();
    }

    public List<GenericFunctionTemplate> resolveExportedGenericFunctions(String name) {
        List<GenericFunctionTemplate> out = new ArrayList<>(resolveLocalGenericFunctions(name));
        List<ExportedGenericFunction> re = reExportedGenericFunctions.get(name);
        if (re != null) {
            for (ExportedGenericFunction eg : re) {
                addUnique(out, eg.template());
            }
        }
        return out;
    }

    public Optional<FunctionSymbol> findLocalOrReExportedUnsafeVariant(FunctionSymbol safeFn) {
        if (safeFn == null || safeFn.isExtern()) {
            return Optional.empty();
        }
        return findLocalOrReExportedUnsafeVariant(safeFn, getOwnerModule(safeFn));
    }

    public Optional<FunctionSymbol> findLocalOrReExportedUnsafeVariant(FunctionSymbol safeFn, ModuleId safeOwnerModule) {
        if (safeFn == null || safeFn.isExtern()) {
            return Optional.empty();
        }
        FunctionSymbol direct = unsafeFunctionVariants.get(safeFn);
        if (direct != null) {
            return Optional.of(direct);
        }
        if (moduleId.equals(safeOwnerModule)) {
            Optional<FunctionSymbol> local = moduleScope.findLocalUnsafeVariant(safeFn);
            if (local.isPresent()) {
                return local;
            }
        }
        for (List<ExportedFunction> list : reExportedFunctions.values()) {
            for (ExportedFunction ef : list) {
                FunctionSymbol f = ef.symbol();
                if (f.isUnsafeCall()
                        && ef.ownerModule().equals(safeOwnerModule)
                        && f.name().equals(safeFn.name())
                        && f.hasSameParameterSignature(safeFn)) {
                    return Optional.of(f);
                }
            }
        }
        return Optional.empty();
    }

    private static <T> void addUnique(List<T> list, T item) {
        for (T existing : list) {
            if (existing == item) {
                return;
            }
        }
        list.add(item);
    }

    public void setModuleInitFunctionName(String name) {
        this.moduleInitFunctionName = name;
    }

    public Optional<String> getModuleInitFunctionName() {
        return Optional.ofNullable(moduleInitFunctionName);
    }

    public void setDependencyInitFunctions(List<String> initFunctions) {
        dependencyInitFunctions.clear();
        dependencyInitFunctions.addAll(initFunctions);
    }

    public List<String> dependencyInitFunctions() {
        return Collections.unmodifiableList(dependencyInitFunctions);
    }

    public void recordCatchPlan(TryStatement.CatchClause clause, CatchPlan plan) {
        catchPlans.put(clause, plan);
    }

    public Optional<CatchPlan> getCatchPlan(TryStatement.CatchClause clause) {
        return Optional.ofNullable(catchPlans.get(clause));
    }

    public void recordTryResource(VariableDeclarationStatement resourceDecl, VariableSymbol symbol) {
        tryResources.put(resourceDecl, symbol);
    }

    public Optional<VariableSymbol> getTryResource(VariableDeclarationStatement resourceDecl) {
        return Optional.ofNullable(tryResources.get(resourceDecl));
    }

    public void recordNewBraceTarget(NewBraceExpression expr, CompositeSemanticType target) {
        newBraceTargets.put(expr, target);
    }

    public Optional<CompositeSemanticType> getNewBraceTarget(NewBraceExpression expr) {
        return Optional.ofNullable(newBraceTargets.get(expr));
    }

    public void recordDummySetValueType(CallExpression call, SemanticType valueType) {
        dummySetValueTypes.put(call, valueType);
    }

    public Optional<SemanticType> getDummySetValueType(CallExpression call) {
        return Optional.ofNullable(dummySetValueTypes.get(call));
    }

    public void recordSpecializationHasBindings(ASTNode clonedAst, List<GenericHasBinding> bindings) {
        if (!bindings.isEmpty()) {
            specializationHasBindings.put(clonedAst, List.copyOf(bindings));
        }
    }

    public List<GenericHasBinding> getSpecializationHasBindings(ASTNode clonedAst) {
        List<GenericHasBinding> list = specializationHasBindings.get(clonedAst);
        return list == null ? List.of() : list;
    }

    public void recordTypeHasBindings(CompositeSemanticType type, List<GenericHasBinding> bindings) {
        if (!bindings.isEmpty()) {
            typeHasBindings.put(type, List.copyOf(bindings));
        }
    }

    public List<GenericHasBinding> getTypeHasBindings(CompositeSemanticType type) {
        List<GenericHasBinding> list = typeHasBindings.get(type);
        return list == null ? List.of() : list;
    }

    public void recordGenericHasTarget(MemberAccessExpression expr, GenericHasBinding binding) {
        resolvedGenericHasTargets.put(expr, binding);
    }

    public Optional<GenericHasBinding> getGenericHasTarget(MemberAccessExpression expr) {
        return Optional.ofNullable(resolvedGenericHasTargets.get(expr));
    }

    public enum ForEachKind {
        SLICE,
        SLICE_VIEW,
        FIXED_ARRAY,
        RECT_ARRAY,
        STRING_UTF8,
        ITERABLE
    }

    public record ForEachPlan(
            ForEachKind kind,
            SemanticType iterableType,
            boolean autoDereferenced,
            SemanticType sourceElementType,
            VariableSymbol indexSymbol,
            VariableSymbol elementSymbol,
            FunctionSymbol iteratorMethod,
            CompositeSemanticType iteratorType,
            FunctionSymbol hasNextMethod,
            FunctionSymbol nextMethod
    ) {
    }

    public void recordForEachPlan(ForEachStatement stmt, ForEachPlan plan) {
        forEachPlans.put(stmt, plan);
    }

    public Optional<ForEachPlan> getForEachPlan(ForEachStatement stmt) {
        return Optional.ofNullable(forEachPlans.get(stmt));
    }

    public void recordReinterpretedBinaryStatement(VariableDeclarationStatement stmt, BinaryExpression expr) {
        reinterpretedBinaryStatements.put(stmt, expr);
    }

    public Optional<BinaryExpression> getReinterpretedBinaryStatement(VariableDeclarationStatement stmt) {
        return Optional.ofNullable(reinterpretedBinaryStatements.get(stmt));
    }
}
