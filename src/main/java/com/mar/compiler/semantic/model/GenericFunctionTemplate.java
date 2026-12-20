package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Uninstantiated declaration of a generic free function or generic method
 * (including functions/methods with wildcard parameters desugared into synthetic type parameters).
 */
public final class GenericFunctionTemplate {

    private final String name;
    private final Set<TokenType> modifiers;
    private final Position declarationPos;
    private final List<TypeParameter> typeParameters;
    private final int explicitTypeParamCount;
    private final FunctionDeclarationStatement declarationAst;
    private final CompositeSemanticType ownerType;
    private final boolean isStatic;
    private final ModuleId ownerModule;
    private final SemanticModel declaringModel;
    private final Map<String, SemanticType> enclosingTypeBindings;

    public GenericFunctionTemplate(
            String name,
            Set<TokenType> modifiers,
            Position declarationPos,
            List<TypeParameter> typeParameters,
            int explicitTypeParamCount,
            FunctionDeclarationStatement declarationAst,
            CompositeSemanticType ownerType,
            boolean isStatic,
            ModuleId ownerModule,
            SemanticModel declaringModel,
            Map<String, SemanticType> enclosingTypeBindings
    ) {
        this.name = Objects.requireNonNull(name, "name cannot be null");
        this.modifiers = Set.copyOf(modifiers);
        this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
        this.typeParameters = List.copyOf(typeParameters);
        this.explicitTypeParamCount = explicitTypeParamCount;
        this.declarationAst = Objects.requireNonNull(declarationAst, "declarationAst cannot be null");
        this.ownerType = ownerType;
        this.isStatic = isStatic;
        this.ownerModule = Objects.requireNonNull(ownerModule, "ownerModule cannot be null");
        this.declaringModel = Objects.requireNonNull(declaringModel, "declaringModel cannot be null");
        this.enclosingTypeBindings = enclosingTypeBindings == null || enclosingTypeBindings.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(enclosingTypeBindings));
    }

    public String name() { return name; }
    public Set<TokenType> modifiers() { return modifiers; }
    public Position declarationPos() { return declarationPos; }
    public List<TypeParameter> typeParameters() { return typeParameters; }
    public int totalTypeParamCount() { return typeParameters.size(); }
    public int explicitTypeParamCount() { return explicitTypeParamCount; }
    public FunctionDeclarationStatement declarationAst() { return declarationAst; }
    public CompositeSemanticType ownerType() { return ownerType; }
    public boolean isMemberMethod() { return ownerType != null; }
    public boolean isStatic() { return isStatic; }
    public ModuleId ownerModule() { return ownerModule; }
    public SemanticModel declaringModel() { return declaringModel; }
    public Map<String, SemanticType> enclosingTypeBindings() { return enclosingTypeBindings; }

    public boolean isVisibleTo(ModuleId consumerModule) {
        if (modifiers.contains(TokenType.KW_PRIVATE)) {
            return ownerModule.equals(consumerModule);
        }
        if (modifiers.contains(TokenType.KW_INTERNAL)) {
            return ownerModule.isInternalVisibleTo(consumerModule);
        }
        return true;
    }

    @Override
    public String toString() {
        return (ownerType != null ? ownerType.displayName() + "." : "") + name + "<" + totalTypeParamCount() + ">";
    }
}