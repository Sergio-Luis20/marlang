package com.mar.compiler.semantic.type;

import java.util.List;
import java.util.Objects;

/**
 * Structural typed parameter signature for destructuring parameters such as
 * {@code void move({ float x, float y })}.
 * Accepts any static {@code dummy}, {@code struct}, matching structural type,
 * or dynamic {@code dummy} (runtime-checked).
 */
public record StructuralDummyType(List<FieldSpec> fields) implements SemanticType {

    public record FieldSpec(String name, SemanticType type) {
        public FieldSpec {
            Objects.requireNonNull(name, "name cannot be null");
            Objects.requireNonNull(type, "type cannot be null");
        }
    }

    public StructuralDummyType {
        fields = List.copyOf(fields);
    }

    @Override
    public String displayName() {
        StringBuilder sb = new StringBuilder("{ ");
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) sb.append(", ");
            FieldSpec f = fields.get(i);
            sb.append(f.type().displayName()).append(' ').append(f.name());
        }
        sb.append(" }");
        return sb.toString();
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}