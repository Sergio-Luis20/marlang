package com.mar.compiler.semantic.pass;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.subnodes.EnumVariant;
import com.mar.compiler.ast.concrete.subnodes.PropertyAccessor;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;
import com.mar.compiler.semantic.model.GenericSpecialization;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FunctionSymbol;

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
            validateTopLevelOrSpecialized(spec.clonedAst());
        }
        for (GenericSpecialization.FunctionSpecialization spec : model.functionSpecializations()) {
            if (spec.clonedAst().body() != null) {
                validateFunction(spec.clonedAst());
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

        if (!fnSym.signature().returnType().isVoid()
                && !fnSym.signature().returnType().isError()
                && outcome != FlowOutcome.RETURNS) {
            model.diagnostics().error(
                    "E4001",
                    fn.name().pos(),
                    "Function '" + fnSym.name() + "' may exit without returning a value of type '"
                            + fnSym.signature().returnType().displayName() + "'."
            );
        }
    }

    public static boolean definitelyYields(List<Statement> statements) {
        return analyzeSequenceStatic(statements) == FlowOutcome.RETURNS;
    }

    private FlowOutcome analyzeStatement(Statement stmt, boolean emitWarnings) {
        return switch (stmt) {
            case ReturnStatement _, ThrowStatement _ -> FlowOutcome.RETURNS;
            case TryStatement tryStmt -> analyzeTry(tryStmt, emitWarnings);
            case BreakStatement _, ContinueStatement _, YieldStatement _ -> FlowOutcome.JUMPS;
            case BlockStatement block -> analyzeSequence(block.statements(), emitWarnings);
            case IfStatement ifStmt -> analyzeIf(ifStmt, emitWarnings);
            case SwitchStatement switchStmt -> analyzeSwitch(switchStmt, emitWarnings);
            case DoWhileStatement doWhile -> {
                FlowOutcome bodyOutcome = analyzeStatement(doWhile.body(), emitWarnings);
                yield bodyOutcome == FlowOutcome.RETURNS && !containsBreak(doWhile.body())
                        ? FlowOutcome.RETURNS
                        : FlowOutcome.CONTINUES;
            }
            case LabeledStatement labeled -> {
                FlowOutcome inner = analyzeStatement(labeled.statement(), emitWarnings);
                yield inner == FlowOutcome.RETURNS ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
            }
            case WhileStatement whileStmt -> {
                analyzeStatement(whileStmt.body(), emitWarnings);
                if (whileStmt.elseBody() != null) {
                    analyzeStatement(whileStmt.elseBody(), emitWarnings);
                }
                yield FlowOutcome.CONTINUES;
            }
            case ForStatement forStmt -> {
                analyzeStatement(forStmt.body(), emitWarnings);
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

        boolean exhaustive = hasDefault || isEnumSwitchExhaustive(switchStmt);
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
            for (Expression caseExpr : switchCase.expressions()) {
                model.getResolvedEnumVariant(caseExpr).ifPresent(v -> coveredOrdinals.add(v.ordinal()));
            }
        }
        return coveredOrdinals.size() == allVariants.size();
    }

    private static FlowOutcome analyzeSequenceStatic(List<Statement> statements) {
        for (Statement stmt : statements) {
            FlowOutcome out = switch (stmt) {
                case YieldStatement _, ReturnStatement _, ThrowStatement _ -> FlowOutcome.RETURNS;
                case TryStatement tryStmt -> {
                    FlowOutcome tryOut = analyzeSequenceStatic(tryStmt.tryBlock().statements());
                    boolean allYield = (tryOut == FlowOutcome.RETURNS);
                    for (TryStatement.CatchClause c : tryStmt.catchClauses()) {
                        if (analyzeSequenceStatic(c.body().statements()) != FlowOutcome.RETURNS) {
                            allYield = false;
                        }
                    }
                    if (tryStmt.finallyBlock() != null) {
                        FlowOutcome finOut = analyzeSequenceStatic(tryStmt.finallyBlock().statements());
                        if (finOut != FlowOutcome.CONTINUES) {
                            yield finOut;
                        }
                    }
                    yield allYield ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                case BreakStatement _, ContinueStatement _ -> FlowOutcome.JUMPS;
                case BlockStatement block -> analyzeSequenceStatic(block.statements());
                case IfStatement ifStmt -> {
                    FlowOutcome thenOut = analyzeSequenceStatic(List.of(ifStmt.thenBranch()));
                    if (ifStmt.elseBranch() == null) {
                        yield FlowOutcome.CONTINUES;
                    }
                    FlowOutcome elseOut = analyzeSequenceStatic(List.of(ifStmt.elseBranch()));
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
                        if (analyzeSequenceStatic(c.statements()) != FlowOutcome.RETURNS) {
                            allYield = false;
                        }
                    }
                    yield hasDefault && allYield ? FlowOutcome.RETURNS : FlowOutcome.CONTINUES;
                }
                default -> FlowOutcome.CONTINUES;
            };
            if (out != FlowOutcome.CONTINUES) {
                return out;
            }
        }
        return FlowOutcome.CONTINUES;
    }

    private static boolean containsBreak(Statement stmt) {
        return switch (stmt) {
            case BreakStatement _ -> true;
            case BlockStatement block -> block.statements().stream().anyMatch(FlowValidator::containsBreak);
            case IfStatement ifStmt -> containsBreak(ifStmt.thenBranch())
                    || (ifStmt.elseBranch() != null && containsBreak(ifStmt.elseBranch()));
            case LabeledStatement labeled -> containsBreak(labeled.statement());
            case TryStatement tryStmt -> containsBreak(tryStmt.tryBlock())
                    || tryStmt.catchClauses().stream().anyMatch(c -> containsBreak(c.body()))
                    || (tryStmt.finallyBlock() != null && containsBreak(tryStmt.finallyBlock()));
            default -> false;
        };
    }
}