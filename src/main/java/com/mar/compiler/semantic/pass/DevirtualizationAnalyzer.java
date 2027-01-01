package com.mar.compiler.semantic.pass;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AsmBinding;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.semantic.model.GenericSpecialization;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.ErrorType;
import com.mar.compiler.semantic.type.QualifiedSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.*;

/**
 * Sound 3-level static devirtualization pass executed after {@link FlowValidator}:
 * <ol>
 *   <li><b>Level 1 ({@code sealed} leaf classes):</b> Any concrete {@code sealed} class with no
 *       {@code permits} and no subclasses in its declaring module is effectively final; all calls
 *       on values statically typed as that class (including {@code is Leaf x} bindings and
 *       {@code this}) devirtualize to direct calls.</li>
 *   <li><b>Level 2 (effectively-{@code const} local variables):</b> Local variables initialized
 *       from an exact concrete class expression (e.g. {@code List<int> xs = new ArrayList<>();})
 *       that are never reassigned, never have their address taken, and are never mutated in a
 *       captured lambda retain their exact runtime class in {@link SemanticModel}.</li>
 *   <li><b>Level 3 ({@code const} instance fields on {@code class} types):</b> Non-static
 *       {@code const} fields whose inline initializer (or all non-delegating constructors)
 *       unanimously assign the same exact concrete class record that class directly on
 *       {@link FieldSymbol}, enabling direct calls across methods and across modules.</li>
 * </ol>
 */
public final class DevirtualizationAnalyzer {

    private final SemanticModel model;

    public DevirtualizationAnalyzer(SemanticModel model) {
        this.model = model;
    }

    public void analyze(List<Statement> topLevelDeclarations) {
        if (model.hasErrors()) {
            return;
        }

        // Phase 1: Analyze `const` instance fields on all classes first so local/method analyses
        // in Phase 2 can immediately observe proven field types (even across sibling classes).
        List<ClassDeclarationStatement> allClasses = new ArrayList<>();
        collectClassDeclarations(topLevelDeclarations, allClasses);
        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            if (spec.clonedAst() instanceof ClassDeclarationStatement cls) {
                allClasses.add(cls);
                collectClassDeclarations(cls.members(), allClasses);
            }
        }
        // Run fixed point (max 3 iterations) so const fields initialized from another const field propagate cleanly.
        for (int iter = 0; iter < 3; iter++) {
            boolean changed = false;
            for (ClassDeclarationStatement cls : allClasses) {
                if (analyzeClassConstFields(cls)) {
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }

        // Phase 2: Analyze effectively-const local variables in all executable bodies.
        for (Statement stmt : topLevelDeclarations) {
            analyzeTopLevelOrMember(stmt, null);
        }
        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            analyzeTopLevelOrMember(spec.clonedAst(), null);
        }
        for (GenericSpecialization.FunctionSpecialization spec : model.functionSpecializations()) {
            if (spec.clonedAst().body() != null) {
                analyzeExecutableBody(spec.clonedAst().body(), spec.template().ownerType());
            }
        }
    }

    private void collectClassDeclarations(List<Statement> stmts, List<ClassDeclarationStatement> out) {
        for (Statement stmt : stmts) {
            switch (stmt) {
                case ClassDeclarationStatement cls when !cls.isGeneric() -> {
                    out.add(cls);
                    collectClassDeclarations(cls.members(), out);
                }
                case StructDeclarationStatement s when !s.isGeneric() -> collectClassDeclarations(s.members(), out);
                case UnionDeclarationStatement u when !u.isGeneric() -> collectClassDeclarations(u.members(), out);
                case InterfaceDeclarationStatement i when !i.isGeneric() -> collectClassDeclarations(i.members(), out);
                case EnumDeclarationStatement en -> {
                    collectClassDeclarations(en.members(), out);
                    for (EnumVariant v : en.variants()) {
                        collectClassDeclarations(v.members(), out);
                    }
                }
                default -> {
                }
            }
        }
    }

    // ==================== Level 3: Const Instance Fields on Classes ====================

