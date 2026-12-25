package com.mar.compiler.semantic.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.GenericTypeTemplate;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.LiteralDecoder;
import com.mar.compiler.semantic.symbol.TypeSymbol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class TypeResolver {

    private final SemanticModel model;
    private final Map<String, SemanticType> typeBindings;

    public TypeResolver(SemanticModel model) {
        this(model, Map.of());
    }

    public TypeResolver(SemanticModel model, Map<String, SemanticType> typeBindings) {
        this.model = model;
        this.typeBindings = (typeBindings == null || typeBindings.isEmpty())
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(typeBindings));
    }

    public TypeResolver withBindings(Map<String, SemanticType> newBindings) {
        if ((newBindings == null || newBindings.isEmpty()) && this.typeBindings.isEmpty()) {
            return this;
        }
        return new TypeResolver(model, newBindings);
    }

    public Map<String, SemanticType> typeBindings() {
        return typeBindings;
    }

    public SemanticType resolve(MarType marType) {
        return resolveInternal(marType, false);
    }

    /**
     * Resolves a type reference in a context where annotation types are allowed (e.g. '@MyAnno').
     */
    public SemanticType resolveAllowingAnnotation(MarType marType) {
        return resolveInternal(marType, true);
    }

    private SemanticType resolveInternal(MarType marType, boolean allowAnnotation) {
        SemanticType resolved = switch (marType) {
            case SimpleType simple -> resolveSimple(simple, allowAnnotation);
            case PointerType ptr -> resolvePointer(ptr);
            case ManagedReferenceType ref -> resolveManagedRef(ref);
            case ArrayType arr -> resolveSlice(arr);
            case FunctionType fn -> resolveFunction(fn);
            case ParameterizedType param -> resolveParameterized(param);
            case WildcardType wc -> {
                model.diagnostics().error(
                        "E1011",
                        wc.pos(),
                        "Wildcard type '?' is only allowed as a type argument inside function or method parameters."
                );
                yield ErrorType.INSTANCE;
            }
            default -> {
                model.diagnostics().error(
                        "E1000",
                        marType.pos(),
                        "Unsupported type node: " + marType.getClass().getSimpleName() + "."
                );
                yield ErrorType.INSTANCE;
            }
        };

        model.recordType(marType, resolved);
        return resolved;
    }

    public Optional<GenericTypeTemplate> resolveGenericTypeTemplate(SimpleType simple) {
        Token token = simple.type();
        if (simple.isQualified()) {
            String aliasName = simple.qualifier().lexeme();
            String typeName = token.lexeme();
            Optional<SemanticModel> targetOpt = model.getImportedModuleAlias(aliasName);
            if (targetOpt.isEmpty()) {
                model.diagnostics().error(
                        "E1004",
                        simple.qualifier().pos(),
                        "Unknown module qualifier '" + aliasName + "'."
                );
                return Optional.empty();
            }
            SemanticModel targetModel = targetOpt.get();
            Optional<GenericTypeTemplate> tplOpt = targetModel.resolveLocalGenericType(typeName);
            if (tplOpt.isEmpty()) {
                return Optional.empty();
            }
            GenericTypeTemplate tpl = tplOpt.get();
            if (!tpl.isVisibleTo(model.moduleId())) {
                model.diagnostics().error(
                        "E2103",
                        token.pos(),
                        "Generic type '" + typeName + "' in module '" + targetModel.moduleId().qualifiedName()
                                + "' is not accessible from '" + model.moduleId().qualifiedName() + "'."
                );
                return Optional.empty();
            }
            return Optional.of(tpl);
        }

        if (token.type() != TokenType.IDENTIFIER) {
            return Optional.empty();
        }
        Optional<GenericTypeTemplate> local = model.resolveLocalGenericType(token.lexeme());
        if (local.isPresent()) {
            return local;
        }
        List<GenericTypeTemplate> imported = model.resolveImportedGenericTypes(token.lexeme());
        if (imported.size() == 1) {
            return Optional.of(imported.getFirst());
        }
        if (imported.size() > 1) {
            model.diagnostics().error(
                    "E1008",
                    token.pos(),
                    "Ambiguous generic type '" + token.lexeme() + "' imported from multiple modules."
            );
            return Optional.empty();
        }
        return model.resolveBuiltinGenericType(token.lexeme());
    }

    private SemanticType resolveParameterized(ParameterizedType param) {
        if (param.isDiamond()) {
            model.diagnostics().error(
                    "E1011",
                    param.pos(),
                    "Diamond type arguments '<>' are only allowed in object construction expressions."
            );
            return ErrorType.INSTANCE;
        }

        if (!(param.baseType() instanceof SimpleType baseSimple)) {
            model.diagnostics().error(
                    "E1010",
                    param.pos(),
                    "Invalid generic base type."
            );
            return ErrorType.INSTANCE;
        }

        Optional<GenericTypeTemplate> tplOpt = resolveGenericTypeTemplate(baseSimple);
        if (tplOpt.isEmpty()
                && !baseSimple.isQualified()
                && "Slice".equals(baseSimple.type().lexeme())
                && !isNonGenericKnownType(baseSimple)) {
            if (param.parameterTypes().size() != 1) {
                model.diagnostics().error(
                        "E1010",
                        param.pos(),
                        "Built-in generic type 'Slice<T>' requires exactly 1 type argument (got "
                                + param.parameterTypes().size() + ")."
                );
                return ErrorType.INSTANCE;
            }
            SemanticType elem = resolve(param.parameterTypes().getFirst());
            if (elem.isError()) {
                return ErrorType.INSTANCE;
            }
            if (elem.isVoid()) {
                model.diagnostics().error(
                        "E1006",
                        param.parameterTypes().getFirst().pos(),
                        "Cannot create 'Slice<void>'; use 'Slice<byte>' or 'void*'."
                );
                return ErrorType.INSTANCE;
            }
            return new SliceViewSemanticType(elem);
        }
        if (tplOpt.isEmpty()) {
            // Avoid duplicate error if resolveGenericTypeTemplate already diagnosed ambiguity/visibility/qualifier.
            boolean alreadyReported = model.diagnostics().errors().stream()
                    .anyMatch(d -> d.pos().equals(baseSimple.type().pos()) || d.pos().equals(baseSimple.pos()));
            if (!alreadyReported) {
                if (isNonGenericKnownType(baseSimple)) {
                    model.diagnostics().error(
                            "E1010",
                            param.pos(),
                            "Type '" + baseSimple.type().lexeme() + "' is not generic and cannot take type arguments."
                    );
                } else {
                    model.diagnostics().error(
                            "E1004",
                            baseSimple.type().pos(),
                            "Unknown generic type '" + baseSimple.type().lexeme() + "'."
                    );
                }
            }
            return ErrorType.INSTANCE;
        }

        List<SemanticType> resolvedArgs = new ArrayList<>(param.parameterTypes().size());
        for (MarType argAst : param.parameterTypes()) {
            resolvedArgs.add(resolve(argAst));
        }

        return model.genericInstantiator().instantiateType(tplOpt.get(), resolvedArgs, param.pos());
    }

    private boolean isNonGenericKnownType(SimpleType simple) {
        Token token = simple.type();
        if (token.type().isTypeKeyword()) {
            return true;
        }
        if (simple.isQualified()) {
            Optional<SemanticModel> target = model.getImportedModuleAlias(simple.qualifier().lexeme());
            return target.isPresent() && target.get().moduleScope().resolveLocalType(token.lexeme()).isPresent();
        }
        return typeBindings.containsKey(token.lexeme())
                || model.moduleScope().resolveType(token.lexeme()).isPresent()
                || !model.resolveImportedTypes(token.lexeme()).isEmpty();
    }

    private SemanticType resolveSimple(SimpleType simple, boolean allowAnnotation) {
        Token token = simple.type();
        TokenType tokenType = token.type();

        if (!simple.isQualified() && tokenType == TokenType.IDENTIFIER && typeBindings.containsKey(token.lexeme())) {
            return typeBindings.get(token.lexeme());
        }

        if (tokenType == TokenType.KW_STRING) {
            return StringSemanticType.INSTANCE;
        }
        if (tokenType == TokenType.KW_OBJECT) {
            return ObjectSemanticType.INSTANCE;
        }
        if (tokenType == TokenType.KW_VAR) {
            model.diagnostics().error(
                    "E1002",
                    token.pos(),
                    "'var' can only be used in variable declarations with an initializer."
            );
            return ErrorType.INSTANCE;
        }
        if (tokenType == TokenType.KW_DUMMY) {
            return DummySemanticType.INSTANCE;
        }
        if (tokenType == TokenType.KW_TYPE) {
            model.diagnostics().error(
                    "E1003",
                    token.pos(),
                    "Type '" + token.lexeme() + "' is not supported yet."
            );
            return ErrorType.INSTANCE;
        }

        if (simple.isQualified()) {
            String aliasName = simple.qualifier().lexeme();
            String typeName = simple.type().lexeme();
            Optional<SemanticModel> targetOpt = model.getImportedModuleAlias(aliasName);
            if (targetOpt.isEmpty()) {
                model.diagnostics().error(
                        "E1004",
                        simple.qualifier().pos(),
                        "Unknown module qualifier '" + aliasName + "'."
                );
                return ErrorType.INSTANCE;
            }
            SemanticModel targetModel = targetOpt.get();
            Optional<TypeSymbol> typeOpt = targetModel.moduleScope().resolveLocalType(typeName);
            if (typeOpt.isEmpty()) {
                Optional<GenericTypeTemplate> genOpt = targetModel.resolveLocalGenericType(typeName);
                if (genOpt.isPresent()) {
                    model.diagnostics().error(
                            "E1010",
                            simple.type().pos(),
                            "Generic type '" + typeName + "' requires " + genOpt.get().arity() + " type argument(s)."
                    );
                    return ErrorType.INSTANCE;
                }
                model.diagnostics().error(
                        "E1004",
                        simple.type().pos(),
                        "Module '" + targetModel.moduleId().qualifiedName()
                                + "' has no type named '" + typeName + "'."
                );
                return ErrorType.INSTANCE;
            }
            TypeSymbol typeSym = typeOpt.get();
            if (!ImportBinder.isVisibleTo(typeSym, targetModel.moduleId(), model.moduleId())) {
                model.diagnostics().error(
                        "E2103",
                        simple.type().pos(),
                        "Type '" + typeName + "' in module '" + targetModel.moduleId().qualifiedName()
                                + "' is not accessible from '" + model.moduleId().qualifiedName() + "'."
                );
                return ErrorType.INSTANCE;
            }
            model.registerExternalSymbol(typeSym, targetModel.moduleId());
            model.importTypeMetadata(typeSym.type(), targetModel);
            return validateAnnotationUsage(typeSym.type(), simple.type().pos(), allowAnnotation);
        }

        Optional<PrimitiveType> primitive = PrimitiveType.fromTokenType(tokenType);
        if (primitive.isPresent()) {
            return primitive.get();
        }

        if (tokenType == TokenType.IDENTIFIER) {
            Optional<TypeSymbol> localType = model.moduleScope().resolveType(token.lexeme());
            if (localType.isPresent()) {
                return validateAnnotationUsage(localType.get().type(), token.pos(), allowAnnotation);
            }
            Optional<GenericTypeTemplate> localGeneric = model.resolveLocalGenericType(token.lexeme());
            if (localGeneric.isPresent()) {
                model.diagnostics().error(
                        "E1010",
                        token.pos(),
                        "Generic type '" + token.lexeme() + "' requires " + localGeneric.get().arity() + " type argument(s)."
                );
                return ErrorType.INSTANCE;
            }
            List<TypeSymbol> importedTypes = model.resolveImportedTypes(token.lexeme());
            if (importedTypes.size() == 1) {
                return validateAnnotationUsage(importedTypes.getFirst().type(), token.pos(), allowAnnotation);
            }
            if (importedTypes.size() > 1) {
                model.diagnostics().error(
                        "E1008",
                        token.pos(),
                        "Ambiguous type '" + token.lexeme() + "' imported from multiple modules."
                );
                return ErrorType.INSTANCE;
            }
            Optional<GenericTypeTemplate> builtinGen = model.resolveBuiltinGenericType(token.lexeme());
            if (builtinGen.isPresent()) {
                model.diagnostics().error(
                        "E1010",
                        token.pos(),
                        "Generic type '" + token.lexeme() + "' requires " + builtinGen.get().arity() + " type argument(s)."
                );
                return ErrorType.INSTANCE;
            }
            List<GenericTypeTemplate> importedGen = model.resolveImportedGenericTypes(token.lexeme());
            if (!importedGen.isEmpty()) {
                model.diagnostics().error(
                        "E1010",
                        token.pos(),
                        "Generic type '" + token.lexeme() + "' requires " + importedGen.getFirst().arity() + " type argument(s)."
                );
                return ErrorType.INSTANCE;
            }
        }

        model.diagnostics().error(
                "E1004",
                token.pos(),
                "Unknown type '" + token.lexeme() + "'."
        );
        return ErrorType.INSTANCE;
    }

    private SemanticType validateAnnotationUsage(CompositeSemanticType type, Position pos, boolean allowAnnotation) {
        if (type.isAnnotation() && !allowAnnotation) {
            model.diagnostics().error(
                    "E1009",
                    pos,
                    "Annotation type '" + type.name() + "' cannot be used as a value or reference type."
            );
            return ErrorType.INSTANCE;
        }
        return type;
    }

    private SemanticType resolvePointer(PointerType ptr) {
        SemanticType pointee = resolve(ptr.baseType());
        if (pointee.isError()) {
            return ErrorType.INSTANCE;
        }
        return new PointerSemanticType(pointee);
    }

    private SemanticType resolveManagedRef(ManagedReferenceType ref) {
        SemanticType target = resolve(ref.baseType());
        if (target.isError()) {
            return ErrorType.INSTANCE;
        }
        if (target.isVoid()) {
            model.diagnostics().error(
                    "E1005",
                    ref.pos(),
                    "Cannot create a managed ARC reference to 'void'."
            );
            return ErrorType.INSTANCE;
        }
        if ((target instanceof CompositeSemanticType comp && comp.isReferenceType())
                || target == ObjectSemanticType.INSTANCE
                || target instanceof DummySemanticType) {
            model.diagnostics().error(
                    "E1005",
                    ref.pos(),
                    "Type '" + target.displayName() + "' is already an implicit managed reference; remove '^' (use '"
                            + target.displayName() + "*' for a raw pointer to the reference slot)."
            );
            return ErrorType.INSTANCE;
        }
        return new ManagedRefSemanticType(target);
    }

    private SemanticType resolveSlice(ArrayType arr) {
        SemanticType element = resolve(arr.baseType());
        if (element.isError()) {
            return ErrorType.INSTANCE;
        }
        if (element.isVoid()) {
            model.diagnostics().error(
                    "E1006",
                    arr.pos(),
                    "Cannot create an array or slice of 'void'; use 'byte[]' or 'void*'."
            );
            return ErrorType.INSTANCE;
        }
        if (arr.isFixedSize()) {
            DiagnosticBag tmpBag = new DiagnosticBag();
            LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(arr.sizeToken(), tmpBag);
            if (tmpBag.hasErrors() || !(dec.decoded() instanceof DecodedLiteral.IntLiteral intLit)) {
                model.diagnostics().error(
                        "E1006",
                        arr.sizeToken().pos(),
                        "Fixed-size array length must be a valid non-negative integer constant."
                );
                return ErrorType.INSTANCE;
            }
            java.math.BigInteger lenVal = intLit.value();
            if (lenVal.signum() < 0 || lenVal.compareTo(java.math.BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                model.diagnostics().error(
                        "E1006",
                        arr.sizeToken().pos(),
                        "Fixed-size array length " + lenVal + " is out of supported range [0, " + Integer.MAX_VALUE + "]."
                );
                return ErrorType.INSTANCE;
            }
            return new FixedArraySemanticType(element, lenVal.longValue());
        }
        return new SliceSemanticType(element);
    }

    private SemanticType resolveFunction(FunctionType fn) {
        SemanticType returnType = resolve(fn.returnType());
        List<SemanticType> params = new ArrayList<>(fn.parameterTypes().size());
        boolean hasError = returnType.isError();

        for (MarType paramAst : fn.parameterTypes()) {
            SemanticType paramType = resolve(paramAst);
            if (paramType.isVoid()) {
                model.diagnostics().error(
                        "E1007",
                        paramAst.pos(),
                        "Function parameter cannot have type 'void'."
                );
                paramType = ErrorType.INSTANCE;
            }
            if (paramType.isError()) {
                hasError = true;
            }
            params.add(paramType);
        }

        return hasError ? ErrorType.INSTANCE : new FunctionSemanticType(returnType, params, false);
    }
}