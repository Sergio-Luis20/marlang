package com.mar.compiler.semantic.model;

import com.mar.compiler.ast.ASTNode;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.ast.concrete.type.MarType;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.CastKind;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;
import com.mar.compiler.semantic.type.TargetLayout;

import java.util.*;

public final class SemanticModel {

    private final TargetLayout layout;
    private final DiagnosticBag diagnostics = new DiagnosticBag();
    private final Scope moduleScope = new Scope(ScopeKind.MODULE, null);

    private final Map<Expression, SemanticType> expressionTypes = new IdentityHashMap<>();
    private final Map<MarType, SemanticType> resolvedTypes = new IdentityHashMap<>();
    private final Map<ASTNode, Symbol> resolvedSymbols = new IdentityHashMap<>();
    private final Map<MemberAccessExpression, ResolvedMember> resolvedMembers = new IdentityHashMap<>();
    private final Map<CastExpression, CastKind> castKinds = new IdentityHashMap<>();
    private final Map<LiteralExpression, DecodedLiteral> decodedLiterals = new IdentityHashMap<>();
    private final Map<BinaryExpression, String> foldedStrings = new IdentityHashMap<>();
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
    private final Map<IndexExpression, CompositeSemanticType> stackArrayIndexAllocations = new IdentityHashMap<>();

    private FunctionSymbol mainFunction;

    public SemanticModel(TargetLayout layout) {
        this.layout = Objects.requireNonNull(layout, "layout cannot be null");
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

    public void recordStackArrayAllocation(IndexExpression idx, CompositeSemanticType elementType) {
        stackArrayIndexAllocations.put(idx, elementType);
    }

    public Optional<CompositeSemanticType> getStackArrayAllocation(IndexExpression idx) {
        return Optional.ofNullable(stackArrayIndexAllocations.get(idx));
    }
}