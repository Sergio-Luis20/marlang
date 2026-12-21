package com.mar.compiler.semantic.pass;

import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.util.*;

/**
 * Analyzes brace initializers and static, structural, and dynamic {@code dummy} literal expressions.
 */
final class SemanticDummyAnalyzer {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    SemanticDummyAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    SemanticType analyzeInitializer(InitializerExpression expr, AnalysisContext context) {
        SemanticType expected = context.expectedType();
        if (!(expected instanceof CompositeSemanticType target)
                || (!target.isStruct() && !target.isUnion() && !target.isDummy())) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Inline initializer '{ ... }' requires a target struct, union, or static dummy type."
            );
            return ErrorType.INSTANCE;
        }
        if (target.isRecord()) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Record type '" + target.name() + "' cannot use inline brace initializer; use its constructor."
            );
            return ErrorType.INSTANCE;
        }

        Map<FieldSymbol, Expression> fieldMap = new LinkedHashMap<>();
        List<FieldSymbol> instanceFields = target.instanceFields();

        if (expr.designated()) {
            if (target.isUnion() && expr.fields().size() > 1) {
                model.diagnostics().error("E3048", expr.pos(), "Union initializer for '" + target.name() + "' can initialize at most one field.");
            }
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                String fname = fi.fieldName().lexeme();
                Optional<FieldSymbol> fieldOpt = target.resolveField(fname);
                if (fieldOpt.isEmpty() || fieldOpt.get().isStatic()) {
                    sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error("E3066", fi.fieldName().pos(), "Type '" + target.name() + "' has no instance field named '" + fname + "'.");
                    continue;
                }
                FieldSymbol field = fieldOpt.get();
                if (!sa.isMemberAccessible(field.modifiers(), field.owner(), target, true, context)) {
                    sa.reportInaccessibleMember(fi.fieldName().pos(), "Field", fname, field.owner());
                }
                if (fieldMap.containsKey(field)) {
                    model.diagnostics().error("E3048", fi.fieldName().pos(), "Duplicate field '" + fname + "' in initializer for '" + target.name() + "'.");
                }
                SemanticType valType = sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                BigInteger intLit = sa.extractIntLiteralValue(fi.value());
                DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(fi.value());
                if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.markZeroInitialized(fi.value());
                } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            fi.value().pos(),
                            "Cannot initialize field '" + fname + "' of type '" + field.type().displayName()
                                    + "' with value of type '" + valType.displayName() + "'."
                    );
                } else {
                    sa.adaptFloatLiteralIfUntyped(fi.value(), field.type());
                }
                fieldMap.put(field, fi.value());
            }
        } else {
            int maxAllowed = target.isUnion() ? Math.min(1, instanceFields.size()) : instanceFields.size();
            if (expr.fields().size() > maxAllowed) {
                model.diagnostics().error(
                        "E3048",
                        expr.pos(),
                        "Too many initializer values for '" + target.name() + "' (expected at most "
                                + maxAllowed + ", got " + expr.fields().size() + ")."
                );
            }
            for (int i = 0; i < expr.fields().size(); i++) {
                Expression valExpr = expr.fields().get(i).value();
                if (i >= maxAllowed) {
                    sa.visitExpression(valExpr, context.withoutCalleeAndExpectedType());
                    continue;
                }
                FieldSymbol field = instanceFields.get(i);
                if (!sa.isMemberAccessible(field.modifiers(), field.owner(), target, true, context)) {
                    sa.reportInaccessibleMember(valExpr.pos(), "Field", field.name(), field.owner());
                }
                SemanticType valType = sa.visitExpression(valExpr, context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                BigInteger intLit = sa.extractIntLiteralValue(valExpr);
                DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(valExpr);
                if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.markZeroInitialized(valExpr);
                } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                    model.diagnostics().error(
                            "E3048",
                            valExpr.pos(),
                            "Cannot initialize field '" + field.name() + "' of type '" + field.type().displayName()
                                    + "' with value of type '" + valType.displayName() + "'."
                    );
                } else {
                    sa.adaptFloatLiteralIfUntyped(valExpr, field.type());
                }
                fieldMap.put(field, valExpr);
            }
        }

        model.recordInitializerPlan(expr, new SemanticModel.InitializerPlan(target, fieldMap));
        return target;
    }

    SemanticType analyzeDummyLiteral(DummyLiteralExpression expr, AnalysisContext context) {
        SemanticType expected = context.expectedType();

        // Case 1: Static dummy literal (e.g. User u = { username: "Fulano", registered: true };)
        if (expected instanceof CompositeSemanticType comp && comp.isDummy()) {
            Set<String> seen = new HashSet<>();
            List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
            for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
                String fname = fi.name().lexeme();
                if (!seen.add(fname)) {
                    model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dummy literal for '" + comp.name() + "'.");
                }
                Optional<FieldSymbol> fieldOpt = comp.resolveField(fname);
                if (fieldOpt.isEmpty()) {
                    if (fi.hasValue()) {
                        sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                    }
                    model.diagnostics().error("E3066", fi.name().pos(), "Static dummy '" + comp.name() + "' has no field named '" + fname + "'.");
                    continue;
                }
                FieldSymbol field = fieldOpt.get();
                if (fi.hasExplicitType()) {
                    SemanticType expType = sa.resolver(context).resolve(fi.explicitType());
                    if (!expType.isError() && !expType.equals(field.type())) {
                        model.diagnostics().error(
                                "E3048",
                                fi.explicitType().pos(),
                                "Explicit type '" + expType.displayName() + "' does not match field '" + fname
                                        + "' of type '" + field.type().displayName() + "' in '" + comp.name() + "'."
                        );
                    }
                }
                if (fi.hasValue()) {
                    SemanticType valType = sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(field.type()));
                    BigInteger intLit = sa.extractIntLiteralValue(fi.value());
                    DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(fi.value());
                    if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                        model.markZeroInitialized(fi.value());
                    } else if (!TypeCompatibility.isAssignable(field.type(), valType, intLit, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                fi.value().pos(),
                                "Cannot initialize field '" + fname + "' of type '" + field.type().displayName()
                                        + "' with value of type '" + valType.displayName() + "'."
                        );
                    } else {
                        sa.adaptFloatLiteralIfUntyped(fi.value(), field.type());
                    }
                }
                plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, field.type(), field, fi.value()));
            }
            model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(comp, plans));
            return comp;
        }

        // Case 2: Structural dummy target (e.g. move({ x: 1.0f, y: 2.0f }))
        if (expected instanceof StructuralDummyType sd) {
            Map<String, StructuralDummyType.FieldSpec> reqByName = new LinkedHashMap<>();
            for (StructuralDummyType.FieldSpec fs : sd.fields()) {
                reqByName.put(fs.name(), fs);
            }
            Set<String> seen = new HashSet<>();
            List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
            for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
                String fname = fi.name().lexeme();
                if (!seen.add(fname)) {
                    model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dummy literal.");
                }
                StructuralDummyType.FieldSpec req = reqByName.get(fname);
                SemanticType fieldType = req != null ? req.type() : null;
                if (fi.hasExplicitType()) {
                    SemanticType explicit = sa.resolver(context).resolve(fi.explicitType());
                    if (fieldType == null) fieldType = explicit;
                }
                if (fi.hasValue()) {
                    AnalysisContext valCtx = context.withoutCalleeAndExpectedType();
                    if (fieldType != null) valCtx = valCtx.withExpectedType(fieldType);
                    SemanticType valType = sa.visitExpression(fi.value(), valCtx);
                    if (fieldType != null) {
                        BigInteger intLit = sa.extractIntLiteralValue(fi.value());
                        DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(fi.value());
                        if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                            model.markZeroInitialized(fi.value());
                        } else if (!TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                            model.diagnostics().error(
                                    "E3048",
                                    fi.value().pos(),
                                    "Cannot initialize field '" + fname + "' of type '" + fieldType.displayName()
                                            + "' with value of type '" + valType.displayName() + "'."
                            );
                        } else {
                            sa.adaptFloatLiteralIfUntyped(fi.value(), fieldType);
                        }
                    } else {
                        fieldType = valType;
                    }
                }
                if (req != null) {
                    plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, req.type(), null, fi.value()));
                }
            }
            for (StructuralDummyType.FieldSpec req : sd.fields()) {
                if (!seen.contains(req.name())) {
                    model.diagnostics().error(
                            "E3048",
                            expr.pos(),
                            "Missing required field '" + req.name() + "' of type '" + req.type().displayName()
                                    + "' for structural parameter '" + sd.displayName() + "'."
                    );
                }
            }
            model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(sd, plans));
            return sd;
        }

        // Case 3: Dynamic dummy literal ({ a: 1, float x: 2, int(int, int) sum: null })
        Set<String> seen = new HashSet<>();
        List<SemanticModel.DummyLiteralPlan.DummyFieldPlan> plans = new ArrayList<>();
        for (DummyLiteralExpression.DummyFieldInit fi : expr.fields()) {
            String fname = fi.name().lexeme();
            if (!seen.add(fname)) {
                model.diagnostics().error("E3048", fi.name().pos(), "Duplicate field '" + fname + "' in dynamic dummy literal.");
            }
            SemanticType fieldType;
            if (fi.hasExplicitType()) {
                fieldType = sa.resolver(context).resolve(fi.explicitType());
                if (fieldType.isVoid()) {
                    model.diagnostics().error("E2015", fi.explicitType().pos(), "Dummy field '" + fname + "' cannot have type 'void'.");
                    fieldType = ErrorType.INSTANCE;
                }
                if (fi.hasValue()) {
                    SemanticType valType = sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType().withExpectedType(fieldType));
                    BigInteger intLit = sa.extractIntLiteralValue(fi.value());
                    DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(fi.value());
                    if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                        model.markZeroInitialized(fi.value());
                    } else if (!TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
                        model.diagnostics().error(
                                "E3048",
                                fi.value().pos(),
                                "Cannot initialize dynamic dummy field '" + fname + "' of type '" + fieldType.displayName()
                                        + "' with value of type '" + valType.displayName() + "'."
                        );
                    } else {
                        sa.adaptFloatLiteralIfUntyped(fi.value(), fieldType);
                    }
                }
            } else {
                SemanticType valType = sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
                if (valType.isVoid()) {
                    model.diagnostics().error("E3042", fi.value().pos(), "Cannot initialize dynamic dummy field '" + fname + "' with 'void'.");
                    fieldType = ErrorType.INSTANCE;
                } else {
                    fieldType = valType;
                }
            }
            plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, fieldType, null, fi.value()));
        }
        model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(DummySemanticType.INSTANCE, plans));
        return DummySemanticType.INSTANCE;
    }
}