package com.mar.compiler.semantic.pass;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.AsmExpression;
import com.mar.compiler.ast.concrete.expression.LiteralExpression;
import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.NullType;
import com.mar.compiler.semantic.type.ObjectSemanticType;
import com.mar.compiler.semantic.type.OptionalSemanticType;
import com.mar.compiler.semantic.type.QualifiedSemanticType;
import com.mar.compiler.semantic.type.SemanticType;
import com.mar.compiler.semantic.model.GenericSpecialization;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.model.TypeCheckKind;
import com.mar.compiler.semantic.symbol.FunctionSymbol;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Optional;

public final class FlowValidator {

    private enum FlowOutcome {
        CONTINUES,
        RETURNS,
        JUMPS
    }

    private final SemanticModel model;

    public FlowValidator(SemanticModel model) {
        this.model = model;
    }

    public void validate(List<Statement> topLevelDeclarations) {
        for (Statement stmt : topLevelDeclarations) {
            validateTopLevelOrSpecialized(stmt);
        }
        for (GenericSpecialization.TypeSpecialization spec : model.typeSpecializations()) {
            model.diagnostics().pushInstantiationContext(
                    spec.template().ownerModule(),
                    spec.concreteType().displayName()
            );
            try {
                validateTopLevelOrSpecialized(spec.clonedAst());
            } finally {
                model.diagnostics().popInstantiationContext();
            }
        }
        for (GenericSpecialization.FunctionSpecialization spec : model.functionSpecializations()) {
            if (spec.clonedAst().body() != null) {
                String fnInstDesc = (spec.template().ownerType() != null
                        ? spec.template().ownerType().displayName() + "."
                        : "") + spec.concreteSymbol().name();
                model.diagnostics().pushInstantiationContext(spec.template().ownerModule(), fnInstDesc);
                try {
                    validateFunction(spec.clonedAst());
                } finally {
                    model.diagnostics().popInstantiationContext();
                }
            }
        }
    }

    private void validateTopLevelOrSpecialized(Statement stmt) {
        switch (stmt) {
            case FunctionDeclarationStatement fn when !fn.isGeneric() && fn.body() != null -> {
                if (model.getSymbol(fn).isPresent()) {
                    validateFunction(fn);
                }
            }
            case StructDeclarationStatement s when !s.isGeneric() -> validateTypeMembers(s.members());
            case UnionDeclarationStatement u when !u.isGeneric() -> validateTypeMembers(u.members());
            case ClassDeclarationStatement cls when !cls.isGeneric() -> validateTypeMembers(cls.members());
            case InterfaceDeclarationStatement iface when !iface.isGeneric() -> validateTypeMembers(iface.members());
            case EnumDeclarationStatement en -> validateEnum(en);
            default -> {
            }
        }
    }

    private void validateEnum(EnumDeclarationStatement enumDecl) {
        validateTypeMembers(enumDecl.members());
        for (EnumVariant variant : enumDecl.variants()) {
            validateTypeMembers(variant.members());
        }
    }

    private void validateTypeMembers(List<Statement> members) {
        for (Statement member : members) {
            if (member instanceof FunctionDeclarationStatement method
                    && !method.isGeneric()
                    && method.body() != null
                    && model.getSymbol(method).isPresent()) {
                validateFunction(method);
            } else if (member instanceof ConstructorDeclarationStatement ctor && ctor.body() != null) {
                analyzeStatement(ctor.body(), true);
            } else if (member instanceof PropertyDeclarationStatement prop) {
                validateProperty(prop);
            } else {
                validateTopLevelOrSpecialized(member);
            }
        }
    }

