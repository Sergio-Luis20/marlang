package com.mar.compiler.semantic.type;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.symbol.TypeSymbol;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

public final class TypeResolver {

    private final SemanticModel model;

    public TypeResolver(SemanticModel model) {
        this.model = model;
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
            case ParameterizedType param -> {
                model.diagnostics().error(
                        "E1001",
                        param.pos(),
                        "Generic types are not supported yet."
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

    private SemanticType resolveSimple(SimpleType simple, boolean allowAnnotation) {
        Token token = simple.type();
        TokenType tokenType = token.type();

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
        if (tokenType == TokenType.KW_DUMMY || tokenType == TokenType.KW_TYPE) {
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
                || target == ObjectSemanticType.INSTANCE) {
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
                    "Cannot create a slice of 'void'; use 'byte[]' or 'void*'."
            );
            return ErrorType.INSTANCE;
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