    private boolean analyzeClassConstFields(ClassDeclarationStatement clsDecl) {
        Optional<Symbol> symOpt = model.getSymbol(clsDecl);
        if (symOpt.isEmpty() || !(symOpt.get().type() instanceof CompositeSemanticType owner) || !owner.isClass()) {
            return false;
        }

        Map<FieldSymbol, VariableDeclarator> candidateFields = new LinkedHashMap<>();
        List<ConstructorDeclarationStatement> constructors = new ArrayList<>();
        for (Statement member : clsDecl.members()) {
            if (member instanceof VariableDeclarationStatement varDecl) {
                for (VariableDeclarator declarator : varDecl.declarators()) {
                    Optional<FieldSymbol> fOpt = model.getFieldDeclaration(declarator);
                    if (fOpt.isEmpty()) {
                        continue;
                    }
                    FieldSymbol field = fOpt.get();
                    if (field.isStatic() || !field.isConst() || field.exactConcreteType() != null) {
                        continue;
                    }
                    SemanticType ft = QualifiedSemanticType.unwrap(field.type());
                    if (ft instanceof CompositeSemanticType comp && (comp.isInterface() || (comp.isClass() && !comp.isEffectivelyFinalClass()))) {
                        candidateFields.put(field, declarator);
                    }
                }
            } else if (member instanceof ConstructorDeclarationStatement ctor && ctor.body() != null) {
                constructors.add(ctor);
            }
        }

        if (candidateFields.isEmpty()) {
            return false;
        }

        // Pre-analyze local variables in each constructor so `ArrayList<int> tmp = new ArrayList<>(); this.list = tmp;` resolves.
        for (ConstructorDeclarationStatement ctor : constructors) {
            analyzeExecutableBody(ctor.body(), owner);
        }

        boolean changed = false;
        for (var entry : candidateFields.entrySet()) {
            FieldSymbol field = entry.getKey();
            VariableDeclarator declarator = entry.getValue();

            CompositeSemanticType proven = inferConstFieldExactClass(owner, field, declarator, constructors);
            if (proven != null) {
                field.setExactConcreteType(proven);
                changed = true;
            }
        }
        return changed;
    }

    private CompositeSemanticType inferConstFieldExactClass(
            CompositeSemanticType owner,
            FieldSymbol field,
            VariableDeclarator declarator,
            List<ConstructorDeclarationStatement> constructors
    ) {
        // Case A: Field has an inline initializer on a non-record class -> constructors cannot overwrite it.
        if (declarator.initializer() != null && !owner.isRecord()) {
            return resolveExactClass(model, declarator.initializer(), owner);
        }

        // Case B: Initialized in constructors (and/or inline default on record classes).
        if (constructors.isEmpty()) {
            return null;
        }

        CompositeSemanticType agreed = null;
        if (declarator.initializer() != null) {
            agreed = resolveExactClass(model, declarator.initializer(), owner);
            if (agreed == null) {
                return null;
            }
        }

        boolean sawNonDelegatingCtor = false;
        for (ConstructorDeclarationStatement ctor : constructors) {
            boolean delegatesViaThis = isDelegatingThisConstructor(ctor);
            List<Expression> rhsValues = new ArrayList<>();
            boolean[] unsafeCaptureOrAddr = { false };
            collectFieldWritesInStmt(ctor.body(), field, rhsValues, unsafeCaptureOrAddr);
            if (unsafeCaptureOrAddr[0]) {
                return null;
            }

            if (delegatesViaThis) {
                // Pure delegation (`this(...)`) relies on the target constructor; if it also writes `field`, validate those writes.
                for (Expression rhs : rhsValues) {
                    CompositeSemanticType rhsExact = resolveExactClass(model, rhs, owner);
                    if (rhsExact == null) {
                        return null;
                    }
                    if (agreed == null) {
                        agreed = rhsExact;
                    } else if (agreed != rhsExact) {
                        return null;
                    }
                }
                continue;
            }

            sawNonDelegatingCtor = true;
            if (rhsValues.isEmpty() && declarator.initializer() == null) {
                // This constructor never initializes `field` -> remains null, cannot prove concrete class.
                return null;
            }
            for (Expression rhs : rhsValues) {
                CompositeSemanticType rhsExact = resolveExactClass(model, rhs, owner);
                if (rhsExact == null) {
                    return null;
                }
                if (agreed == null) {
                    agreed = rhsExact;
                } else if (agreed != rhsExact) {
                    return null;
                }
            }
        }

        return (sawNonDelegatingCtor || declarator.initializer() != null) ? agreed : null;
    }

    private boolean isDelegatingThisConstructor(ConstructorDeclarationStatement ctor) {
        if (ctor.body() == null) {
            return false;
        }
        List<Statement> stmts = ctor.body().statements();
        int explicitIdx = model.getConstructorExplicitCallIndex(ctor);
        if (explicitIdx >= 0 && explicitIdx < stmts.size()) {
            Statement s = stmts.get(explicitIdx);
            if (s instanceof ExpressionStatement(Expression e) && e instanceof CallExpression call) {
                return model.isThisCall(call);
            }
        }
        if (!stmts.isEmpty()
                && stmts.getFirst() instanceof ExpressionStatement(Expression firstExpr)
                && firstExpr instanceof CallExpression firstCall) {
            return model.isThisCall(firstCall);
        }
        return false;
    }

    private boolean isDirectOwnFieldTarget(Expression target, FieldSymbol field) {
        if (target instanceof IdentifierExpression id) {
            return model.getSymbol(id).map(s -> s == field).orElse(false);
        }
        if (target instanceof MemberAccessExpression mem && mem.object() instanceof ThisExpression) {
            return model.getResolvedField(mem).map(f -> f == field).orElse(false);
        }
        return false;
    }

