package com.mar.compiler.semantic.pass;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;

/**
 * Validates built-in and user-defined annotations, targets, arguments, and compile-time constant checks.
 */
final class SemanticAnnotationValidator {

    private final SemanticAnalyzer sa;
    private final SemanticModel model;
    private final TypeResolver typeResolver;

    SemanticAnnotationValidator(SemanticAnalyzer sa) {
        this.sa = sa;
        this.model = sa.model;
        this.typeResolver = sa.typeResolver;
    }

    enum AnnotationTarget {
        TYPE,
        ANNOTATION_TYPE,
        ENUM_VARIANT,
        FIELD,
        PROPERTY,
        PROPERTY_ACCESSOR,
        METHOD,
        CONSTRUCTOR,
        PARAMETER,
        FUNCTION,
        GLOBAL_VARIABLE,
        LOCAL_VARIABLE
    }

    void validateAnnotations(List<AnnotationUse> annotations, AnnotationTarget target, AnalysisContext context) {
        if (annotations.isEmpty()) {
            return;
        }
        for (AnnotationUse use : annotations) {
            validateSingleAnnotation(use, target, context);
        }
    }

    private void validateSingleAnnotation(AnnotationUse use, AnnotationTarget target, AnalysisContext context) {
        CompositeSemanticType resolvedAnno = resolveAnnotationType(use);
        if (resolvedAnno != null) {
            model.recordResolvedAnnotation(use, resolvedAnno);
            if (resolvedAnno.isBuiltin() && use.nameSegments().size() == 1
                    && validateIntrinsicAnnotationIfRecognized(use, target, context)) {
                return;
            }
            Set<String> allowedTargets = resolvedAnno.annotationTargets();
            if (!allowedTargets.isEmpty() && !allowedTargets.contains(target.name())) {
                model.diagnostics().error(
                        "E2052",
                        use.pos(),
                        "'@" + resolvedAnno.name() + "' cannot be applied to "
                                + target.name().toLowerCase(Locale.ROOT).replace('_', ' ') + "."
                );
            }
            validateUserAnnotationArguments(use, resolvedAnno, context);
            return;
        }

        // Intrínsecas embutidas do compilador (quando não sombreadas por uma 'annotation' declarada pelo usuário).
        if (use.nameSegments().size() == 1 && validateIntrinsicAnnotationIfRecognized(use, target, context)) {
            return;
        }

        // Se resolveAnnotationType já não reportou erro específico (ex.: ambiguidade/visibilidade/não-annotation), reporta desconhecida.
        if (!didReportAnnotationResolutionError(use)) {
            model.diagnostics().error(
                    "E2053",
                    use.pos(),
                    "Unknown annotation '@" + use.qualifiedName() + "'."
            );
        }
    }

