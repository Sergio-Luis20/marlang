package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.semantic.type.CompositeSemanticType;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Uninstantiated declaration of a generic struct, union, class, or interface.
 */
public final class GenericTypeTemplate {

    private final String name;
    private final CompositeSemanticType.Kind kind;
    private final Set<TokenType> modifiers;
    private final Position declarationPos;
    private final List<TypeParameter> typeParameters;
    private final Statement declarationAst;
    private final ModuleId ownerModule;
    private final SemanticModel declaringModel;
    private boolean builtin;
    private volatile boolean hasKnownSubclasses;

    public GenericTypeTemplate(
            String name,
            CompositeSemanticType.Kind kind,
            Set<TokenType> modifiers,
            Position declarationPos,
            List<TypeParameter> typeParameters,
            Statement declarationAst,
            ModuleId ownerModule,
            SemanticModel declaringModel
    ) {
        this(name, kind, modifiers, declarationPos, typeParameters, declarationAst,
                ownerModule, Objects.requireNonNull(declaringModel, "declaringModel cannot be null"), false);
    }

    private GenericTypeTemplate(
            String name,
            CompositeSemanticType.Kind kind,
            Set<TokenType> modifiers,
            Position declarationPos,
            List<TypeParameter> typeParameters,
            Statement declarationAst,
            ModuleId ownerModule,
            SemanticModel declaringModel,
            boolean builtin
    ) {
        this.name = Objects.requireNonNull(name, "name cannot be null");
        this.kind = Objects.requireNonNull(kind, "kind cannot be null");
        this.modifiers = Set.copyOf(modifiers);
        this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
        this.typeParameters = List.copyOf(typeParameters);
        this.declarationAst = Objects.requireNonNull(declarationAst, "declarationAst cannot be null");
        this.ownerModule = Objects.requireNonNull(ownerModule, "ownerModule cannot be null");
        this.declaringModel = declaringModel;
        this.builtin = builtin;
    }

    public static GenericTypeTemplate builtin(
            String name,
            CompositeSemanticType.Kind kind,
            Set<TokenType> modifiers,
            Position declarationPos,
            List<TypeParameter> typeParameters,
            Statement declarationAst
    ) {
        return new GenericTypeTemplate(
                name, kind, modifiers, declarationPos, typeParameters, declarationAst,
                ModuleId.ANONYMOUS, null, true
        );
    }

    public void markBuiltin() {
        this.builtin = true;
    }

    public GenericTypeTemplate asBuiltin() {
        this.builtin = true;
        return this;
    }

    public String name() { return name; }
    public CompositeSemanticType.Kind kind() { return kind; }
    public Set<TokenType> modifiers() { return modifiers; }
    public Position declarationPos() { return declarationPos; }
    public List<TypeParameter> typeParameters() { return typeParameters; }
    public int arity() { return typeParameters.size(); }
    public Statement declarationAst() { return declarationAst; }
    public ModuleId ownerModule() { return ownerModule; }
    public SemanticModel declaringModel() { return declaringModel; }
    public boolean isBuiltin() { return builtin; }
    public boolean hasKnownSubclasses() { return hasKnownSubclasses; }
    public void markHasKnownSubclasses() { this.hasKnownSubclasses = true; }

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
        return kind.name().toLowerCase() + " " + name + "<" + arity() + ">";
    }
}