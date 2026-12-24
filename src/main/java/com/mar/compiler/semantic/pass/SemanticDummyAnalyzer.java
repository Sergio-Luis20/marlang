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
    private final Set<VariableSymbol> staticViewVars = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Expression, Map<String, SemanticType>> exprSchemas = new IdentityHashMap<>();
    private final Map<Expression, SemanticType> knownDynamicExprTypes = new IdentityHashMap<>();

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
        if (!(rawTarget instanceof CompositeSemanticType target)
                || (!target.isDummy() && !target.isStruct() && !target.isUnion())) {
            sa.visitExpression(expr.initializer(), context.withoutCalleeAndExpectedType());
            model.diagnostics().error(
                    "E3048",
                    typeErrPos,
                    "Heap brace initializer 'new { ... }' requires a static 'dummy', 'struct', or 'union' type (got '"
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
        if (sym == null || !(sym.type() instanceof DummySemanticType) || initExpr == null) {
            return;
        }
        Map<String, SemanticType> freshSchema = extractFreshOrStaticSchema(initExpr);
        if (freshSchema != null) {
            varSchemas.put(sym, new LinkedHashMap<>(freshSchema));
            if (isStaticDummyViewExpr(initExpr)) {
                staticViewVars.add(sym);
            } else {
                staticViewVars.remove(sym);
            }
        } else {
            varSchemas.remove(sym);
            staticViewVars.remove(sym);
        }
    }

    void onVariableReassigned(VariableSymbol sym, Expression rhsExpr) {
        if (sym == null) {
            return;
        }
        varSchemas.remove(sym);
        staticViewVars.remove(sym);
        if (sym.type() instanceof DummySemanticType && rhsExpr != null) {
            onVariableInitialized(sym, rhsExpr);
        }
    }

    void onDynamicFieldRead(MemberAccessExpression mem, Expression objExpr, String fieldName) {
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
        // Field does not exist in schema yet: if objExpr is a tracked unsealed dummy variable, record the new field type!
        SemanticType objType = model.getExpressionType(objExpr).orElse(ErrorType.INSTANCE);
        if (objType instanceof DummySemanticType dt && !dt.isSealed()
                && objExpr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v
                && varSchemas.containsKey(v)) {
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

        switch (kind) {
            case DUMMY_GET -> {
                if (constKey.isPresent()) {
                    String k = constKey.get();
                    if (baseObjType instanceof CompositeSemanticType comp && comp.isDummy()) {
                        comp.resolveField(k).ifPresent(f -> knownDynamicExprTypes.put(call, f.type()));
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

                    if (baseObjType instanceof CompositeSemanticType comp && comp.isDummy()) {
                        Optional<FieldSymbol> fieldOpt = comp.resolveField(k);
                        if (fieldOpt.isPresent()) {
                            SemanticType fType = fieldOpt.get().type();
                            if (valType != NullType.INSTANCE && !valType.isError()
                                    && !isDynamicAssignCompatible(fType, valType, intLit, floatLit)) {
                                model.diagnostics().error(
                                        "E3049",
                                        valExpr.pos(),
                                        "Static CastException: field '" + k + "' of static dummy '" + comp.name()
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
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticViewVars.contains(v)) {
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
                VariableSymbol v = trackedVarOf(objExpr);
                if (v != null && !staticViewVars.contains(v) && constKey.isPresent() && argTypes.size() >= 2) {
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
                if (v != null && !staticViewVars.contains(v)) {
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
                if (v != null && !staticViewVars.contains(v)) {
                    varSchemas.get(v).clear();
                } else if (v == null) {
                    invalidateDynamicSchemas();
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
        if (!isDynamicUnboxCompatible(targetType, knownType, explicitCast)) {
            model.diagnostics().error(
                    "E3049",
                    errPos,
                    "Static CastException: dynamic field has known type '" + knownType.displayName()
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
        boolean mayMutateDummy = (paramType instanceof DummySemanticType dt && !dt.isSealed())
                || (paramType == ObjectSemanticType.INSTANCE
                && model.getExpressionType(argExpr).orElse(ErrorType.INSTANCE) instanceof DummySemanticType);
        if (mayMutateDummy) {
            VariableSymbol v = trackedVarOf(argExpr);
            if (v != null) {
                if (!staticViewVars.contains(v)) {
                    varSchemas.remove(v);
                }
            } else {
                // Passing an untracked alias (e.g. 'change(b)' where 'b = a') may mutate any tracked dynamic dummy.
                invalidateDynamicSchemas();
            }
        }
    }

    void invalidateDynamicSchemas() {
        varSchemas.keySet().retainAll(staticViewVars);
    }

    // ==================== Control-Flow Schema Snapshots & Merging ====================

    Map<VariableSymbol, Map<String, SemanticType>> snapshotSchemas() {
        Map<VariableSymbol, Map<String, SemanticType>> snap = new IdentityHashMap<>();
        for (var entry : varSchemas.entrySet()) {
            snap.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
        return snap;
    }

    void restoreSchemas(Map<VariableSymbol, Map<String, SemanticType>> snap) {
        varSchemas.clear();
        for (var entry : snap.entrySet()) {
            varSchemas.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
        }
    }

    void mergeSchemas(
            Map<VariableSymbol, Map<String, SemanticType>> branchA,
            Map<VariableSymbol, Map<String, SemanticType>> branchB
    ) {
        varSchemas.clear();
        for (var entry : branchA.entrySet()) {
            VariableSymbol sym = entry.getKey();
            Map<String, SemanticType> mapB = branchB.get(sym);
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
    }

    void invalidateSchemasForLoop() {
        varSchemas.clear();
    }

    // ==================== Compatibility & Extraction Helpers ====================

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
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.KW_NONSEALED) {
            return extractFreshOrStaticSchema(u.operand());
        }
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.AMPERSAND) {
            SemanticType opType = model.getExpressionType(u.operand()).orElse(ErrorType.INSTANCE);
            if (opType instanceof CompositeSemanticType comp && comp.isDummy()) {
                return staticDummySchema(comp);
            }
        }
        if (expr instanceof CallExpression c
                && c.callee() instanceof MemberAccessExpression mem
                && model.getResolvedMember(mem).map(m -> m.kind() == MemberKind.DUMMY_TO_DYNAMIC).orElse(false)) {
            // Only static dummies produce a fresh independent copy on toDynamic(); on a dynamic dummy it returns self (alias).
            if (isStaticDummyViewExpr(mem.object())) {
                return extractSchemaOf(mem.object());
            }
            return null;
        }
        SemanticType t = model.getExpressionType(expr).orElse(ErrorType.INSTANCE);
        SemanticType unwrapped = unwrapRefOrPtr(t);
        if (unwrapped instanceof CompositeSemanticType comp && comp.isDummy()) {
            return staticDummySchema(comp);
        }
        return null;
    }

    private boolean isStaticDummyViewExpr(Expression expr) {
        if (expr == null) {
            return false;
        }
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.KW_NONSEALED) {
            return isStaticDummyViewExpr(u.operand());
        }
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.AMPERSAND) {
            SemanticType opType = model.getExpressionType(u.operand()).orElse(ErrorType.INSTANCE);
            return opType instanceof CompositeSemanticType comp && comp.isDummy();
        }
        if (expr instanceof IdentifierExpression id
                && model.getSymbol(id).orElse(null) instanceof VariableSymbol v
                && staticViewVars.contains(v)) {
            return true;
        }
        SemanticType t = model.getExpressionType(expr).orElse(ErrorType.INSTANCE);
        SemanticType unwrapped = unwrapRefOrPtr(t);
        return unwrapped instanceof CompositeSemanticType comp && comp.isDummy();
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
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.KW_NONSEALED) {
            return extractSchemaOf(u.operand());
        }
        if (expr instanceof UnaryExpression u && u.operator().type() == TokenType.AMPERSAND) {
            SemanticType opType = model.getExpressionType(u.operand()).orElse(ErrorType.INSTANCE);
            if (opType instanceof CompositeSemanticType comp && comp.isDummy()) {
                return staticDummySchema(comp);
            }
        }
        if (expr instanceof CastExpression c) {
            return extractSchemaOf(c.expression());
        }
        SemanticType t = model.getExpressionType(expr).orElse(ErrorType.INSTANCE);
        SemanticType unwrapped = unwrapRefOrPtr(t);
        if (unwrapped instanceof CompositeSemanticType comp && comp.isDummy()) {
            return staticDummySchema(comp);
        }
        return null;
    }

    private static Map<String, SemanticType> staticDummySchema(CompositeSemanticType comp) {
        Map<String, SemanticType> map = new LinkedHashMap<>();
        for (FieldSymbol f : comp.instanceFields()) {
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