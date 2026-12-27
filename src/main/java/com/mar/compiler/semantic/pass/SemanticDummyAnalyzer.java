package com.mar.compiler.semantic.pass;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.SwitchCase;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.math.BigInteger;
import java.util.*;

/**
 * Analyzes brace initializers, heap {@code new { ... }} POD allocations, static/structural/dynamic
 * {@code dummy} literals, and flow-sensitive static {@code CastException} detection for dummy fields.
 */
final class SemanticDummyAnalyzer {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    private final Map<VariableSymbol, Map<String, SemanticType>> varSchemas = new IdentityHashMap<>();
    private final Map<VariableSymbol, CompositeSemanticType> staticDummyVars = new IdentityHashMap<>();
    private final Set<VariableSymbol> exactStaticDummyVars = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Expression, Map<String, SemanticType>> exprSchemas = new IdentityHashMap<>();
    private final Map<Expression, SemanticType> knownDynamicExprTypes = new IdentityHashMap<>();
    private final Set<Expression> knownStaticDummyFieldExprs = Collections.newSetFromMap(new IdentityHashMap<>());

    SemanticDummyAnalyzer(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    // ==================== new { ... } / new Type { ... } ====================

    SemanticType analyzeNewBrace(NewBraceExpression expr, AnalysisContext context) {
        SemanticType rawTarget;
        Position typeErrPos;
        if (expr.hasExplicitType()) {
            rawTarget = sa.resolver(context).resolve(expr.explicitType());
            typeErrPos = expr.explicitType().pos();
        } else {
            SemanticType expected = context.expectedType();
            if (expected instanceof ManagedRefSemanticType(SemanticType inner)) {
                rawTarget = inner;
                typeErrPos = expr.pos();
            } else {
                sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
                model.diagnostics().error(
                        "E3048",
                        expr.pos(),
                        "Heap initializer 'new { ... }' requires an expected managed reference type 'T^' (or specify 'new Type { ... }')."
                );
                return ErrorType.INSTANCE;
            }
        }

        if (rawTarget.isError()) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            return ErrorType.INSTANCE;
        }
        if (rawTarget instanceof CompositeSemanticType dummyTarget && dummyTarget.isDummy()) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            model.diagnostics().error(
                    "E3048",
                    typeErrPos,
                    "Static dummy '" + dummyTarget.name()
                            + "' is always heap-allocated implicitly; omit 'new' and write '{ ... }'."
            );
            return ErrorType.INSTANCE;
        }
        if (!(rawTarget instanceof CompositeSemanticType target)
                || (!target.isStruct() && !target.isUnion())) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            model.diagnostics().error(
                    "E3048",
                    typeErrPos,
                    "Heap brace initializer 'new { ... }' requires a 'struct' or 'union' type (got '"
                            + rawTarget.displayName() + "')."
            );
            return ErrorType.INSTANCE;
        }
        if (target.isRecord()) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            model.diagnostics().error(
                    "E3048",
                    typeErrPos,
                    "Record type '" + target.name() + "' cannot use 'new { ... }'; use 'new " + target.name() + "(...)'."
            );
            return ErrorType.INSTANCE;
        }
        if (!model.layout().isSized(target)) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            model.diagnostics().error(
                    "E3055",
                    typeErrPos,
                    "Cannot allocate unsized type '" + target.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        SemanticType initType = sa.visitExpression(
                expr.initializer(),
                context.withoutCalleeAndExpectedType().withExpectedType(target)
        );
        if (!initType.isError() && !initType.equals(target)) {
            model.diagnostics().error(
                    "E3048",
                    expr.initializer().pos(),
                    "Initializer expression does not produce target type '" + target.displayName() + "'."
            );
            return ErrorType.INSTANCE;
        }

        model.recordNewBraceTarget(expr, target);
        return new ManagedRefSemanticType(target);
    }

    // ==================== Brace Initializers & Dummy Literals ====================

    SemanticType analyzeInitializer(InitializerExpression expr, AnalysisContext context) {
        SemanticType expected = context.expectedType();
        if (expected instanceof FixedArraySemanticType fixedArr) {
            return analyzeFixedArrayInitializer(expr, fixedArr, context);
        }
        if (expected instanceof SliceSemanticType sliceTarget) {
            return analyzeSliceInitializer(expr, sliceTarget, context);
        }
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
        List<FieldSymbol> instanceFields = target.allInstanceFields();

        if (expr.designated()) {
            if (target.isUnion() && expr.fields().size() > 1) {
                model.diagnostics().error("E3048", expr.pos(), "Union initializer for '" + target.name() + "' can initialize at most one field.");
            }
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                String fname = fi.fieldName().lexeme();
                Optional<FieldSymbol> fieldOpt = target.resolveFieldInHierarchy(fname);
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
                    checkDynamicUnboxing(field.type(), fi.value(), false, fi.value().pos());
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
                    checkDynamicUnboxing(field.type(), valExpr, false, valExpr.pos());
                }
                fieldMap.put(field, valExpr);
            }
        }

        model.recordInitializerPlan(expr, new SemanticModel.InitializerPlan(target, fieldMap));
        return target;
    }

    private SemanticType analyzeFixedArrayInitializer(
            InitializerExpression expr,
            FixedArraySemanticType target,
            AnalysisContext context
    ) {
        if (expr.designated()) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Fixed-size array '" + target.displayName() + "' requires a positional initializer '{ e0, e1, ... }'."
            );
            return ErrorType.INSTANCE;
        }
        if (expr.fields().size() > target.length()) {
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Too many initializer elements for '" + target.displayName()
                            + "' (expected at most " + target.length() + ", got " + expr.fields().size() + ")."
            );
        }
        SemanticType elemType = target.elementType();
        List<Expression> elemExprs = new ArrayList<>(Math.min(expr.fields().size(), (int) target.length()));
        for (int i = 0; i < expr.fields().size(); i++) {
            Expression valExpr = expr.fields().get(i).value();
            if (i >= target.length()) {
                sa.visitExpression(valExpr, context.withoutCalleeAndExpectedType());
                continue;
            }
            SemanticType valType = sa.visitExpression(valExpr, context.withoutCalleeAndExpectedType().withExpectedType(elemType));
            BigInteger intLit = sa.extractIntLiteralValue(valExpr);
            DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(valExpr);
            if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(elemType, valType, intLit, floatLit, true)) {
                model.markZeroInitialized(valExpr);
            } else if (!TypeCompatibility.isAssignable(elemType, valType, intLit, floatLit, true)) {
                model.diagnostics().error(
                        "E3048",
                        valExpr.pos(),
                        "Cannot initialize element " + i + " of '" + target.displayName()
                                + "' with value of type '" + valType.displayName() + "'."
                );
            } else {
                sa.adaptFloatLiteralIfUntyped(valExpr, elemType);
                checkDynamicUnboxing(elemType, valExpr, false, valExpr.pos());
            }
            elemExprs.add(valExpr);
        }
        model.recordFixedArrayInitPlan(expr, new SemanticModel.FixedArrayInitPlan(target, elemExprs));
        return target;
    }

    private SemanticType analyzeSliceInitializer(
            InitializerExpression expr,
            SliceSemanticType target,
            AnalysisContext context
    ) {
        if (expr.designated()) {
            for (InitializerExpression.FieldInit fi : expr.fields()) {
                sa.visitExpression(fi.value(), context.withoutCalleeAndExpectedType());
            }
            model.diagnostics().error(
                    "E3048",
                    expr.pos(),
                    "Slice '" + target.displayName() + "' requires a positional initializer '{ e0, e1, ... }'."
            );
            return ErrorType.INSTANCE;
        }
        SemanticType elemType = target.elementType();
        List<Expression> elemExprs = new ArrayList<>(expr.fields().size());
        for (int i = 0; i < expr.fields().size(); i++) {
            Expression valExpr = expr.fields().get(i).value();
            SemanticType valType = sa.visitExpression(valExpr, context.withoutCalleeAndExpectedType().withExpectedType(elemType));
            BigInteger intLit = sa.extractIntLiteralValue(valExpr);
            DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(valExpr);
            if (valType == NullType.INSTANCE && TypeCompatibility.isAssignable(elemType, valType, intLit, floatLit, true)) {
                model.markZeroInitialized(valExpr);
            } else if (!TypeCompatibility.isAssignable(elemType, valType, intLit, floatLit, true)) {
                model.diagnostics().error(
                        "E3048",
                        valExpr.pos(),
                        "Cannot initialize element " + i + " of '" + target.displayName()
                                + "' with value of type '" + valType.displayName() + "'."
                );
            } else {
                sa.adaptFloatLiteralIfUntyped(valExpr, elemType);
                checkDynamicUnboxing(elemType, valExpr, false, valExpr.pos());
            }
            elemExprs.add(valExpr);
        }
        model.recordSliceInitPlan(expr, new SemanticModel.SliceInitPlan(target, elemExprs));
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
                Optional<FieldSymbol> fieldOpt = comp.resolveFieldInHierarchy(fname);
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
                        checkDynamicUnboxing(field.type(), fi.value(), false, fi.value().pos());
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
                    if (fieldType != null && !explicit.isError() && !TypeCompatibility.isAssignable(fieldType, explicit, null, null, false)) {
                        model.diagnostics().error(
                                "E3048",
                                fi.explicitType().pos(),
                                "Field '" + fname + "' with type '" + explicit.displayName()
                                        + "' is incompatible with required type '" + fieldType.displayName() + "'."
                        );
                    }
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
                            checkDynamicUnboxing(fieldType, fi.value(), false, fi.value().pos());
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
        Map<String, SemanticType> litSchema = new LinkedHashMap<>();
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
                        checkDynamicUnboxing(fieldType, fi.value(), false, fi.value().pos());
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
            validateDynamicDummyFieldName(fname, fieldType, fi.name().pos());
            plans.add(new SemanticModel.DummyLiteralPlan.DummyFieldPlan(fname, fieldType, null, fi.value()));
            if (!fieldType.isError() && fieldType != NullType.INSTANCE && fieldType != DynamicValueType.INSTANCE) {
                litSchema.put(fname, fieldType);
            }
        }
        exprSchemas.put(expr, litSchema);
        model.recordDummyLiteralPlan(expr, new SemanticModel.DummyLiteralPlan(DummySemanticType.INSTANCE, plans));
        return DummySemanticType.INSTANCE;
    }

    // ==================== Static CastException Detection & Flow-Sensitive Schema Tracking ====================

    void recordEmptyBraceDummySchema(BlockExpression expr) {
        exprSchemas.put(expr, new LinkedHashMap<>());
    }

    void onVariableInitialized(VariableSymbol sym, Expression initExpr) {
        if (sym == null || initExpr == null) {
            return;
        }
        boolean isDynDummyVar = sym.type() instanceof DummySemanticType;
        boolean isStaticDummyVar = sym.type() instanceof CompositeSemanticType sc && sc.isDummy();
        if (!isDynDummyVar && !isStaticDummyVar) {
            return;
        }
        CompositeSemanticType exactComp = exactStaticDummyTypeOf(initExpr);
        if (exactComp != null) {
            staticDummyVars.put(sym, exactComp);
            exactStaticDummyVars.add(sym);
            varSchemas.put(sym, new LinkedHashMap<>(staticDummySchema(exactComp)));
            return;
        }
        CompositeSemanticType staticComp = knownStaticDummyTypeOf(initExpr);
        if (staticComp != null) {
            staticDummyVars.put(sym, staticComp);
            exactStaticDummyVars.remove(sym);
            varSchemas.put(sym, new LinkedHashMap<>(staticDummySchema(staticComp)));
            return;
        }
        if (isStaticDummyVar) {
            CompositeSemanticType declared = (CompositeSemanticType) sym.type();
            staticDummyVars.put(sym, declared);
            exactStaticDummyVars.remove(sym);
            varSchemas.put(sym, new LinkedHashMap<>(staticDummySchema(declared)));
            return;
        }
        staticDummyVars.remove(sym);
        exactStaticDummyVars.remove(sym);
        Map<String, SemanticType> freshSchema = extractFreshOrStaticSchema(initExpr);
        if (freshSchema != null) {
            varSchemas.put(sym, new LinkedHashMap<>(freshSchema));
        } else {
            varSchemas.remove(sym);
        }
    }

    void onVariableReassigned(VariableSymbol sym, Expression rhsExpr) {
        if (sym == null) {
            return;
        }
        varSchemas.remove(sym);
        staticDummyVars.remove(sym);
        exactStaticDummyVars.remove(sym);
        boolean isAnyDummy = sym.type() instanceof DummySemanticType
                || (sym.type() instanceof CompositeSemanticType sc && sc.isDummy());
        if (isAnyDummy && rhsExpr != null) {
            onVariableInitialized(sym, rhsExpr);
        }
    }

    void onDynamicFieldRead(MemberAccessExpression mem, Expression objExpr, String fieldName) {
        CompositeSemanticType knownStatic = knownStaticDummyTypeOf(objExpr);
        if (knownStatic != null) {
            knownStatic.resolveFieldInHierarchy(fieldName).ifPresent(f -> {
                knownDynamicExprTypes.put(mem, f.type());
                knownStaticDummyFieldExprs.add(mem);
            });
            return;
        }
        Map<String, SemanticType> schema = extractSchemaOf(objExpr);
        if (schema != null && schema.containsKey(fieldName)) {
            knownDynamicExprTypes.put(mem, schema.get(fieldName));
        }
    }

    void onDynamicFieldAssigned(
            Expression objExpr,
            String fieldName,
            Expression valExpr,
            SemanticType valType,
            BigInteger intLit,
            DecodedLiteral.FloatLiteral floatLit,
            Position errPos
    ) {
        if (valType == null || valType.isError()) {
            return;
        }
        validateDynamicDummyFieldName(fieldName, valType, errPos);
        CompositeSemanticType knownStatic = knownStaticDummyTypeOf(objExpr);
        if (knownStatic != null) {
            Optional<FieldSymbol> fOpt = knownStatic.resolveFieldInHierarchy(fieldName);
            if (fOpt.isEmpty()) {
                CompositeSemanticType exactStatic = exactStaticDummyTypeOf(objExpr);
                if (exactStatic != null) {
                    model.diagnostics().error(
                            "E3066",
                            errPos,
                            "Static dummy '" + exactStatic.name() + "' has no field named '" + fieldName + "'."
                    );
                }
                return;
            }
            SemanticType existing = fOpt.get().type();
            if (valType != NullType.INSTANCE && !isDynamicAssignCompatible(existing, valType, intLit, floatLit)) {
                model.diagnostics().error(
                        "E3049",
                        errPos,
                        "Static CastException: field '" + fieldName + "' of static dummy '" + knownStatic.name()
                                + "' has type '" + existing.displayName() + "', cannot assign value of type '"
                                + valType.displayName() + "'."
                );
            }
            return;
        }
        Map<String, SemanticType> schema = extractSchemaOf(objExpr);
        if (schema == null) {
            return;
        }
        SemanticType existing = schema.get(fieldName);
        if (existing != null) {
            if (valType != NullType.INSTANCE && !isDynamicAssignCompatible(existing, valType, intLit, floatLit)) {
                model.diagnostics().error(
                        "E3049",
                        errPos,
                        "Static CastException: dummy field '" + fieldName + "' has known type '"
                                + existing.displayName() + "', cannot assign value of type '"
                                + valType.displayName() + "'."
                );
            }
            return;
        }
        // Field does not exist in schema yet: if objExpr is a tracked dynamic dummy variable, record the new field type!
        SemanticType objType = model.getExpressionType(objExpr).orElse(ErrorType.INSTANCE);
        if (objType instanceof DummySemanticType
                && objExpr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v
                && varSchemas.containsKey(v)
                && !staticDummyVars.containsKey(v)) {
            if (valType != NullType.INSTANCE && valType != DynamicValueType.INSTANCE) {
                varSchemas.get(v).put(fieldName, valType);
            }
        }
    }

    void onDummyMethodCalled(
            CallExpression call,
            MemberAccessExpression mem,
            MemberKind kind,
            List<Expression> rawArgs,
            List<SemanticType> argTypes,
            Position callPos
    ) {
        Expression objExpr = mem.object();
        SemanticType rawObjType = model.getExpressionType(objExpr).orElse(ErrorType.INSTANCE);
        SemanticType baseObjType = unwrapRefOrPtr(rawObjType);
        Optional<String> constKey = !rawArgs.isEmpty() ? sa.getConstantString(rawArgs.getFirst()) : Optional.empty();

        CompositeSemanticType knownStatic = knownStaticDummyTypeOf(objExpr);
        switch (kind) {
            case DUMMY_GET -> {
                if (constKey.isPresent()) {
                    String k = constKey.get();
                    if (knownStatic != null) {
                        Optional<FieldSymbol> fOpt = knownStatic.resolveFieldInHierarchy(k);
                        if (fOpt.isEmpty()) {
                            CompositeSemanticType exactStatic = exactStaticDummyTypeOf(objExpr);
                            if (exactStatic != null) {
                                model.diagnostics().error(
                                        "E3066",
                                        rawArgs.getFirst().pos(),
                                        "Static dummy '" + exactStatic.name() + "' has no field named '" + k + "'."
                                );
                            }
                        } else {
                            knownDynamicExprTypes.put(call, fOpt.get().type());
                            knownStaticDummyFieldExprs.add(call);
                        }
                    } else {
                        Map<String, SemanticType> schema = extractSchemaOf(objExpr);
                        if (schema != null && schema.containsKey(k)) {
                            knownDynamicExprTypes.put(call, schema.get(k));
                        }
                    }
                }
            }
            case DUMMY_SET -> {
                if (constKey.isPresent() && rawArgs.size() >= 2 && argTypes.size() >= 2) {
                    String k = constKey.get();
                    Expression valExpr = rawArgs.get(1);
                    SemanticType valType = argTypes.get(1);
                    BigInteger intLit = sa.extractIntLiteralValue(valExpr);
                    DecodedLiteral.FloatLiteral floatLit = sa.extractFloatLiteral(valExpr);

                    if (knownStatic != null) {
                        Optional<FieldSymbol> fieldOpt = knownStatic.resolveFieldInHierarchy(k);
                        if (fieldOpt.isEmpty()) {
                            CompositeSemanticType exactStatic = exactStaticDummyTypeOf(objExpr);
                            if (exactStatic != null) {
                                model.diagnostics().error(
                                        "E3066",
                                        rawArgs.getFirst().pos(),
                                        "Static dummy '" + exactStatic.name() + "' has no field named '" + k + "'."
                                );
                            }
                        } else {
                            SemanticType fType = fieldOpt.get().type();
                            if (valType != NullType.INSTANCE && !valType.isError()
                                    && !isDynamicAssignCompatible(fType, valType, intLit, floatLit)) {
                                model.diagnostics().error(
                                        "E3049",
                                        valExpr.pos(),
                                        "Static CastException: field '" + k + "' of static dummy '" + knownStatic.name()
                                                + "' has type '" + fType.displayName()
                                                + "', cannot set value of type '" + valType.displayName() + "'."
                                );
                            }
                        }
                    } else {
                        onDynamicFieldAssigned(objExpr, k, valExpr, valType, intLit, floatLit, valExpr.pos());
                    }
                }
            }
            case DUMMY_FORCE_SET -> {
                if (constKey.isPresent() && argTypes.size() >= 2) {
                    validateDynamicDummyFieldName(constKey.get(), argTypes.get(1), rawArgs.getFirst().pos());
                }
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v)) {
                    if (constKey.isPresent() && argTypes.size() >= 2) {
                        SemanticType vt = argTypes.get(1);
                        if (!vt.isError() && vt != NullType.INSTANCE && vt != DynamicValueType.INSTANCE) {
                            varSchemas.get(v).put(constKey.get(), vt);
                        } else {
                            varSchemas.get(v).remove(constKey.get());
                        }
                    } else {
                        varSchemas.remove(v);
                    }
                } else if (v == null) {
                    // Mutating through an untracked expression / alias (e.g. 'b.forceSet(...)' where 'b = a')
                    // may change the schema of any tracked dynamic dummy.
                    invalidateDynamicSchemas();
                }
            }
            case DUMMY_SET_IF_ABSENT -> {
                if (constKey.isPresent() && argTypes.size() >= 2) {
                    validateDynamicDummyFieldName(constKey.get(), argTypes.get(1), rawArgs.getFirst().pos());
                }
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v) && constKey.isPresent() && argTypes.size() >= 2) {
                    Map<String, SemanticType> sc = varSchemas.get(v);
                    if (!sc.containsKey(constKey.get())) {
                        SemanticType vt = argTypes.get(1);
                        if (!vt.isError() && vt != NullType.INSTANCE && vt != DynamicValueType.INSTANCE) {
                            sc.put(constKey.get(), vt);
                        }
                    }
                }
            }
            case DUMMY_REMOVE -> {
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v)) {
                    if (constKey.isPresent()) {
                        varSchemas.get(v).remove(constKey.get());
                    } else {
                        varSchemas.remove(v);
                    }
                } else if (v == null) {
                    invalidateDynamicSchemas();
                }
            }
            case DUMMY_CLEAR -> {
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v)) {
                    varSchemas.get(v).clear();
                } else if (v == null) {
                    invalidateDynamicSchemas();
                }
            }
            case DUMMY_ADD_ALL -> {
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v)) {
                    Map<String, SemanticType> srcSchema = !rawArgs.isEmpty() ? extractSchemaOf(rawArgs.getFirst()) : null;
                    if (srcSchema != null) {
                        varSchemas.get(v).putAll(srcSchema);
                    } else {
                        varSchemas.remove(v);
                    }
                } else if (v == null) {
                    invalidateDynamicSchemas();
                }
            }
            case DUMMY_ADD_ALL_IF_ABSENT -> {
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticDummyVars.containsKey(v)) {
                    Map<String, SemanticType> srcSchema = !rawArgs.isEmpty() ? extractSchemaOf(rawArgs.getFirst()) : null;
                    if (srcSchema != null) {
                        Map<String, SemanticType> dst = varSchemas.get(v);
                        for (var entry : srcSchema.entrySet()) {
                            dst.putIfAbsent(entry.getKey(), entry.getValue());
                        }
                    }
                }
            }
            default -> {
            }
        }
    }

    void checkDynamicUnboxing(SemanticType targetType, Expression valueExpr, boolean explicitCast, Position errPos) {
        if (targetType == null || targetType.isError() || targetType == DynamicValueType.INSTANCE || valueExpr == null) {
            return;
        }
        SemanticType knownType = knownDynamicExprTypes.get(valueExpr);
        if (knownType == null || knownType.isError() || knownType == DynamicValueType.INSTANCE) {
            return;
        }
        boolean isFromStaticDummy = knownStaticDummyFieldExprs.contains(valueExpr);
        // For dynamic dummies, an explicit cast '(T) d.x' explicitly opts into runtime validation;
        // for static dummies (fixed layout), even explicit casts are strictly checked at compile time.
        if (explicitCast && !isFromStaticDummy) {
            return;
        }
        if (!isDynamicUnboxCompatible(targetType, knownType, explicitCast)) {
            model.diagnostics().error(
                    "E3049",
                    errPos,
                    "Static CastException: " + (isFromStaticDummy ? "static dummy" : "dynamic")
                            + " field has known type '" + knownType.displayName()
                            + "', which cannot be converted to '" + targetType.displayName() + "'."
            );
        }
    }

    void checkDynamicCalleeKnownType(Expression calleeExpr, Position callPos) {
        SemanticType knownType = knownDynamicExprTypes.get(calleeExpr);
        if (knownType == null || knownType.isError() || knownType == DynamicValueType.INSTANCE) {
            return;
        }
        boolean callable = knownType instanceof FunctionSemanticType
                || TypeCompatibility.isDelegateType(knownType);
        if (!callable) {
            model.diagnostics().error(
                    "E3049",
                    callPos,
                    "Static CastException: dynamic field has known non-callable type '" + knownType.displayName() + "'."
            );
        }
    }

    void checkStructuralArgument(StructuralDummyType target, Expression argExpr, Position errPos) {
        Map<String, SemanticType> schema = extractSchemaOf(argExpr);
        if (schema == null) {
            return;
        }
        for (StructuralDummyType.FieldSpec req : target.fields()) {
            if (schema.containsKey(req.name())) {
                SemanticType avail = schema.get(req.name());
                if (!isDynamicUnboxCompatible(req.type(), avail, false)) {
                    model.diagnostics().error(
                            "E3049",
                            errPos,
                            "Static CastException: field '" + req.name() + "' has known type '"
                                    + avail.displayName() + "', expected '" + req.type().displayName()
                                    + "' for structural parameter '" + target.displayName() + "'."
                    );
                }
            }
        }
    }

    void invalidateSchemaOnCallArg(Expression argExpr, SemanticType paramType) {
        boolean mayMutateDummy = paramType instanceof DummySemanticType
                || (paramType == ObjectSemanticType.INSTANCE
                && model.getExpressionType(argExpr).orElse(ErrorType.INSTANCE) instanceof DummySemanticType);
        if (mayMutateDummy) {
            VariableSymbol v = trackedVarOf(argExpr);
            if (v != null) {
                if (!staticDummyVars.containsKey(v)) {
                    varSchemas.remove(v);
                }
            } else {
                // Passing an untracked alias (e.g. 'change(b)' where 'b = a') may mutate any tracked dynamic dummy.
                invalidateDynamicSchemas();
            }
        }
    }

    void invalidateDynamicSchemas() {
        varSchemas.keySet().retainAll(staticDummyVars.keySet());
    }

    // ==================== Control-Flow Schema Snapshots & Merging ====================

    record SchemaSnapshot(
            Map<VariableSymbol, Map<String, SemanticType>> schemas,
            Map<VariableSymbol, CompositeSemanticType> staticDummies,
            Set<VariableSymbol> exactStaticDummies
    ) {
    }

    SchemaSnapshot snapshotSchemas() {
        Map<VariableSymbol, Map<String, SemanticType>> snap = new IdentityHashMap<>();
        for (var entry : varSchemas.entrySet()) {
            snap.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        Set<VariableSymbol> exactCopy = Collections.newSetFromMap(new IdentityHashMap<>());
        exactCopy.addAll(exactStaticDummyVars);
        return new SchemaSnapshot(snap, new IdentityHashMap<>(staticDummyVars), exactCopy);
    }

    void restoreSchemas(SchemaSnapshot snap) {
        varSchemas.clear();
        for (var entry : snap.schemas().entrySet()) {
            varSchemas.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        staticDummyVars.clear();
        staticDummyVars.putAll(snap.staticDummies());
        exactStaticDummyVars.clear();
        exactStaticDummyVars.addAll(snap.exactStaticDummies());
    }

    void mergeSchemas(SchemaSnapshot branchA, SchemaSnapshot branchB) {
        varSchemas.clear();
        for (var entry : branchA.schemas().entrySet()) {
            VariableSymbol sym = entry.getKey();
            Map<String, SemanticType> mapB = branchB.schemas().get(sym);
            if (mapB == null) {
                continue;
            }
            Map<String, SemanticType> intersected = new LinkedHashMap<>();
            for (var fe : entry.getValue().entrySet()) {
                SemanticType otherType = mapB.get(fe.getKey());
                if (otherType != null && otherType.equals(fe.getValue())) {
                    intersected.put(fe.getKey(), fe.getValue());
                }
            }
            varSchemas.put(sym, intersected);
        }
        staticDummyVars.clear();
        exactStaticDummyVars.clear();
        for (var entry : branchA.staticDummies().entrySet()) {
            VariableSymbol sym = entry.getKey();
            CompositeSemanticType other = branchB.staticDummies().get(sym);
            if (other != null && other.equals(entry.getValue())) {
                staticDummyVars.put(sym, entry.getValue());
                if (branchA.exactStaticDummies().contains(sym) && branchB.exactStaticDummies().contains(sym)) {
                    exactStaticDummyVars.add(sym);
                }
            }
        }
    }

    void invalidateSchemasForLoop() {
        varSchemas.clear();
        staticDummyVars.clear();
        exactStaticDummyVars.clear();
    }

    // ==================== Compatibility & Extraction Helpers ====================

    private void validateDynamicDummyFieldName(String fname, SemanticType fieldType, Position errPos) {
        if (DeclarationCollector.DUMMY_BUILTIN_PROPERTIES.contains(fname)) {
            model.diagnostics().error(
                    "E3048",
                    errPos,
                    "Dummy field '" + fname + "' conflicts with built-in dummy property '" + fname + "'."
            );
            return;
        }
        boolean callable = fieldType instanceof FunctionSemanticType || TypeCompatibility.isDelegateType(fieldType);
        if (callable && DeclarationCollector.DUMMY_BUILTIN_METHODS.contains(fname)) {
            model.diagnostics().error(
                    "E3048",
                    errPos,
                    "Callable dummy field '" + fname + "' cannot have the same name as built-in dummy method '" + fname + "()'."
            );
        }
    }

    CompositeSemanticType knownStaticDummyTypeOf(Expression expr) {
        if (expr == null) {
            return null;
        }
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v) {
            CompositeSemanticType tracked = staticDummyVars.get(v);
            if (tracked != null) {
                return tracked;
            }
        }
        if (expr instanceof CastExpression c) {
            CompositeSemanticType inner = knownStaticDummyTypeOf(c.expression());
            SemanticType castT = unwrapRefOrPtr(model.getExpressionType(c).orElse(ErrorType.INSTANCE));
            if (castT instanceof CompositeSemanticType tc && tc.isDummy()) {
                return (inner != null && inner.isSubtypeOf(tc)) ? inner : tc;
            }
            return inner;
        }
        if (expr instanceof CallExpression c
                && c.callee() instanceof MemberAccessExpression mem
                && model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.DUMMY_CLONE).orElse(false)) {
            return knownStaticDummyTypeOf(mem.object());
        }
        SemanticType t = model.getExpressionType(expr).orElse(ErrorType.INSTANCE);
        SemanticType unwrapped = unwrapRefOrPtr(t);
        if (unwrapped instanceof CompositeSemanticType comp && comp.isDummy()) {
            return comp;
        }
        return null;
    }

    CompositeSemanticType exactStaticDummyTypeOf(Expression expr) {
        if (expr == null) {
            return null;
        }
        if (expr instanceof DummyLiteralExpression || expr instanceof InitializerExpression || expr instanceof BlockExpression) {
            SemanticType t = unwrapRefOrPtr(model.getExpressionType(expr).orElse(ErrorType.INSTANCE));
            if (t instanceof CompositeSemanticType comp && comp.isDummy()) {
                return comp;
            }
            return null;
        }
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v) {
            return exactStaticDummyVars.contains(v) ? staticDummyVars.get(v) : null;
        }
        if (expr instanceof CastExpression c) {
            return exactStaticDummyTypeOf(c.expression());
        }
        if (expr instanceof CallExpression c
                && c.callee() instanceof MemberAccessExpression mem
                && model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.DUMMY_CLONE).orElse(false)) {
            return exactStaticDummyTypeOf(mem.object());
        }
        return null;
    }

    private VariableSymbol trackedVarOf(Expression expr) {
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v
                && varSchemas.containsKey(v)) {
            return v;
        }
        return null;
    }

    private Map<String, SemanticType> extractFreshOrStaticSchema(Expression expr) {
        if (exprSchemas.containsKey(expr)) {
            return exprSchemas.get(expr);
        }
        if (expr instanceof CallExpression c && c.callee() instanceof MemberAccessExpression mem) {
            Optional<MemberKind> mk = model.getResolvedMember(mem).map(ResolvedMember::kind);
            if (mk.map(k -> k == MemberKind.DUMMY_CLONE).orElse(false)) {
                return extractSchemaOf(mem.object());
            }
            if (mk.map(k -> k == MemberKind.DUMMY_DYNAMIC_COPY).orElse(false)) {
                return extractSchemaOf(mem.object());
            }
            if (mk.map(k -> k == MemberKind.DUMMY_TO_DYNAMIC).orElse(false)) {
                // Only static dummies produce a fresh independent copy on toDynamic(); on a dynamic dummy it returns self (alias).
                if (knownStaticDummyTypeOf(mem.object()) != null) {
                    return extractSchemaOf(mem.object());
                }
                return null;
            }
        }
        CompositeSemanticType knownStatic = knownStaticDummyTypeOf(expr);
        if (knownStatic != null) {
            return staticDummySchema(knownStatic);
        }
        return null;
    }

    private Map<String, SemanticType> extractSchemaOf(Expression expr) {
        if (expr == null) {
            return null;
        }
        if (exprSchemas.containsKey(expr)) {
            return exprSchemas.get(expr);
        }
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v) {
            if (varSchemas.containsKey(v)) {
                return varSchemas.get(v);
            }
        }
        if (expr instanceof CastExpression c) {
            return extractSchemaOf(c.expression());
        }
        CompositeSemanticType knownStatic = knownStaticDummyTypeOf(expr);
        if (knownStatic != null) {
            return staticDummySchema(knownStatic);
        }
        return null;
    }

    private static Map<String, SemanticType> staticDummySchema(CompositeSemanticType comp) {
        Map<String, SemanticType> map = new LinkedHashMap<>();
        for (FieldSymbol f : comp.allInstanceFields()) {
            map.put(f.name(), f.type());
        }
        return map;
    }

    private static SemanticType unwrapRefOrPtr(SemanticType type) {
        if (type instanceof PointerSemanticType(SemanticType p)) return p;
        if (type instanceof ManagedRefSemanticType(SemanticType t)) return t;
        return type;
    }

    private static boolean isDynamicAssignCompatible(
            SemanticType fieldType,
            SemanticType valType,
            BigInteger intLit,
            DecodedLiteral.FloatLiteral floatLit
    ) {
        if (fieldType.isError() || valType.isError() || valType == DynamicValueType.INSTANCE) {
            return true;
        }
        if (TypeCompatibility.isAssignable(fieldType, valType, intLit, floatLit, true)) {
            return true;
        }
        if (fieldType instanceof PrimitiveType fp && valType instanceof PrimitiveType vp) {
            if (fp.isInteger() && vp.isInteger()) {
                return true;
            }
            if (fp.isFloating() && (vp.isFloating() || vp.isInteger())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDynamicUnboxCompatible(SemanticType targetType, SemanticType knownType, boolean explicitCast) {
        if (targetType.isError() || knownType.isError()
                || targetType == DynamicValueType.INSTANCE || knownType == DynamicValueType.INSTANCE) {
            return true;
        }
        if (targetType.equals(knownType)) {
            return true;
        }
        if (TypeCompatibility.isAssignable(targetType, knownType, null, null, false)) {
            return true;
        }
        if (targetType instanceof PrimitiveType tp && knownType instanceof PrimitiveType kp) {
            if (tp.isInteger() && kp.isInteger()) {
                return true;
            }
            if (tp.isFloating() && (kp.isFloating() || kp.isInteger())) {
                return true;
            }
            if (explicitCast && tp.isInteger() && (kp.isFloating() || kp.isChar())) {
                return true;
            }
            if (explicitCast && tp.isChar() && kp.isInteger()) {
                return true;
            }
            return false;
        }
        if (explicitCast) {
            return TypeCompatibility.classifyCast(targetType, knownType).isPresent();
        }
        if (targetType instanceof CompositeSemanticType && knownType instanceof CompositeSemanticType) {
            return TypeCompatibility.classifyCast(targetType, knownType).isPresent();
        }
        return false;
    }
}