    private void validateProperty(PropertyDeclarationStatement prop) {
        Optional<CompositeSemanticType.PropertyInfo> infoOpt = model.getPropertyDeclaration(prop);
        if (infoOpt.isEmpty()) {
            return;
        }
        CompositeSemanticType.PropertyInfo info = infoOpt.get();
        for (PropertyAccessor acc : prop.accessors()) {
            if (acc.blockBody() == null) {
                continue;
            }
            FlowOutcome outcome = analyzeStatement(acc.blockBody(), true);
            if (acc.isGetter()
                    && !info.type().isVoid()
                    && !info.type().isError()
                    && outcome != FlowOutcome.RETURNS) {
                model.diagnostics().error(
                        "E4001",
                        acc.pos(),
                        "Getter for property '" + info.name() + "' may exit without returning a value of type '"
                                + info.type().displayName() + "'."
                );
            }
        }
    }

    private void validateFunction(FunctionDeclarationStatement fn) {
        Optional<FunctionSymbol> fnSymOpt = model.getSymbol(fn)
                .filter(FunctionSymbol.class::isInstance)
                .map(FunctionSymbol.class::cast);

        if (fnSymOpt.isEmpty()) {
            return;
        }

        FunctionSymbol fnSym = fnSymOpt.get();
        FlowOutcome outcome = analyzeStatement(fn.body(), true);

        SemanticType effectiveRet = model.getAsyncCallable(fnSym)
                .map(SemanticModel.AsyncCallableInfo::logicalReturnType)
                .orElse(fnSym.signature().returnType());
        if (!effectiveRet.isVoid()
                && !effectiveRet.isError()
                && outcome != FlowOutcome.RETURNS) {
            model.diagnostics().error(
                    "E4001",
                    fn.name().pos(),
                    "Function '" + fnSym.name() + "' may exit without returning a value of type '"
                            + effectiveRet.displayName() + "'."
            );
        }
    }

    public static boolean definitelyYields(List<Statement> statements) {
        return definitelyYields(null, statements);
    }

    public static boolean definitelyYields(SemanticModel model, List<Statement> statements) {
        return analyzeSequenceStatic(model, statements) == FlowOutcome.RETURNS;
    }

    public static boolean definitelyReturns(List<Statement> statements) {
        return definitelyReturns(null, statements);
    }

    public static boolean definitelyReturns(SemanticModel model, List<Statement> statements) {
        return analyzeReturnsStatic(model, statements) == FlowOutcome.RETURNS;
    }

