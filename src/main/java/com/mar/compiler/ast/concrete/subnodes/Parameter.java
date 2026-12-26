package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

public record Parameter(
        List<AnnotationUse> annotations,
        Set<TokenType> modifiers,
        MarType type,
        Token name,
        boolean variadic,
        DestructureInfo destructure
) {
    public enum DestructureKind {
        STATIC_TYPE,
        DYNAMIC_DUMMY,
        STRUCTURAL
    }

    public record DestructureField(MarType explicitType, Token name) {
        public Position pos() {
            return explicitType != null ? explicitType.pos() : name.pos();
        }

        public boolean hasExplicitType() {
            return explicitType != null;
        }
    }

    public record DestructureInfo(
            DestructureKind kind,
            MarType ownerType,
            List<DestructureField> fields,
            Position pos
    ) {
        public DestructureInfo {
            fields = fields == null ? List.of() : List.copyOf(fields);
        }
    }

    public Parameter {
        annotations = annotations == null ? List.of() : List.copyOf(annotations);
        modifiers = modifiers == null || modifiers.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(EnumSet.copyOf(modifiers));
    }

    public Parameter(List<AnnotationUse> annotations, Set<TokenType> modifiers, MarType type, Token name, boolean variadic) {
        this(annotations, modifiers, type, name, variadic, null);
    }

    public Parameter(List<AnnotationUse> annotations, MarType type, Token name, boolean variadic) {
        this(annotations, Set.of(), type, name, variadic, null);
    }

    public Parameter(MarType type, Token name, boolean variadic) {
        this(List.of(), Set.of(), type, name, variadic, null);
    }

    public boolean isDestructured() {
        return destructure != null;
    }

    public Position pos() {
        if (destructure != null) {
            Position start = destructure.ownerType() != null ? destructure.ownerType().pos() : destructure.pos();
            Position end = !destructure.fields().isEmpty()
                    ? destructure.fields().getLast().name().pos()
                    : destructure.pos();
            return start.to(end);
        }
        return type != null ? type.pos().to(name.pos()) : name.pos();
    }
}