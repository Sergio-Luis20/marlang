package com.mar.compiler.semantic.diagnostic;

import com.mar.compiler.Position;

import java.util.Objects;

public record SemanticDiagnostic(
        Severity severity,
        String code,
        Position pos,
        String message
) {
    public enum Severity {
        ERROR,
        WARNING
    }

    public SemanticDiagnostic {
        Objects.requireNonNull(severity, "severity cannot be null");
        Objects.requireNonNull(code, "code cannot be null");
        Objects.requireNonNull(pos, "pos cannot be null");
        Objects.requireNonNull(message, "message cannot be null");
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    public boolean isWarning() {
        return severity == Severity.WARNING;
    }

    public String format() {
        String label = severity == Severity.ERROR ? "Semantic error" : "Semantic warning";
        return label + " [" + code + "] on row " + pos.row() + ", column " + pos.col() + ": " + message;
    }
}