    private static FlowOutcome analyzeReturnsStatic(SemanticModel model, List<Statement> statements) {
        for (Statement stmt : statements) {
            FlowOutcome out = switch (stmt) {
                case ReturnStatement _, ThrowStatement _ -> FlowOutcome.RETURNS;
                case ExpressionStatement(Expression e) when isNoReturnAsm(e) -> FlowOutcome.RETURNS;
                case TryStatement tryStmt -> {
                    FlowOutcome tryOut = analyzeReturnsStatic(model, tryStmt.tryBlock().statements());
                    boolean allRet = (tryOut == FlowOutcome.RETURNS);
                    for (TryStatement.CatchClause c : tryStmt.catchClauses()) {
                        if (analyzeReturnsStatic(model, c.body().statements()) != FlowOutcome.RETURNS) {
                            allRet = false;
                        }
                    }
                    if (tryStmt.finallyBlock() != null) {
                        FlowOutcome finOut = analyzeReturnsStatic(model, tryStmt.finallyBlock().statements());
                        if (finOut != FlowOutcome.CONTINUES) {
                            yield finOut;
                        }
                    }
                    yield allRet ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                case BreakStatement _, ContinueStatement _, YieldStatement _ -> FlowOutcome.JUMPS;
                case BlockStatement block -> analyzeReturnsStatic(model, block.statements());
                case SafetyBlockStatement sb -> analyzeReturnsStatic(model, sb.body().statements());
                case SynchronizedStatement sync -> analyzeReturnsStatic(model, sync.body().statements());
                case LabeledStatement labeled -> analyzeLabeledReturnsStatic(model, labeled);
                case WhileStatement whileStmt -> isAlwaysTrue(whileStmt.condition())
                        && !containsBreakTargeting(whileStmt.body(), null, 0)
                        ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                case ForStatement forStmt -> isAlwaysTrue(forStmt.condition())
                        && !containsBreakTargeting(forStmt.body(), null, 0)
                        ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                case ForEachStatement _ -> FlowOutcome.CONTINUES;
                case DoWhileStatement doWhile -> {
                    FlowOutcome bodyOut = analyzeReturnsStatic(model, List.of(doWhile.body()));
                    boolean infinite = isAlwaysTrue(doWhile.condition()) && !containsBreakTargeting(doWhile.body(), null, 0);
                    yield (infinite || (bodyOut == FlowOutcome.RETURNS && !containsBreakTargeting(doWhile.body(), null, 0)))
                            ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                case IfStatement ifStmt -> {
                    if (ifStmt.isConst() && model != null) {
                        var dec = model.getConstIfDecision(ifStmt);
                        if (dec.isPresent()) {
                            if (dec.get()) {
                                yield analyzeReturnsStatic(model, List.of(ifStmt.thenBranch()));
                            }
                            yield ifStmt.elseBranch() == null
                                    ? FlowOutcome.CONTINUES
                                    : analyzeReturnsStatic(model, List.of(ifStmt.elseBranch()));
                        }
                    }
                    FlowOutcome thenOut = analyzeReturnsStatic(model, List.of(ifStmt.thenBranch()));
                    if (ifStmt.elseBranch() == null) {
                        yield FlowOutcome.CONTINUES;
                    }
                    FlowOutcome elseOut = analyzeReturnsStatic(model, List.of(ifStmt.elseBranch()));
                    yield (thenOut == FlowOutcome.RETURNS && elseOut == FlowOutcome.RETURNS)
                            ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                case SwitchStatement switchStmt -> {
                    boolean hasDefault = false;
                    boolean allRet = true;
                    List<SwitchCase> cases = switchStmt.cases();
                    for (int i = 0; i < cases.size(); i++) {
                        SwitchCase c = cases.get(i);
                        if (c.isDefault()) {
                            hasDefault = true;
                        }
                        if (!c.isArrow() && c.statements().isEmpty() && i + 1 < cases.size()) {
                            continue;
                        }
                        if (analyzeReturnsStatic(model, c.statements()) != FlowOutcome.RETURNS) {
                            allRet = false;
                        }
                    }
                    yield (hasDefault || isSealedSwitchExhaustive(model, switchStmt)) && allRet ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                default -> FlowOutcome.CONTINUES;
            };
            if (out != FlowOutcome.CONTINUES) {
                return out;
            }
        }
        return FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeStatement(Statement stmt, boolean emitWarnings) {
        return switch (stmt) {
            case ReturnStatement _, ThrowStatement _ -> FlowOutcome.RETURNS;
            case ExpressionStatement(Expression e) when isNoReturnAsm(e) -> FlowOutcome.RETURNS;
            case TryStatement tryStmt -> analyzeTry(tryStmt, emitWarnings);
            case BreakStatement _, ContinueStatement _, YieldStatement _ -> FlowOutcome.JUMPS;
            case BlockStatement block -> analyzeSequence(block.statements(), emitWarnings);
            case SafetyBlockStatement sb -> analyzeSequence(sb.body().statements(), emitWarnings);
            case SynchronizedStatement sync -> analyzeSequence(sync.body().statements(), emitWarnings);
            case IfStatement ifStmt -> analyzeIf(ifStmt, emitWarnings);
            case SwitchStatement switchStmt -> analyzeSwitch(switchStmt, emitWarnings);
            case DeferStatement deferStmt -> {
                analyzeStatement(deferStmt.body(), emitWarnings);
                yield FlowOutcome.CONTINUES;
            }
            case DoWhileStatement doWhile -> analyzeDoWhile(doWhile, null, emitWarnings);
            case LabeledStatement labeled -> analyzeLabeled(labeled, emitWarnings);
            case WhileStatement whileStmt -> analyzeWhile(whileStmt, null, emitWarnings);
            case ForStatement forStmt -> analyzeFor(forStmt, null, emitWarnings);
            case ForEachStatement fe -> {
                analyzeStatement(fe.body(), emitWarnings);
                yield FlowOutcome.CONTINUES;
            }
            default -> FlowOutcome.CONTINUES;
        };
    }

    private FlowOutcome analyzeSequence(List<Statement> statements, boolean emitWarnings) {
        FlowOutcome current = FlowOutcome.CONTINUES;
        boolean warnedUnreachable = false;

        for (Statement stmt : statements) {
            if (current != FlowOutcome.CONTINUES) {
                if (emitWarnings && !warnedUnreachable) {
                    model.diagnostics().warning("W4001", stmt.pos(), "Unreachable statement.");
                    warnedUnreachable = true;
                }
                continue;
            }
            current = analyzeStatement(stmt, emitWarnings);
        }
        return current;
    }

    private FlowOutcome analyzeTry(TryStatement tryStmt, boolean emitWarnings) {
        FlowOutcome tryOutcome = analyzeStatement(tryStmt.tryBlock(), emitWarnings);
        boolean allReturn = (tryOutcome == FlowOutcome.RETURNS);
        boolean allNonContinuing = (tryOutcome != FlowOutcome.CONTINUES);

        for (TryStatement.CatchClause clause : tryStmt.catchClauses()) {
            FlowOutcome catchOutcome = analyzeStatement(clause.body(), emitWarnings);
            if (catchOutcome != FlowOutcome.RETURNS) {
                allReturn = false;
            }
            if (catchOutcome == FlowOutcome.CONTINUES) {
                allNonContinuing = false;
            }
        }

        FlowOutcome tryCatchOutcome = allReturn
                ? FlowOutcome.RETURNS
                : (allNonContinuing ? FlowOutcome.JUMPS : FlowOutcome.CONTINUES);

        if (tryStmt.finallyBlock() != null) {
            FlowOutcome finOutcome = analyzeStatement(tryStmt.finallyBlock(), emitWarnings);
            if (finOutcome != FlowOutcome.CONTINUES) {
                return finOutcome;
            }
        }
        return tryCatchOutcome;
    }

    private FlowOutcome analyzeIf(IfStatement ifStmt, boolean emitWarnings) {
        if (ifStmt.isConst()) {
            var dec = model.getConstIfDecision(ifStmt);
            if (dec.isPresent()) {
                if (dec.get()) {
                    return analyzeStatement(ifStmt.thenBranch(), emitWarnings);
                }
                return ifStmt.elseBranch() == null
                        ? FlowOutcome.CONTINUES
                        : analyzeStatement(ifStmt.elseBranch(), emitWarnings);
            }
        }
        FlowOutcome thenOutcome = analyzeStatement(ifStmt.thenBranch(), emitWarnings);
        if (ifStmt.elseBranch() == null) {
            return FlowOutcome.CONTINUES;
        }
        FlowOutcome elseOutcome = analyzeStatement(ifStmt.elseBranch(), emitWarnings);

        if (thenOutcome == FlowOutcome.RETURNS && elseOutcome == FlowOutcome.RETURNS) {
            return FlowOutcome.RETURNS;
        }
        if (thenOutcome != FlowOutcome.CONTINUES && elseOutcome != FlowOutcome.CONTINUES) {
            return FlowOutcome.JUMPS;
        }
        return FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeSwitch(SwitchStatement switchStmt, boolean emitWarnings) {
        List<SwitchCase> cases = switchStmt.cases();
        boolean hasDefault = false;
        boolean allBranchesReturn = true;

        for (int i = 0; i < cases.size(); i++) {
            SwitchCase switchCase = cases.get(i);
            if (switchCase.isDefault()) {
                hasDefault = true;
            }

            if (switchCase.isArrow()) {
                FlowOutcome out = analyzeSequence(switchCase.statements(), emitWarnings);
                if (out != FlowOutcome.RETURNS) {
                    allBranchesReturn = false;
                }
            } else {
                if (switchCase.statements().isEmpty() && i + 1 < cases.size()) {
                    continue;
                }
                FlowOutcome out = analyzeSequence(switchCase.statements(), emitWarnings);
                if (out != FlowOutcome.RETURNS) {
                    allBranchesReturn = false;
                }
            }
        }

        boolean exhaustive = hasDefault || isEnumSwitchExhaustive(switchStmt) || isBooleanSwitchExhaustive(switchStmt) || isSealedSwitchExhaustive(model, switchStmt);
        return exhaustive && allBranchesReturn ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private boolean isEnumSwitchExhaustive(SwitchStatement switchStmt) {
        Optional<SemanticType> condTypeOpt = model.getExpressionType(switchStmt.condition());
        if (condTypeOpt.isEmpty() || !(condTypeOpt.get() instanceof CompositeSemanticType enumType) || !enumType.isEnum()) {
            return false;
        }
        List<CompositeSemanticType.EnumVariantInfo> allVariants = enumType.enumVariants();
        if (allVariants.isEmpty()) {
            return false;
        }
        Set<Integer> coveredOrdinals = new HashSet<>();
        for (SwitchCase switchCase : switchStmt.cases()) {
            if (switchCase.isDefault()) {
                return true;
            }
            if (switchCase.hasGuard()) {
                continue;
            }
            for (Expression caseExpr : switchCase.expressions()) {
                model.getResolvedEnumVariant(caseExpr).ifPresent(v -> coveredOrdinals.add(v.ordinal()));
            }
        }
        return coveredOrdinals.size() == allVariants.size();
    }


    private static boolean isSealedSwitchExhaustive(SemanticModel model, SwitchStatement switchStmt) {
        if (model == null) {
            return false;
        }
        Optional<SemanticType> condTypeOpt = model.getExpressionType(switchStmt.condition());
        if (condTypeOpt.isEmpty()) {
            return false;
        }
        SemanticType unwrapped = QualifiedSemanticType.unwrap(condTypeOpt.get());

        boolean hasUnguardedNull = false;
        boolean hasUnguardedNonNullCover = false;
        List<SemanticType> coveredTargets = new ArrayList<>();

        for (SwitchCase c : switchStmt.cases()) {
            if (c.isDefault()) {
                return true;
            }
            if (c.hasGuard()) {
                continue;
            }
            Optional<SemanticModel.SwitchTypePatternPlan> planOpt = model.getSwitchTypePatternPlan(c);
            if (planOpt.isPresent()) {
                SemanticModel.SwitchTypePatternPlan plan = planOpt.get();
                if (plan.checkKind() == TypeCheckKind.ALWAYS_TRUE) {
                    return true;
                }
                if (plan.checkKind() == TypeCheckKind.NON_NULL_ONLY) {
                    hasUnguardedNonNullCover = true;
                }
                coveredTargets.add(QualifiedSemanticType.unwrap(plan.targetType()));
            } else {
                for (Expression expr : c.expressions()) {
                    if (expr instanceof LiteralExpression lit && lit.token().type() == TokenType.KW_NULL) {
                        hasUnguardedNull = true;
                    } else if (model.getExpressionType(expr).map(t -> t == NullType.INSTANCE).orElse(false)) {
                        hasUnguardedNull = true;
                    }
                }
            }
        }

        // Optional T? or nullable reference type with both `case null` and a total non-null type pattern
        if (hasUnguardedNull && hasUnguardedNonNullCover) {
            return true;
        }

        // Sealed hierarchy coverage (either directly on sealed type or inside Optional<SealedType> with `case null`)
        SemanticType sealedCandidate = unwrapped;
        if (unwrapped instanceof OptionalSemanticType(SemanticType inner)) {
            if (!hasUnguardedNull) {
                return false;
            }
            sealedCandidate = QualifiedSemanticType.unwrap(inner);
        }

        if (!(sealedCandidate instanceof CompositeSemanticType sealedRoot)
                || !sealedRoot.isSealed()
                || sealedRoot.permittedSubtypes().isEmpty()) {
            return false;
        }
        if (coveredTargets.isEmpty()) {
            return false;
        }
        return isSealedTypeCovered(sealedRoot, coveredTargets, new HashSet<>());
    }

    private static boolean isSealedTypeCovered(
            CompositeSemanticType type,
            List<SemanticType> coveredTargets,
            Set<CompositeSemanticType> visiting
    ) {
        for (SemanticType target : coveredTargets) {
            if (target == ObjectSemanticType.INSTANCE || (target instanceof CompositeSemanticType tc && type.isSubtypeOf(tc))) {
                return true;
            }
        }
        if (!type.isSealed() || type.permittedSubtypes().isEmpty() || !visiting.add(type)) {
            return false;
        }
        // A concrete non-abstract sealed base class can be instantiated directly, so its own type must be covered
        if (type.isClass() && !type.isAbstract()) {
            return false;
        }
        for (CompositeSemanticType sub : type.permittedSubtypes()) {
            if (!isSealedTypeCovered(sub, coveredTargets, visiting)) {
                return false;
            }
        }
        return true;
    }

    private static FlowOutcome analyzeSequenceStatic(SemanticModel model, List<Statement> statements) {
        for (Statement stmt : statements) {
            FlowOutcome out = switch (stmt) {
                case YieldStatement _, ReturnStatement _, ThrowStatement _ -> FlowOutcome.RETURNS;
                case TryStatement tryStmt -> {
                    FlowOutcome tryOut = analyzeSequenceStatic(model, tryStmt.tryBlock().statements());
                    boolean allYield = (tryOut == FlowOutcome.RETURNS);
                    for (TryStatement.CatchClause c : tryStmt.catchClauses()) {
                        if (analyzeSequenceStatic(model, c.body().statements()) != FlowOutcome.RETURNS) {
                            allYield = false;
                        }
                    }
                    if (tryStmt.finallyBlock() != null) {
                        FlowOutcome finOut = analyzeSequenceStatic(model, tryStmt.finallyBlock().statements());
                        if (finOut != FlowOutcome.CONTINUES) {
                            yield finOut;
                        }
                    }
                    yield allYield ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                case BreakStatement _, ContinueStatement _ -> FlowOutcome.JUMPS;
                case BlockStatement block -> analyzeSequenceStatic(model, block.statements());
                case SafetyBlockStatement sb -> analyzeSequenceStatic(model, sb.body().statements());
                case SynchronizedStatement sync -> analyzeSequenceStatic(model, sync.body().statements());
                case IfStatement ifStmt -> {
                    if (ifStmt.isConst() && model != null) {
                        var dec = model.getConstIfDecision(ifStmt);
                        if (dec.isPresent()) {
                            if (dec.get()) {
                                yield analyzeSequenceStatic(model, List.of(ifStmt.thenBranch()));
                            }
                            yield ifStmt.elseBranch() == null
                                    ? FlowOutcome.CONTINUES
                                    : analyzeSequenceStatic(model, List.of(ifStmt.elseBranch()));
                        }
                    }
                    FlowOutcome thenOut = analyzeSequenceStatic(model, List.of(ifStmt.thenBranch()));
                    if (ifStmt.elseBranch() == null) {
                        yield FlowOutcome.CONTINUES;
                    }
                    FlowOutcome elseOut = analyzeSequenceStatic(model, List.of(ifStmt.elseBranch()));
                    yield (thenOut == FlowOutcome.RETURNS && elseOut == FlowOutcome.RETURNS)
                            ? FlowOutcome.RETURNS
                            : FlowOutcome.CONTINUES;
                }
                case SwitchStatement switchStmt -> {
                    boolean hasDefault = false;
                    boolean allYield = true;
                    List<SwitchCase> cases = switchStmt.cases();
                    for (int i = 0; i < cases.size(); i++) {
                        SwitchCase c = cases.get(i);
                        if (c.isDefault()) {
                            hasDefault = true;
                        }
                        if (!c.isArrow() && c.statements().isEmpty() && i + 1 < cases.size()) {
                            continue;
                        }
                        if (analyzeSequenceStatic(model, c.statements()) != FlowOutcome.RETURNS) {
                            allYield = false;
                        }
                    }
                    yield (hasDefault || isSealedSwitchExhaustive(model, switchStmt)) && allYield ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                default -> FlowOutcome.CONTINUES;
            };
            if (out != FlowOutcome.CONTINUES) {
                return out;
            }
        }
        return FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeWhile(WhileStatement whileStmt, String label, boolean emitWarnings) {
        analyzeStatement(whileStmt.body(), emitWarnings);
        if (whileStmt.elseBody() != null) analyzeStatement(whileStmt.elseBody(), emitWarnings);
        return (isAlwaysTrue(whileStmt.condition()) && !containsBreakTargeting(whileStmt.body(), label, 0))
                ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeFor(ForStatement forStmt, String label, boolean emitWarnings) {
        analyzeStatement(forStmt.body(), emitWarnings);
        return (isAlwaysTrue(forStmt.condition()) && !containsBreakTargeting(forStmt.body(), label, 0))
                ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeDoWhile(DoWhileStatement doWhile, String label, boolean emitWarnings) {
        FlowOutcome bodyOutcome = analyzeStatement(doWhile.body(), emitWarnings);
        boolean noBreak = !containsBreakTargeting(doWhile.body(), label, 0);
        return (noBreak && (bodyOutcome == FlowOutcome.RETURNS || isAlwaysTrue(doWhile.condition())))
                ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private FlowOutcome analyzeLabeled(LabeledStatement labeled, boolean emitWarnings) {
        String lbl = labeled.label().lexeme();
        Statement inner = labeled.statement();
        if (inner instanceof WhileStatement w) return analyzeWhile(w, lbl, emitWarnings);
        if (inner instanceof ForStatement f) return analyzeFor(f, lbl, emitWarnings);
        if (inner instanceof ForEachStatement fe) { analyzeStatement(fe.body(), emitWarnings); return FlowOutcome.CONTINUES; }
        if (inner instanceof DoWhileStatement d) return analyzeDoWhile(d, lbl, emitWarnings);
        FlowOutcome out = analyzeStatement(inner, emitWarnings);
        return out == FlowOutcome.RETURNS && !containsBreakTargeting(inner, lbl, 0)
                ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private static FlowOutcome analyzeLabeledReturnsStatic(SemanticModel model, LabeledStatement labeled) {
        String lbl = labeled.label().lexeme();
        Statement inner = labeled.statement();
        if (inner instanceof WhileStatement w) {
            return isAlwaysTrue(w.condition()) && !containsBreakTargeting(w.body(), lbl, 0)
                    ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
        }
        if (inner instanceof ForStatement f) {
            return isAlwaysTrue(f.condition()) && !containsBreakTargeting(f.body(), lbl, 0)
                    ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
        }
        if (inner instanceof ForEachStatement) {
            return FlowOutcome.CONTINUES;
        }
        if (inner instanceof DoWhileStatement d) {
            FlowOutcome bodyOut = analyzeReturnsStatic(model, List.of(d.body()));
            boolean noBreak = !containsBreakTargeting(d.body(), lbl, 0);
            return noBreak && (bodyOut == FlowOutcome.RETURNS || isAlwaysTrue(d.condition()))
                    ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
        }
        FlowOutcome out = analyzeReturnsStatic(model, List.of(inner));
        return out == FlowOutcome.RETURNS && !containsBreakTargeting(inner, lbl, 0)
                ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
    }

    private boolean isBooleanSwitchExhaustive(SwitchStatement switchStmt) {
        Optional<SemanticType> condTypeOpt = model.getExpressionType(switchStmt.condition());
        if (condTypeOpt.isEmpty() || condTypeOpt.get() != PrimitiveType.BOOLEAN) return false;
        boolean sawTrue = false, sawFalse = false;
        for (SwitchCase sc : switchStmt.cases()) {
            if (sc.isDefault()) return true;
            if (sc.hasGuard()) continue;
            for (Expression e : sc.expressions()) {
                if (e instanceof LiteralExpression lit && lit.token().type() == TokenType.BOOLEAN_LIT) {
                    if ("true".equals(lit.token().lexeme())) sawTrue = true;
                    else if ("false".equals(lit.token().lexeme())) sawFalse = true;
                }
            }
        }
        return sawTrue && sawFalse;
    }

    private static boolean isNoReturnAsm(Expression expr) {
        if (!(expr instanceof AsmExpression asm)) return false;
        for (com.mar.compiler.Token opt : asm.options()) {
            if ("noreturn".equals(opt.lexeme()) || "\"noreturn\"".equals(opt.lexeme())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAlwaysTrue(Expression cond) {
        if (cond == null) return true;
        return cond instanceof LiteralExpression lit
                && lit.token().type() == TokenType.BOOLEAN_LIT
                && "true".equals(lit.token().lexeme());
    }

    private static boolean containsBreakTargeting(Statement stmt, String targetLabel, int innerLoopDepth) {
        if (stmt == null) return false;
        return switch (stmt) {
            case BreakStatement br -> br.label() != null
                    ? (targetLabel != null && targetLabel.equals(br.label().lexeme()))
                    : innerLoopDepth == 0;
            case BlockStatement block -> block.statements().stream()
                    .anyMatch(s -> containsBreakTargeting(s, targetLabel, innerLoopDepth));
            case SynchronizedStatement sync -> sync.body().statements().stream()
                    .anyMatch(s -> containsBreakTargeting(s, targetLabel, innerLoopDepth));
            case SafetyBlockStatement sb -> sb.body().statements().stream()
                    .anyMatch(s -> containsBreakTargeting(s, targetLabel, innerLoopDepth));
            case IfStatement ifStmt -> containsBreakTargeting(ifStmt.thenBranch(), targetLabel, innerLoopDepth)
                    || (ifStmt.elseBranch() != null && containsBreakTargeting(ifStmt.elseBranch(), targetLabel, innerLoopDepth));
            case LabeledStatement labeled -> containsBreakTargeting(labeled.statement(), targetLabel, innerLoopDepth);
            case WhileStatement w -> containsBreakTargeting(w.body(), targetLabel, innerLoopDepth + 1)
                    || (w.elseBody() != null && containsBreakTargeting(w.elseBody(), targetLabel, innerLoopDepth));
            case DoWhileStatement d -> containsBreakTargeting(d.body(), targetLabel, innerLoopDepth + 1);
            case ForStatement f -> containsBreakTargeting(f.body(), targetLabel, innerLoopDepth + 1);
            case ForEachStatement fe -> containsBreakTargeting(fe.body(), targetLabel, innerLoopDepth + 1);
            case SwitchStatement sw -> sw.cases().stream().anyMatch(c ->
                    c.statements().stream().anyMatch(s -> containsBreakTargeting(s, targetLabel, innerLoopDepth + 1)));
            case TryStatement tryStmt -> containsBreakTargeting(tryStmt.tryBlock(), targetLabel, innerLoopDepth)
                    || tryStmt.catchClauses().stream().anyMatch(c -> containsBreakTargeting(c.body(), targetLabel, innerLoopDepth))
                    || (tryStmt.finallyBlock() != null && containsBreakTargeting(tryStmt.finallyBlock(), targetLabel, innerLoopDepth));
            default -> false;
        };
    }
}