    private void collectFieldWritesInStmt(Statement stmt, FieldSymbol field, List<Expression> rhsOut, boolean[] unsafeOut) {
        if (stmt == null || unsafeOut[0]) {
            return;
        }
        switch (stmt) {
            case BlockStatement b -> {
                for (Statement s : b.statements()) collectFieldWritesInStmt(s, field, rhsOut, unsafeOut);
            }
            case SafetyBlockStatement sb -> collectFieldWritesInStmt(sb.body(), field, rhsOut, unsafeOut);
            case DeferStatement df -> collectFieldWritesInStmt(df.body(), field, rhsOut, unsafeOut);
            case SynchronizedStatement ss -> {
                collectFieldWritesInExpr(ss.lockExpression(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(ss.body(), field, rhsOut, unsafeOut);
            }
            case ExpressionStatement es -> collectFieldWritesInExpr(es.expression(), field, rhsOut, unsafeOut);
            case VariableDeclarationStatement vd -> {
                for (VariableDeclarator d : vd.declarators()) {
                    collectFieldWritesInExpr(d.initializer(), field, rhsOut, unsafeOut);
                }
            }
            case IfStatement i -> {
                if (i.isConst()) {
                    var dec = model.getConstIfDecision(i);
                    if (dec.isPresent()) {
                        if (dec.get()) {
                            collectFieldWritesInStmt(i.thenBranch(), field, rhsOut, unsafeOut);
                        } else {
                            collectFieldWritesInStmt(i.elseBranch(), field, rhsOut, unsafeOut);
                        }
                        break;
                    }
                }
                collectFieldWritesInExpr(i.condition(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(i.thenBranch(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(i.elseBranch(), field, rhsOut, unsafeOut);
            }
            case WhileStatement w -> {
                collectFieldWritesInExpr(w.condition(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(w.body(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(w.elseBody(), field, rhsOut, unsafeOut);
            }
            case DoWhileStatement dw -> {
                collectFieldWritesInStmt(dw.body(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(dw.condition(), field, rhsOut, unsafeOut);
            }
            case ForStatement f -> {
                collectFieldWritesInStmt(f.initializer(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(f.condition(), field, rhsOut, unsafeOut);
                for (Expression u : f.updates()) collectFieldWritesInExpr(u, field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(f.body(), field, rhsOut, unsafeOut);
            }
            case ForEachStatement fe -> {
                collectFieldWritesInExpr(fe.iterable(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(fe.body(), field, rhsOut, unsafeOut);
            }
            case SwitchStatement sw -> {
                collectFieldWritesInExpr(sw.condition(), field, rhsOut, unsafeOut);
                for (SwitchCase c : sw.cases()) {
                    if (c.hasGuard()) collectFieldWritesInExpr(c.guard(), field, rhsOut, unsafeOut);
                    for (Statement s : c.statements()) collectFieldWritesInStmt(s, field, rhsOut, unsafeOut);
                }
            }
            case ReturnStatement r -> collectFieldWritesInExpr(r.value(), field, rhsOut, unsafeOut);
            case YieldStatement y -> collectFieldWritesInExpr(y.expression(), field, rhsOut, unsafeOut);
            case ThrowStatement t -> collectFieldWritesInExpr(t.expression(), field, rhsOut, unsafeOut);
            case LabeledStatement l -> collectFieldWritesInStmt(l.statement(), field, rhsOut, unsafeOut);
            case TryStatement tr -> {
                for (Statement res : tr.resources()) collectFieldWritesInStmt(res, field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(tr.tryBlock(), field, rhsOut, unsafeOut);
                for (var cc : tr.catchClauses()) collectFieldWritesInStmt(cc.body(), field, rhsOut, unsafeOut);
                collectFieldWritesInStmt(tr.finallyBlock(), field, rhsOut, unsafeOut);
            }
            default -> {
            }
        }
    }

    private void collectFieldWritesInExpr(Expression expr, FieldSymbol field, List<Expression> rhsOut, boolean[] unsafeOut) {
        if (expr == null || unsafeOut[0]) {
            return;
        }
        switch (expr) {
            case AssignmentExpression a -> {
                if (isDirectOwnFieldTarget(a.target(), field)) {
                    TokenType op = a.operator().type();
                    if (op == TokenType.ASSIGN || op == TokenType.DOUBLE_QUESTION_EQ) {
                        rhsOut.add(a.value());
                    } else {
                        unsafeOut[0] = true;
                    }
                } else {
                    collectFieldWritesInExpr(a.target(), field, rhsOut, unsafeOut);
                }
                collectFieldWritesInExpr(a.value(), field, rhsOut, unsafeOut);
            }
            case UnaryExpression u -> {
                if (u.operator().type() == TokenType.AMPERSAND && isDirectOwnFieldTarget(u.operand(), field)) {
                    unsafeOut[0] = true;
                    return;
                }
                collectFieldWritesInExpr(u.operand(), field, rhsOut, unsafeOut);
            }
            case BinaryExpression b -> {
                collectFieldWritesInExpr(b.left(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(b.right(), field, rhsOut, unsafeOut);
            }
            case TernaryExpression t -> {
                collectFieldWritesInExpr(t.condition(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(t.thenBranch(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(t.elseBranch(), field, rhsOut, unsafeOut);
            }
            case CallExpression c -> {
                collectFieldWritesInExpr(c.callee(), field, rhsOut, unsafeOut);
                for (Expression arg : c.arguments()) collectFieldWritesInExpr(arg, field, rhsOut, unsafeOut);
            }
            case MemberAccessExpression m -> collectFieldWritesInExpr(m.object(), field, rhsOut, unsafeOut);
            case IndexExpression i -> {
                collectFieldWritesInExpr(i.target(), field, rhsOut, unsafeOut);
                for (Expression ix : i.indices()) collectFieldWritesInExpr(ix, field, rhsOut, unsafeOut);
            }
            case SliceExpression s -> {
                collectFieldWritesInExpr(s.target(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(s.start(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(s.end(), field, rhsOut, unsafeOut);
            }
            case CastExpression c -> collectFieldWritesInExpr(c.expression(), field, rhsOut, unsafeOut);
            case NullAssertionExpression n -> collectFieldWritesInExpr(n.expression(), field, rhsOut, unsafeOut);
            case TypeCheckExpression tc -> collectFieldWritesInExpr(tc.expression(), field, rhsOut, unsafeOut);
            case AsBindingExpression ab -> collectFieldWritesInExpr(ab.expression(), field, rhsOut, unsafeOut);
            case PipelineExpression p -> {
                collectFieldWritesInExpr(p.left(), field, rhsOut, unsafeOut);
                collectFieldWritesInExpr(p.right(), field, rhsOut, unsafeOut);
            }
            case BlockExpression b -> {
                for (Statement s : b.statements()) collectFieldWritesInStmt(s, field, rhsOut, unsafeOut);
            }
            case SafetyBlockExpression sb -> {
                for (Statement s : sb.statements()) collectFieldWritesInStmt(s, field, rhsOut, unsafeOut);
            }
            case LambdaExpression le -> {
                if (le.isBlockBody()) collectFieldWritesInStmt(le.blockBody(), field, rhsOut, unsafeOut);
                else collectFieldWritesInExpr(le.expressionBody(), field, rhsOut, unsafeOut);
            }
            case AwaitExpression aw -> collectFieldWritesInExpr(aw.operand(), field, rhsOut, unsafeOut);
            case AsyncBlockExpression ab -> collectFieldWritesInStmt(ab.body(), field, rhsOut, unsafeOut);
            case SwapExpression sw -> {
                collectFieldWritesInExpr(sw.executor(), field, rhsOut, unsafeOut);
                if (sw.isArrowExpression()) collectFieldWritesInExpr(sw.arrowExpression(), field, rhsOut, unsafeOut);
                else collectFieldWritesInStmt(sw.body(), field, rhsOut, unsafeOut);
            }
            case NewObjectExpression no -> {
                for (Expression a : no.arguments()) collectFieldWritesInExpr(a, field, rhsOut, unsafeOut);
            }
            case NewArrayExpression na -> {
                for (Expression d : na.dimensions()) collectFieldWritesInExpr(d, field, rhsOut, unsafeOut);
            }
            case NewValueExpression nv -> collectFieldWritesInExpr(nv.value(), field, rhsOut, unsafeOut);
            case NewBraceExpression nb -> collectFieldWritesInExpr(nb.initializer(), field, rhsOut, unsafeOut);
            case InitializerExpression in -> {
                for (var f : in.fields()) collectFieldWritesInExpr(f.value(), field, rhsOut, unsafeOut);
            }
            case DummyLiteralExpression dl -> {
                for (var f : dl.fields()) collectFieldWritesInExpr(f.value(), field, rhsOut, unsafeOut);
            }
            case StringInterpolationExpression si -> {
                for (Expression e : si.expressions()) collectFieldWritesInExpr(e, field, rhsOut, unsafeOut);
            }
            case AsmExpression asm -> {
                for (AsmBinding b : asm.bindings()) {
                    if (b.direction() != AsmBinding.Direction.IN && isDirectOwnFieldTarget(b.expression(), field)) {
                        unsafeOut[0] = true;
                        return;
                    }
                    collectFieldWritesInExpr(b.expression(), field, rhsOut, unsafeOut);
                }
            }
            default -> {
            }
        }
    }

    // ==================== Level 2: Effectively-Const Local Variables ====================

    private void analyzeTopLevelOrMember(Statement stmt, CompositeSemanticType enclosingType) {
        switch (stmt) {
            case FunctionDeclarationStatement fn when !fn.isGeneric() && fn.body() != null ->
                    analyzeExecutableBody(fn.body(), enclosingType);
            case ConstructorDeclarationStatement ctor when ctor.body() != null ->
                    analyzeExecutableBody(ctor.body(), enclosingType);
            case PropertyDeclarationStatement prop -> {
                for (PropertyAccessor acc : prop.accessors()) {
                    if (acc.blockBody() != null) {
                        analyzeExecutableBody(acc.blockBody(), enclosingType);
                    } else if (acc.expressionBody() != null) {
                        analyzeNestedLambdasInExpr(acc.expressionBody(), enclosingType);
                    }
                }
                if (prop.initializer() != null) {
                    analyzeNestedLambdasInExpr(prop.initializer(), enclosingType);
                }
            }
            case ClassDeclarationStatement cls when !cls.isGeneric() -> {
                CompositeSemanticType owner = model.getSymbol(cls)
                        .map(s -> s.type() instanceof CompositeSemanticType c ? c : null)
                        .orElse(enclosingType);
                for (Statement m : cls.members()) analyzeTopLevelOrMember(m, owner);
            }
            case StructDeclarationStatement s when !s.isGeneric() -> {
                CompositeSemanticType owner = model.getSymbol(s)
                        .map(sym -> sym.type() instanceof CompositeSemanticType c ? c : null)
                        .orElse(enclosingType);
                for (Statement m : s.members()) analyzeTopLevelOrMember(m, owner);
            }
            case UnionDeclarationStatement u when !u.isGeneric() -> {
                CompositeSemanticType owner = model.getSymbol(u)
                        .map(sym -> sym.type() instanceof CompositeSemanticType c ? c : null)
                        .orElse(enclosingType);
                for (Statement m : u.members()) analyzeTopLevelOrMember(m, owner);
            }
            case InterfaceDeclarationStatement iface when !iface.isGeneric() -> {
                CompositeSemanticType owner = model.getSymbol(iface)
                        .map(sym -> sym.type() instanceof CompositeSemanticType c ? c : null)
                        .orElse(enclosingType);
                for (Statement m : iface.members()) analyzeTopLevelOrMember(m, owner);
            }
            case EnumDeclarationStatement en -> {
                CompositeSemanticType owner = model.getSymbol(en)
                        .map(sym -> sym.type() instanceof CompositeSemanticType c ? c : null)
                        .orElse(enclosingType);
                for (Statement m : en.members()) analyzeTopLevelOrMember(m, owner);
                for (EnumVariant v : en.variants()) {
                    for (Statement m : v.members()) analyzeTopLevelOrMember(m, owner);
                }
            }
            case VariableDeclarationStatement vd -> {
                for (VariableDeclarator d : vd.declarators()) {
                    if (d.initializer() != null) {
                        analyzeNestedLambdasInExpr(d.initializer(), enclosingType);
                    }
                }
            }
            default -> {
            }
        }
    }

    private void analyzeExecutableBody(Statement body, CompositeSemanticType enclosingType) {
        if (body == null) {
            return;
        }
        Map<VariableSymbol, Expression> localInits = new LinkedHashMap<>();
        Set<VariableSymbol> mutatedOrAddressTaken = Collections.newSetFromMap(new IdentityHashMap<>());
        collectLocalsAndMutationsInStmt(body, localInits, mutatedOrAddressTaken);

        // Fixed-point propagation: handles chained locals like `List<int> a = new ArrayList<>(); List<int> b = a;`
        boolean changed = true;
        while (changed) {
            changed = false;
            for (var entry : localInits.entrySet()) {
                VariableSymbol sym = entry.getKey();
                if (mutatedOrAddressTaken.contains(sym) || model.getExactLocalType(sym).isPresent()) {
                    continue;
                }
                SemanticType declType = QualifiedSemanticType.unwrap(sym.type());
                if (!(declType instanceof CompositeSemanticType comp)
                        || (!comp.isInterface() && !comp.isClass())) {
                    continue;
                }
                CompositeSemanticType exact = resolveExactClass(model, entry.getValue(), enclosingType);
                if (exact != null) {
                    model.recordExactLocalType(sym, exact);
                    changed = true;
                }
            }
        }
    }

    private void collectLocalsAndMutationsInStmt(
            Statement stmt,
            Map<VariableSymbol, Expression> localInits,
            Set<VariableSymbol> mutated
    ) {
        if (stmt == null) {
            return;
        }
        switch (stmt) {
            case BlockStatement b -> {
                for (Statement s : b.statements()) collectLocalsAndMutationsInStmt(s, localInits, mutated);
            }
            case SafetyBlockStatement sb -> collectLocalsAndMutationsInStmt(sb.body(), localInits, mutated);
            case DeferStatement df -> collectLocalsAndMutationsInStmt(df.body(), localInits, mutated);
            case SynchronizedStatement ss -> {
                collectLocalsAndMutationsInExpr(ss.lockExpression(), localInits, mutated);
                collectLocalsAndMutationsInStmt(ss.body(), localInits, mutated);
            }
            case ExpressionStatement es -> collectLocalsAndMutationsInExpr(es.expression(), localInits, mutated);
            case VariableDeclarationStatement vd -> {
                for (VariableDeclarator d : vd.declarators()) {
                    Optional<VariableSymbol> symOpt = model.getVariableDeclaration(d);
                    if (symOpt.isPresent()) {
                        VariableSymbol sym = symOpt.get();
                        if (d.initializer() != null) {
                            localInits.put(sym, d.initializer());
                        } else {
                            // Uninitialized local must be assigned later -> treat as mutated (not effectively const).
                            mutated.add(sym);
                        }
                    }
                    collectLocalsAndMutationsInExpr(d.initializer(), localInits, mutated);
                }
            }
            case IfStatement i -> {
                if (i.isConst()) {
                    var dec = model.getConstIfDecision(i);
                    if (dec.isPresent()) {
                        if (dec.get()) {
                            collectLocalsAndMutationsInStmt(i.thenBranch(), localInits, mutated);
                        } else {
                            collectLocalsAndMutationsInStmt(i.elseBranch(), localInits, mutated);
                        }
                        break;
                    }
                }
                collectLocalsAndMutationsInExpr(i.condition(), localInits, mutated);
                collectLocalsAndMutationsInStmt(i.thenBranch(), localInits, mutated);
                collectLocalsAndMutationsInStmt(i.elseBranch(), localInits, mutated);
            }
            case WhileStatement w -> {
                collectLocalsAndMutationsInExpr(w.condition(), localInits, mutated);
                collectLocalsAndMutationsInStmt(w.body(), localInits, mutated);
                collectLocalsAndMutationsInStmt(w.elseBody(), localInits, mutated);
            }
            case DoWhileStatement dw -> {
                collectLocalsAndMutationsInStmt(dw.body(), localInits, mutated);
                collectLocalsAndMutationsInExpr(dw.condition(), localInits, mutated);
            }
            case ForStatement f -> {
                collectLocalsAndMutationsInStmt(f.initializer(), localInits, mutated);
                collectLocalsAndMutationsInExpr(f.condition(), localInits, mutated);
                for (Expression u : f.updates()) collectLocalsAndMutationsInExpr(u, localInits, mutated);
                collectLocalsAndMutationsInStmt(f.body(), localInits, mutated);
            }
            case ForEachStatement fe -> {
                collectLocalsAndMutationsInExpr(fe.iterable(), localInits, mutated);
                if (fe.hasIndex()) {
                    model.getVariableDeclaration(fe.indexDeclarator()).ifPresent(mutated::add);
                }
                model.getVariableDeclaration(fe.elementDeclarator()).ifPresent(mutated::add);
                collectLocalsAndMutationsInStmt(fe.body(), localInits, mutated);
            }
            case SwitchStatement sw -> {
                collectLocalsAndMutationsInExpr(sw.condition(), localInits, mutated);
                for (SwitchCase c : sw.cases()) {
                    if (c.hasGuard()) collectLocalsAndMutationsInExpr(c.guard(), localInits, mutated);
                    for (Statement s : c.statements()) collectLocalsAndMutationsInStmt(s, localInits, mutated);
                }
            }
            case ReturnStatement r -> collectLocalsAndMutationsInExpr(r.value(), localInits, mutated);
            case YieldStatement y -> collectLocalsAndMutationsInExpr(y.expression(), localInits, mutated);
            case ThrowStatement t -> collectLocalsAndMutationsInExpr(t.expression(), localInits, mutated);
            case LabeledStatement l -> collectLocalsAndMutationsInStmt(l.statement(), localInits, mutated);
            case TryStatement tr -> {
                for (Statement res : tr.resources()) collectLocalsAndMutationsInStmt(res, localInits, mutated);
                collectLocalsAndMutationsInStmt(tr.tryBlock(), localInits, mutated);
                for (var cc : tr.catchClauses()) collectLocalsAndMutationsInStmt(cc.body(), localInits, mutated);
                collectLocalsAndMutationsInStmt(tr.finallyBlock(), localInits, mutated);
            }
            default -> {
            }
        }
    }

    private void collectLocalsAndMutationsInExpr(
            Expression expr,
            Map<VariableSymbol, Expression> localInits,
            Set<VariableSymbol> mutated
    ) {
        if (expr == null) {
            return;
        }
        switch (expr) {
            case AssignmentExpression a -> {
                if (a.target() instanceof IdentifierExpression id) {
                    model.getSymbol(id).ifPresent(sym -> {
                        if (sym instanceof VariableSymbol vs) {
                            mutated.add(vs);
                        }
                    });
                }
                collectLocalsAndMutationsInExpr(a.target(), localInits, mutated);
                collectLocalsAndMutationsInExpr(a.value(), localInits, mutated);
            }
            case UnaryExpression u -> {
                TokenType op = u.operator().type();
                if ((op == TokenType.INC || op == TokenType.DEC || op == TokenType.AMPERSAND)
                        && u.operand() instanceof IdentifierExpression id) {
                    model.getSymbol(id).ifPresent(sym -> {
                        if (sym instanceof VariableSymbol vs) {
                            mutated.add(vs);
                        }
                    });
                }
                collectLocalsAndMutationsInExpr(u.operand(), localInits, mutated);
            }
            case BinaryExpression b -> {
                collectLocalsAndMutationsInExpr(b.left(), localInits, mutated);
                collectLocalsAndMutationsInExpr(b.right(), localInits, mutated);
            }
            case TernaryExpression t -> {
                collectLocalsAndMutationsInExpr(t.condition(), localInits, mutated);
                collectLocalsAndMutationsInExpr(t.thenBranch(), localInits, mutated);
                collectLocalsAndMutationsInExpr(t.elseBranch(), localInits, mutated);
            }
            case CallExpression c -> {
                collectLocalsAndMutationsInExpr(c.callee(), localInits, mutated);
                for (Expression arg : c.arguments()) collectLocalsAndMutationsInExpr(arg, localInits, mutated);
            }
            case MemberAccessExpression m -> collectLocalsAndMutationsInExpr(m.object(), localInits, mutated);
            case IndexExpression i -> {
                collectLocalsAndMutationsInExpr(i.target(), localInits, mutated);
                for (Expression ix : i.indices()) collectLocalsAndMutationsInExpr(ix, localInits, mutated);
            }
            case SliceExpression s -> {
                collectLocalsAndMutationsInExpr(s.target(), localInits, mutated);
                collectLocalsAndMutationsInExpr(s.start(), localInits, mutated);
                collectLocalsAndMutationsInExpr(s.end(), localInits, mutated);
            }
            case CastExpression c -> collectLocalsAndMutationsInExpr(c.expression(), localInits, mutated);
            case NullAssertionExpression n -> collectLocalsAndMutationsInExpr(n.expression(), localInits, mutated);
            case TypeCheckExpression tc -> {
                // Pattern binding `x is T y` binds `y` once (unless mutated later).
                if (tc.hasBinding()) {
                    model.getPatternBinding(tc).ifPresent(vs -> localInits.put(vs, tc));
                }
                collectLocalsAndMutationsInExpr(tc.expression(), localInits, mutated);
            }
            case AsBindingExpression ab -> {
                model.getPatternBinding(ab).ifPresent(vs -> localInits.put(vs, ab.expression()));
                collectLocalsAndMutationsInExpr(ab.expression(), localInits, mutated);
            }
            case PipelineExpression p -> {
                collectLocalsAndMutationsInExpr(p.left(), localInits, mutated);
                collectLocalsAndMutationsInExpr(p.right(), localInits, mutated);
            }
            case BlockExpression b -> {
                for (Statement s : b.statements()) collectLocalsAndMutationsInStmt(s, localInits, mutated);
            }
            case SafetyBlockExpression sb -> {
                for (Statement s : sb.statements()) collectLocalsAndMutationsInStmt(s, localInits, mutated);
            }
            case LambdaExpression le -> {
                // Traverse inside lambda so both outer captured variable mutations and inner locals are tracked!
                if (le.isBlockBody()) collectLocalsAndMutationsInStmt(le.blockBody(), localInits, mutated);
                else collectLocalsAndMutationsInExpr(le.expressionBody(), localInits, mutated);
            }
            case AwaitExpression aw -> collectLocalsAndMutationsInExpr(aw.operand(), localInits, mutated);
            case AsyncBlockExpression ab -> collectLocalsAndMutationsInStmt(ab.body(), localInits, mutated);
            case SwapExpression sw -> {
                collectLocalsAndMutationsInExpr(sw.executor(), localInits, mutated);
                if (sw.isArrowExpression()) collectLocalsAndMutationsInExpr(sw.arrowExpression(), localInits, mutated);
                else collectLocalsAndMutationsInStmt(sw.body(), localInits, mutated);
            }
            case NewObjectExpression no -> {
                for (Expression a : no.arguments()) collectLocalsAndMutationsInExpr(a, localInits, mutated);
            }
            case NewArrayExpression na -> {
                for (Expression d : na.dimensions()) collectLocalsAndMutationsInExpr(d, localInits, mutated);
            }
            case NewValueExpression nv -> collectLocalsAndMutationsInExpr(nv.value(), localInits, mutated);
            case NewBraceExpression nb -> collectLocalsAndMutationsInExpr(nb.initializer(), localInits, mutated);
            case InitializerExpression in -> {
                for (var f : in.fields()) collectLocalsAndMutationsInExpr(f.value(), localInits, mutated);
            }
            case DummyLiteralExpression dl -> {
                for (var f : dl.fields()) collectLocalsAndMutationsInExpr(f.value(), localInits, mutated);
            }
            case StringInterpolationExpression si -> {
                for (Expression e : si.expressions()) collectLocalsAndMutationsInExpr(e, localInits, mutated);
            }
            case AsmExpression asm -> {
                for (AsmBinding b : asm.bindings()) {
                    if (b.direction() != AsmBinding.Direction.IN
                            && b.expression() instanceof IdentifierExpression id) {
                        model.getSymbol(id).ifPresent(sym -> {
                            if (sym instanceof VariableSymbol vs) {
                                mutated.add(vs);
                            }
                        });
                    }
                    collectLocalsAndMutationsInExpr(b.expression(), localInits, mutated);
                }
            }
            default -> {
            }
        }
    }

    private void analyzeNestedLambdasInExpr(Expression expr, CompositeSemanticType enclosingType) {
        if (expr == null) {
            return;
        }
        if (expr instanceof LambdaExpression le) {
            if (le.isBlockBody()) {
                analyzeExecutableBody(le.blockBody(), enclosingType);
            } else {
                analyzeNestedLambdasInExpr(le.expressionBody(), enclosingType);
            }
            return;
        }
        if (expr instanceof BlockExpression b) {
            for (Statement s : b.statements()) {
                analyzeExecutableBody(s, enclosingType);
            }
        } else if (expr instanceof SafetyBlockExpression sb) {
            for (Statement s : sb.statements()) {
                analyzeExecutableBody(s, enclosingType);
            }
        }
    }

    // ==================== Unified Exact-Class Resolver (Used by Analyzer & Codegen) ====================

    /**
     * Resolves the statically proven exact concrete runtime {@code class} of {@code expr},
     * or returns {@code null} if {@code expr} may refer to multiple concrete classes at runtime.
     */
    public static CompositeSemanticType resolveExactClass(
            SemanticModel model,
            Expression expr,
            CompositeSemanticType enclosingType
    ) {
        if (expr == null) {
            return null;
        }
        return switch (expr) {
            case NullAssertionExpression na -> resolveExactClass(model, na.expression(), enclosingType);
            case AsBindingExpression ab -> resolveExactClass(model, ab.expression(), enclosingType);
            case CastExpression cast -> {
                SemanticType resType = QualifiedSemanticType.unwrap(
                        model.getExpressionType(cast).orElse(ErrorType.INSTANCE)
                );
                if (resType instanceof CompositeSemanticType rc && rc.isEffectivelyFinalClass()) {
                    yield rc;
                }
                if (resType instanceof CompositeSemanticType rc && (rc.isInterface() || rc.isClass())) {
                    CompositeSemanticType innerExact = resolveExactClass(model, cast.expression(), enclosingType);
                    if (innerExact != null && isSubtypeOf(innerExact, rc)) {
                        yield innerExact;
                    }
                }
                yield null;
            }
            case NewObjectExpression no -> {
                SemanticType t = QualifiedSemanticType.unwrap(
                        model.getExpressionType(no).orElse(ErrorType.INSTANCE)
                );
                yield (t instanceof CompositeSemanticType c && c.isClass() && !c.isAbstract()) ? c : null;
            }
            case TernaryExpression tern -> {
                CompositeSemanticType thenExact = resolveExactClass(model, tern.thenBranch(), enclosingType);
                if (thenExact == null) {
                    yield null;
                }
                CompositeSemanticType elseExact = resolveExactClass(model, tern.elseBranch(), enclosingType);
                yield (elseExact == thenExact) ? thenExact : null;
            }
            case TypeCheckExpression tc -> {
                // Used when resolving a pattern binding `x is T y`: the binding's type is the target type.
                if (tc.hasBinding()) {
                    Optional<VariableSymbol> bOpt = model.getPatternBinding(tc);
                    if (bOpt.isPresent()) {
                        SemanticType bt = QualifiedSemanticType.unwrap(bOpt.get().type());
                        if (bt instanceof CompositeSemanticType c && c.isEffectivelyFinalClass()) {
                            yield c;
                        }
                    }
                }
                yield null;
            }
            case ThisExpression _ -> (enclosingType != null && enclosingType.isEffectivelyFinalClass())
                    ? enclosingType
                    : null;
            case IdentifierExpression id -> {
                Optional<Symbol> symOpt = model.getSymbol(id);
                if (symOpt.isPresent()) {
                    Symbol sym = symOpt.get();
                    if (sym instanceof VariableSymbol vs) {
                        Optional<CompositeSemanticType> exactLocal = model.getExactLocalType(vs);
                        if (exactLocal.isPresent()) {
                            yield exactLocal.get();
                        }
                    } else if (sym instanceof FieldSymbol fs && fs.exactConcreteType() != null) {
                        yield fs.exactConcreteType();
                    }
                }
                yield effectivelyFinalFromExprType(model, id);
            }
            case MemberAccessExpression mem -> {
                Optional<FieldSymbol> fieldOpt = model.getResolvedField(mem);
                if (fieldOpt.isPresent() && fieldOpt.get().exactConcreteType() != null) {
                    yield fieldOpt.get().exactConcreteType();
                }
                yield effectivelyFinalFromExprType(model, mem);
            }
            default -> effectivelyFinalFromExprType(model, expr);
        };
    }

    private static CompositeSemanticType effectivelyFinalFromExprType(SemanticModel model, Expression expr) {
        SemanticType t = QualifiedSemanticType.unwrap(
                model.getExpressionType(expr).orElse(ErrorType.INSTANCE)
        );
        return (t instanceof CompositeSemanticType c && c.isEffectivelyFinalClass()) ? c : null;
    }

    private static boolean isSubtypeOf(CompositeSemanticType concreteClass, CompositeSemanticType target) {
        if (concreteClass == target) {
            return true;
        }
        if (target.isInterface()) {
            return concreteClass.allSuperInterfaces().contains(target);
        }
        if (target.isClass()) {
            CompositeSemanticType cur = concreteClass;
            while (cur != null) {
                if (cur == target) {
                    return true;
                }
                cur = cur.superClass().orElse(null);
            }
        }
        return false;
    }
}
