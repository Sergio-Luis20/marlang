package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.LiteralExpression;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.VariableDeclarator;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.symbol.ScopeKind;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.util.*;

/**
 * Analyzes {@code throw}, {@code try}/{@code catch}/{@code finally}, multi-catch,
 * {@code try-with-resources} ({@code Closeable}), and advisory {@code throws} warnings
 * (suppressible via {@code @SuppressWarnings}).
 */
final class SemanticExceptionAnalyzer {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;

    private final Deque<List<CompositeSemanticType>> activeHandledExceptions = new ArrayDeque<>();
    private final Deque<Set<String>> suppressedWarnings = new ArrayDeque<>();

    SemanticExceptionAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
    }

    // ==================== Exception Context & @SuppressWarnings Stack ====================

    void pushHandled(List<CompositeSemanticType> types) {
        activeHandledExceptions.push(types);
    }

    void popHandled() {
        activeHandledExceptions.pop();
    }

    void pushSuppressed(List<AnnotationUse> annotations) {
        Set<String> keys = extractSuppressedWarnings(annotations);
        suppressedWarnings.push(keys);
    }

    void popSuppressed() {
        suppressedWarnings.pop();
    }

    boolean isWarningSuppressed(String warningCode) {
        for (Set<String> frame : suppressedWarnings) {
            if (frame.contains("all")
                    || frame.contains(warningCode)
                    || ("W3010".equals(warningCode)
                    && (frame.contains("throws") || frame.contains("unhandled-exception") || frame.contains("unchecked")))
                    || ("W2010".equals(warningCode)
                    && (frame.contains("writable-sliceable") || frame.contains("sliceable")
                    || frame.contains("combining-interface") || frame.contains("combiner-interface")))
                    || ("W2011".equals(warningCode)
                    && (frame.contains("unsafe") || frame.contains("safe")
                    || frame.contains("redundant-unsafe") || frame.contains("redundant-safe")))) {
                return true;
            }
        }
        return false;
    }

    private Set<String> extractSuppressedWarnings(List<AnnotationUse> annotations) {
        if (annotations.isEmpty()) {
            return Set.of();
        }
        Set<String> result = null;
        for (AnnotationUse use : annotations) {
            if (use.nameSegments().size() == 1 && "SuppressWarnings".equals(use.simpleName())) {
                for (AnnotationUse.AnnotationArgument arg : use.arguments()) {
                    if (arg.value() instanceof LiteralExpression lit) {
                        Optional<DecodedLiteral> decOpt = model.getDecodedLiteral(lit);
                        if (decOpt.isPresent() && decOpt.get() instanceof DecodedLiteral.StringLiteral sl) {
                            if (result == null) {
                                result = new HashSet<>();
                            }
                            result.add(sl.value());
                        }
                    }
                }
            }
        }
        return result == null ? Set.of() : result;
    }

    void checkUnhandledThrownExceptions(FunctionSymbol target, Position callPos) {
        if (target == null || target.thrownTypes().isEmpty()) {
            return;
        }
        if (isWarningSuppressed("W3010")) {
            return;
        }
        for (CompositeSemanticType thrown : target.thrownTypes()) {
            if (!isHandledInCurrentContext(thrown)) {
                model.diagnostics().warning(
                        "W3010",
                        callPos,
                        "Unhandled declared exception '" + thrown.name() + "' from '" + target.name()
                                + "'; consider catching it, declaring 'throws " + thrown.name()
                                + "', or suppressing with @SuppressWarnings(\"throws\")."
                );
            }
        }
    }

    private boolean isHandledInCurrentContext(CompositeSemanticType thrown) {
        for (List<CompositeSemanticType> frame : activeHandledExceptions) {
            for (CompositeSemanticType handled : frame) {
                if (thrown.isSubtypeOf(handled)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ==================== throw & try/catch/finally Analysis ====================

    SemanticType analyzeThrow(ThrowStatement stmt, AnalysisContext context) {
        SemanticType exprType = sa.visitExpression(
                stmt.expression(),
                context.withoutCalleeAndExpectedType().withExpectedType(BuiltinTypes.THROWABLE)
        );
        if (exprType.isError()) {
            return PrimitiveType.VOID;
        }
        if (exprType == NullType.INSTANCE) {
            model.diagnostics().error("E3101", stmt.expression().pos(), "Cannot throw 'null'; thrown value must extend 'Throwable'.");
            return PrimitiveType.VOID;
        }
        if (!BuiltinTypes.isThrowable(exprType)) {
            model.diagnostics().error(
                    "E3101",
                    stmt.expression().pos(),
                    "Cannot throw value of type '" + exprType.displayName() + "'; thrown type must extend 'Throwable'."
            );
        }
        return PrimitiveType.VOID;
    }

    SemanticType analyzeTry(TryStatement stmt, AnalysisContext context) {
        // 1. Pre-resolve catch clause types so try-with-resources & tryBlock see handled exceptions.
        List<CompositeSemanticType> previouslyCaught = new ArrayList<>();
        List<SemanticModel.CatchPlan> plans = new ArrayList<>(stmt.catchClauses().size());

        for (TryStatement.CatchClause clause : stmt.catchClauses()) {
            List<CompositeSemanticType> clauseTypes = new ArrayList<>(clause.exceptionTypes().size());
            for (MarType exAst : clause.exceptionTypes()) {
                SemanticType resolved = sa.resolver(context).resolve(exAst);
                if (resolved.isError()) {
                    continue;
                }
                if (!BuiltinTypes.isThrowable(resolved)) {
                    model.diagnostics().error(
                            "E3102",
                            exAst.pos(),
                            "Catch parameter type '" + resolved.displayName() + "' must extend 'Throwable'."
                    );
                    continue;
                }
                CompositeSemanticType exComp = (CompositeSemanticType) resolved;

                // Check multi-catch disjointness within the same catch clause
                boolean relatedInSameClause = false;
                for (CompositeSemanticType other : clauseTypes) {
                    if (exComp.isSubtypeOf(other) || other.isSubtypeOf(exComp)) {
                        model.diagnostics().error(
                                "E3103",
                                exAst.pos(),
                                "Alternatives '" + other.name() + "' and '" + exComp.name()
                                        + "' in multi-catch cannot be related by subclassing."
                        );
                        relatedInSameClause = true;
                        break;
                    }
                }
                if (relatedInSameClause) {
                    continue;
                }

                // Check unreachable catch (already covered by an earlier catch clause)
                for (CompositeSemanticType earlier : previouslyCaught) {
                    if (exComp.isSubtypeOf(earlier)) {
                        model.diagnostics().error(
                                "E3104",
                                exAst.pos(),
                                "Exception '" + exComp.name() + "' has already been caught by an earlier catch clause ('"
                                        + earlier.name() + "')."
                        );
                        break;
                    }
                }
                clauseTypes.add(exComp);
            }

            previouslyCaught.addAll(clauseTypes);
            SemanticType varType = computeCatchVariableType(clauseTypes);
            Set<TokenType> varMods = clause.isMultiCatch() ? EnumSet.of(TokenType.KW_CONST) : Set.of();
            Token varTok = clause.variableName();
            VariableSymbol varSym = new VariableSymbol(
                    varTok.lexeme(),
                    varType,
                    varMods,
                    varTok.pos(),
                    false,
                    false,
                    false
            );
            SemanticModel.CatchPlan plan = new SemanticModel.CatchPlan(clauseTypes, varSym);
            model.recordCatchPlan(clause, plan);
            plans.add(plan);
        }

        // 2. Analyze try-with-resources & tryBlock with caught exceptions active.
        Scope tryScope = new Scope(ScopeKind.BLOCK, context.scope());
        AnalysisContext tryCtx = context.withScope(tryScope);
        pushHandled(previouslyCaught);
        try {
            for (VariableDeclarationStatement resDecl : stmt.resources()) {
                resDecl.accept(sa, tryCtx);
                for (VariableDeclarator declarator : resDecl.declarators()) {
                    Optional<VariableSymbol> symOpt = model.getVariableDeclaration(declarator);
                    if (symOpt.isEmpty()) {
                        continue;
                    }
                    VariableSymbol sym = symOpt.get();
                    model.recordTryResource(resDecl, sym);
                    if (!sym.type().isError() && !BuiltinTypes.isCloseable(sym.type())) {
                        model.diagnostics().error(
                                "E3105",
                                declarator.name().pos(),
                                "Resource '" + sym.name() + "' of type '" + sym.type().displayName()
                                        + "' in try-with-resources must implement 'Closeable'."
                        );
                    }
                }
            }

            for (Statement bodyStmt : stmt.tryBlock().statements()) {
                bodyStmt.accept(sa, tryCtx);
            }
        } finally {
            popHandled();
        }

        // 3. Analyze each catch block in its own scope with its exception variable.
        for (int i = 0; i < stmt.catchClauses().size(); i++) {
            TryStatement.CatchClause clause = stmt.catchClauses().get(i);
            SemanticModel.CatchPlan plan = plans.get(i);
            Scope catchScope = new Scope(ScopeKind.BLOCK, context.scope());
            VariableSymbol varSym = plan.variableSymbol();
            if (!Scope.isUnnamed(varSym.name()) && sa.resolveNonModuleVariable(context.scope(), varSym.name()).isPresent()) {
                model.diagnostics().error(
                        "E3047",
                        clause.variableName().pos(),
                        "Catch variable '" + varSym.name() + "' is already declared in this scope."
                );
            } else {
                catchScope.declareVariable(varSym);
            }
            AnalysisContext catchCtx = context.withScope(catchScope);
            for (Statement s : clause.body().statements()) {
                s.accept(sa, catchCtx);
            }
        }

        // 4. Analyze finally block (if present).
        if (stmt.finallyBlock() != null) {
            Scope finallyScope = new Scope(ScopeKind.BLOCK, context.scope());
            AnalysisContext finallyCtx = context.withScope(finallyScope);
            for (Statement s : stmt.finallyBlock().statements()) {
                s.accept(sa, finallyCtx);
            }
        }

        return PrimitiveType.VOID;
    }

    private SemanticType computeCatchVariableType(List<CompositeSemanticType> clauseTypes) {
        if (clauseTypes.isEmpty()) {
            return ErrorType.INSTANCE;
        }
        CompositeSemanticType common = clauseTypes.getFirst();
        for (int i = 1; i < clauseTypes.size(); i++) {
            common = lowestCommonClassSupertype(common, clauseTypes.get(i));
        }
        return common;
    }

    private static CompositeSemanticType lowestCommonClassSupertype(CompositeSemanticType a, CompositeSemanticType b) {
        if (a.isSubtypeOf(b)) {
            return b;
        }
        if (b.isSubtypeOf(a)) {
            return a;
        }
        Set<CompositeSemanticType> ancestors = Collections.newSetFromMap(new IdentityHashMap<>());
        CompositeSemanticType cur = a;
        while (cur != null && ancestors.add(cur)) {
            cur = cur.superClass().orElse(null);
        }
        cur = b;
        Set<CompositeSemanticType> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        while (cur != null && visited.add(cur)) {
            if (ancestors.contains(cur)) {
                return cur;
            }
            cur = cur.superClass().orElse(null);
        }
        return BuiltinTypes.THROWABLE;
    }
}