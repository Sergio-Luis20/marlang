package com.mar.compiler.semantic.type;

import java.util.Objects;

/**
 * Contiguous heap-allocated multidimensional rectangular array ({@code T[,]}, {@code T[,,]}, ...).
 *
 * <p>Lowered to LLVM IR as {@code { ptr, [rank x i64] }} pointing to a single ARC-managed
 * contiguous element buffer in row-major order.
 */
public record RectangularArraySemanticType(SemanticType elementType, int rank) implements SemanticType {
    public RectangularArraySemanticType {
        Objects.requireNonNull(elementType, "elementType cannot be null");
        if (rank < 2) {
            throw new IllegalArgumentException("RectangularArraySemanticType requires rank >= 2, got " + rank);
        }
    }

    @Override
    public String displayName() {
        return elementType.displayName() + "[" + ",".repeat(rank - 1) + "]";
    }

    @Override
    public boolean isNullable() {
        return false;
    }
}
