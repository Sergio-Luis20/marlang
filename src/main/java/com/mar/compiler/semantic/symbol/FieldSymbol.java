package com.mar.compiler.semantic.symbol;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

public final class FieldSymbol implements Symbol {

    private final String name;
    private final SemanticType type;
    private final Set<TokenType> modifiers;
    private final Position declarationPos;
    private final CompositeSemanticType owner;
    private final boolean isStatic;
    private int fieldIndex = -1;
    private long byteOffset = -1;
    private CompositeSemanticType exactConcreteType;

    public FieldSymbol(
            String name,
            SemanticType type,
            Set<TokenType> modifiers,
            Position declarationPos,
            CompositeSemanticType owner,
            boolean isStatic
    ) {
        this.name = Objects.requireNonNull(name, "name cannot be null");
        this.type = Objects.requireNonNull(type, "type cannot be null");
        this.modifiers = Collections.unmodifiableSet(
                modifiers.isEmpty() ? EnumSet.noneOf(TokenType.class) : EnumSet.copyOf(modifiers)
        );
        this.declarationPos = Objects.requireNonNull(declarationPos, "declarationPos cannot be null");
        this.owner = Objects.requireNonNull(owner, "owner cannot be null");
        this.isStatic = isStatic;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public SemanticType type() {
        return type;
    }

    @Override
    public Set<TokenType> modifiers() {
        return modifiers;
    }

    @Override
    public Position declarationPos() {
        return declarationPos;
    }

    public CompositeSemanticType owner() {
        return owner;
    }

    public boolean isStatic() {
        return isStatic;
    }

    public boolean isPrivate() {
        return modifiers.contains(TokenType.KW_PRIVATE);
    }

    public int fieldIndex() {
        return fieldIndex;
    }

    public long byteOffset() {
        return byteOffset;
    }

    public CompositeSemanticType exactConcreteType() {
        return exactConcreteType;
    }

    public void setExactConcreteType(CompositeSemanticType exactConcreteType) {
        this.exactConcreteType = exactConcreteType;
    }

    public void setLayout(int fieldIndex, long byteOffset) {
        this.fieldIndex = fieldIndex;
        this.byteOffset = byteOffset;
    }
}