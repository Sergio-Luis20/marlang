package com.mar.compiler.semantic.model;

import com.mar.compiler.semantic.type.SemanticType;

public record ResolvedMember(
        MemberKind kind,
        String name,
        SemanticType type,
        boolean isMethod,
        boolean readOnly,
        boolean autoDereferenced
) {
}