    private boolean validateIntrinsicAnnotationIfRecognized(
            AnnotationUse use,
            AnnotationTarget target,
            AnalysisContext context
    ) {
        String name = use.simpleName();
        switch (name) {
            case "Override" -> {
                if (target != AnnotationTarget.METHOD
                        && target != AnnotationTarget.PROPERTY
                        && target != AnnotationTarget.PROPERTY_ACCESSOR) {
                    model.diagnostics().error(
                            "E2052",
                            use.pos(),
                            "'@Override' can only be applied to instance methods or properties inside types."
                    );
                }
                if (!use.arguments().isEmpty()) {
                    model.diagnostics().error("E2056", use.pos(), "'@Override' does not accept any arguments.");
                }
                return true;
            }
            case "Expose" -> {
                if (target != AnnotationTarget.FIELD
                        && target != AnnotationTarget.PROPERTY
                        && target != AnnotationTarget.METHOD) {
                    model.diagnostics().error(
                            "E2066",
                            use.pos(),
                            "'@Expose' can only be applied to instance fields, properties, or methods inside types."
                    );
                }
                if (!use.arguments().isEmpty()) {
                    model.diagnostics().error("E2056", use.pos(), "'@Expose' does not accept any arguments.");
                }
                return true;
            }
            case "Deprecated" -> {
                validateIntrinsicStringAnnotation(use, Set.of("message", "since"), true, context);
                return true;
            }
            case "UnsafeCall" -> {
                if (target != AnnotationTarget.METHOD && target != AnnotationTarget.FUNCTION) {
                    model.diagnostics().error(
                            "E2067",
                            use.pos(),
                            "'@UnsafeCall' can only be applied to functions or methods."
                    );
                }
                if (!use.arguments().isEmpty()) {
                    model.diagnostics().error("E2056", use.pos(), "'@UnsafeCall' does not accept any arguments.");
                }
                return true;
            }
            case "SuppressWarnings" -> {
                validateIntrinsicStringAnnotation(use, Set.of("value"), false, context);
                return true;
            }
            case "Inline" -> {
                if (target != AnnotationTarget.FUNCTION
                        && target != AnnotationTarget.METHOD
                        && target != AnnotationTarget.CONSTRUCTOR
                        && target != AnnotationTarget.PROPERTY_ACCESSOR) {
                    model.diagnostics().error(
                            "E2052",
                            use.pos(),
                            "'@Inline' can only be applied to functions, methods, constructors, or property accessors."
                    );
                }
                List<AnnotationUse.AnnotationArgument> args = use.arguments();
                if (args.size() > 1) {
                    model.diagnostics().error("E2056", use.pos(), "'@Inline' accepts at most one argument of type 'InlineMode'.");
                    return true;
                }
                if (args.size() == 1) {
                    AnnotationUse.AnnotationArgument arg = args.getFirst();
                    if (arg.isNamed() && !"value".equals(arg.name().lexeme())) {
                        model.diagnostics().error("E2056", arg.name().pos(), "Unknown argument '" + arg.name().lexeme() + "' on '@Inline'.");
                        return true;
                    }
                    SemanticType valType = sa.visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                    boolean ok = !valType.isError()
                            && valType instanceof CompositeSemanticType comp
                            && comp.isEnum()
                            && "InlineMode".equals(comp.name());
                    if (!valType.isError() && !ok) {
                        model.diagnostics().error("E2056", arg.value().pos(), "Argument to '@Inline' must be of type 'InlineMode'.");
                    }
                }
                return true;
            }
            case "Pack" -> {
                if (target != AnnotationTarget.TYPE) {
                    model.diagnostics().error(
                            "E2052",
                            use.pos(),
                            "'@Pack' can only be applied to 'struct', 'union', 'class', or 'dummy' declarations."
                    );
                }
                if (!use.arguments().isEmpty()) {
                    model.diagnostics().error("E2056", use.pos(), "'@Pack' does not accept any arguments.");
                }
                return true;
            }
            case "FullArgs" -> {
                if (target != AnnotationTarget.FUNCTION) {
                    model.diagnostics().error(
                            "E2052",
                            use.pos(),
                            "'@FullArgs' can only be applied to the entry-point function 'main(string[] args)'."
                    );
                }
                if (!use.arguments().isEmpty()) {
                    model.diagnostics().error("E2056", use.pos(), "'@FullArgs' does not accept any arguments.");
                }
                return true;
            }
            case "Intrinsic" -> {
                if (target != AnnotationTarget.FUNCTION) {
                    model.diagnostics().error(
                            "E2074",
                            use.pos(),
                            "'@Intrinsic' can only be applied to top-level functions."
                    );
                    return true;
                }
                validateIntrinsicStringAnnotation(use, Set.of("value"), false, context);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    private boolean didReportAnnotationResolutionError(AnnotationUse use) {
        for (var diag : model.diagnostics().errors()) {
            if (diag.pos().equals(use.pos())
                    && (diag.code().equals("E2053") || diag.code().equals("E2103") || diag.code().equals("E1008"))) {
                return true;
            }
        }
        return false;
    }

    private CompositeSemanticType resolveAnnotationType(AnnotationUse use) {
        List<Token> segs = use.nameSegments();
        if (segs.size() == 1) {
            String name = segs.getFirst().lexeme();
            Optional<TypeSymbol> local = model.moduleScope().resolveType(name);
            if (local.isPresent()) {
                return requireAnnotationKind(local.get().type(), use);
            }
            List<TypeSymbol> imported = model.resolveImportedTypes(name);
            if (imported.size() == 1) {
                return requireAnnotationKind(imported.getFirst().type(), use);
            }
            if (imported.size() > 1) {
                model.diagnostics().error(
                        "E1008",
                        use.pos(),
                        "Ambiguous annotation '" + name + "' imported from multiple modules."
                );
                return null;
            }
            return null;
        }

        if (segs.size() == 2) {
            String alias = segs.get(0).lexeme();
            String typeName = segs.get(1).lexeme();
            Optional<SemanticModel> targetOpt = model.getImportedModuleAlias(alias);
            if (targetOpt.isEmpty()) {
                return null;
            }
            SemanticModel targetModel = targetOpt.get();
            Optional<TypeSymbol> typeOpt = targetModel.moduleScope().resolveLocalType(typeName);
            if (typeOpt.isEmpty()) {
                return null;
            }
            TypeSymbol typeSym = typeOpt.get();
            if (!ImportBinder.isVisibleTo(typeSym, targetModel.moduleId(), model.moduleId())) {
                model.diagnostics().error(
                        "E2103",
                        use.pos(),
                        "Annotation '" + typeName + "' in module '" + targetModel.moduleId().qualifiedName()
                                + "' is not accessible from '" + model.moduleId().qualifiedName() + "'."
                );
                return null;
            }
            model.registerExternalSymbol(typeSym, targetModel.moduleId());
            model.importTypeMetadata(typeSym.type(), targetModel);
            return requireAnnotationKind(typeSym.type(), use);
        }

        model.diagnostics().error("E2053", use.pos(), "Invalid qualified annotation name '@" + use.qualifiedName() + "'.");
        return null;
    }

    private CompositeSemanticType requireAnnotationKind(CompositeSemanticType type, AnnotationUse use) {
        if (!type.isAnnotation()) {
            model.diagnostics().error(
                    "E2053",
                    use.pos(),
                    "Type '" + type.name() + "' is not an annotation."
            );
            return null;
        }
        return type;
    }

    private void validateIntrinsicStringAnnotation(
            AnnotationUse use,
            Set<String> allowedNames,
            boolean allowEmpty,
            AnalysisContext context
    ) {
        List<AnnotationUse.AnnotationArgument> args = use.arguments();
        if (args.isEmpty()) {
            if (!allowEmpty) {
                model.diagnostics().error("E2056", use.pos(), "'@" + use.simpleName() + "' requires an argument.");
            }
            return;
        }
        Set<String> seen = new HashSet<>();
        for (AnnotationUse.AnnotationArgument arg : args) {
            SemanticType valType = sa.visitExpression(arg.value(), context.withExpectedType(StringSemanticType.INSTANCE));
            if (arg.isNamed()) {
                String argName = arg.name().lexeme();
                if (!allowedNames.contains(argName)) {
                    model.diagnostics().error("E2056", arg.name().pos(), "Unknown argument '" + argName + "' on '@" + use.simpleName() + "'.");
                } else if (!seen.add(argName)) {
                    model.diagnostics().error("E2056", arg.name().pos(), "Duplicate argument '" + argName + "' on '@" + use.simpleName() + "'.");
                }
            }
            if (!isCompileTimeConstant(arg.value())) {
                model.diagnostics().error("E2057", arg.value().pos(), "Annotation argument must be a compile-time constant.");
            } else if (!valType.isError() && valType != StringSemanticType.INSTANCE) {
                model.diagnostics().error("E2056", arg.value().pos(), "Argument to '@" + use.simpleName() + "' must be a 'string'.");
            }
        }
    }

    private void validateUserAnnotationArguments(
            AnnotationUse use,
            CompositeSemanticType annoType,
            AnalysisContext context
    ) {
        List<AnnotationUse.AnnotationArgument> args = use.arguments();
        List<FieldSymbol> fields = annoType.instanceFields();
        Set<String> suppliedFields = new HashSet<>();

        if (args.size() == 1 && !args.getFirst().isNamed()) {
            AnnotationUse.AnnotationArgument arg = args.getFirst();
            FieldSymbol targetField = annoType.resolveField("value").orElse(null);
            if (targetField == null && fields.size() == 1) {
                targetField = fields.getFirst();
            }
            if (targetField == null) {
                sa.visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                model.diagnostics().error(
                        "E2056",
                        arg.value().pos(),
                        "Annotation '@" + annoType.name()
                                + "' does not support positional argument; declare a single field or a 'value' field, or use named arguments."
                );
                return;
            }
            suppliedFields.add(targetField.name());
            validateAnnotationArgumentValue(annoType, targetField, arg.value(), context);
        } else {
            for (AnnotationUse.AnnotationArgument arg : args) {
                if (!arg.isNamed()) {
                    sa.visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error("E2056", arg.value().pos(), "Expected named annotation argument 'name = value'.");
                    continue;
                }
                String argName = arg.name().lexeme();
                if (!suppliedFields.add(argName)) {
                    model.diagnostics().error(
                            "E2056",
                            arg.name().pos(),
                            "Duplicate argument '" + argName + "' in annotation '@" + annoType.name() + "'."
                    );
                }
                Optional<FieldSymbol> fieldOpt = annoType.resolveField(argName);
                if (fieldOpt.isEmpty()) {
                    sa.visitExpression(arg.value(), context.withoutCalleeAndExpectedType());
                    model.diagnostics().error(
                            "E2056",
                            arg.name().pos(),
                            "Annotation '@" + annoType.name() + "' has no field named '" + argName + "'."
                    );
                    continue;
                }
                validateAnnotationArgumentValue(annoType, fieldOpt.get(), arg.value(), context);
            }
        }

        for (FieldSymbol field : fields) {
            if (!suppliedFields.contains(field.name()) && !model.hasFieldDefault(field)) {
                model.diagnostics().error(
                        "E2056",
                        use.pos(),
                        "Missing required argument '" + field.name() + "' in annotation '@" + annoType.name() + "'."
                );
            }
        }
    }

    private void validateAnnotationArgumentValue(
            CompositeSemanticType annoType,
            FieldSymbol field,
            Expression valueExpr,
            AnalysisContext context
    ) {
        SemanticType expectedType = field.type();
        boolean singleElemShorthand = expectedType instanceof SliceSemanticType
                && !(valueExpr instanceof InitializerExpression);
        SemanticType checkTarget = singleElemShorthand
                ? ((SliceSemanticType) expectedType).elementType()
                : expectedType;
        SemanticType valType = sa.visitExpression(valueExpr, context.withExpectedType(checkTarget));
        if (!isCompileTimeConstant(valueExpr)) {
            model.diagnostics().error(
                    "E2057",
                    valueExpr.pos(),
                    "Argument for annotation field '" + annoType.name() + "." + field.name()
                            + "' must be a compile-time constant."
            );
            return;
        }
        boolean compatible = TypeCompatibility.isAssignable(
                expectedType, valType, sa.extractIntLiteralRange(valueExpr), sa.extractFloatLiteral(valueExpr), false
        );
        if (!compatible && singleElemShorthand) {
            compatible = TypeCompatibility.isAssignable(
                    checkTarget, valType, sa.extractIntLiteralRange(valueExpr), sa.extractFloatLiteral(valueExpr), false
            );
        }
        if (!compatible) {
            model.diagnostics().error(
                    "E2056",
                    valueExpr.pos(),
                    "Incompatible value of type '" + valType.displayName() + "' for annotation field '"
                            + annoType.name() + "." + field.name() + "' of type '" + field.type().displayName() + "'."
            );
        }
    }

    boolean isCompileTimeConstant(Expression expr) {
        return switch (expr) {
            case LiteralExpression lit -> !(model.getDecodedLiteral(lit).orElse(null) instanceof DecodedLiteral.NullLiteral);
            case UnaryExpression u -> {
                TokenType op = u.operator().type();
                yield (op == TokenType.PLUS || op == TokenType.DASH || op == TokenType.BANG || op == TokenType.BIT_NOT)
                        && isCompileTimeConstant(u.operand());
            }
            case BinaryExpression bin -> model.getFoldedString(bin).isPresent()
                    || (isCompileTimeConstant(bin.left()) && isCompileTimeConstant(bin.right()));
            case IdentifierExpression id -> model.getSymbol(id)
                    .map(sym -> switch (sym) {
                        case VariableSymbol v -> v.isConst();
                        case FieldSymbol f -> f.isConst() && f.isStatic();
                        default -> false;
                    })
                    .orElse(false);
            case MemberAccessExpression mem -> model.getPrimitiveStaticMember(mem)
                    .map(psm -> !psm.isMethod())
                    .orElseGet(() -> model.getResolvedMember(mem)
                            .map(m -> m.readOnly() && (m.kind() == MemberKind.STATIC_FIELD
                                    || m.kind() == MemberKind.MODULE_VARIABLE
                                    || m.kind() == MemberKind.ENUM_VARIANT))
                            .orElse(false));
            case InitializerExpression init -> {
                if (init.designated()) {
                    yield false;
                }
                for (InitializerExpression.FieldInit fi : init.fields()) {
                    if (!isCompileTimeConstant(fi.value())) {
                        yield false;
                    }
                }
                yield true;
            }
            default -> false;
        };
    }
}