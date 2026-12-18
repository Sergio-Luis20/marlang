package com.mar.compiler.semantic.diagnostic;

import com.mar.compiler.Position;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic.Severity;

import java.util.ArrayList;
import java.util.List;

public final class DiagnosticBag {

    private final List<SemanticDiagnostic> diagnostics = new ArrayList<>();

    public void error(String code, Position pos, String message) {
        diagnostics.add(new SemanticDiagnostic(Severity.ERROR, code, pos, message));
    }

    public void warning(String code, Position pos, String message) {
        diagnostics.add(new SemanticDiagnostic(Severity.WARNING, code, pos, message));
    }

    public boolean hasErrors() {
        return diagnostics.stream().anyMatch(SemanticDiagnostic::isError);
    }

    public List<SemanticDiagnostic> all() {
        return List.copyOf(diagnostics);
    }

    public List<SemanticDiagnostic> errors() {
        return diagnostics.stream().filter(SemanticDiagnostic::isError).toList();
    }

    public List<SemanticDiagnostic> warnings() {
        return diagnostics.stream().filter(SemanticDiagnostic::isWarning).toList();
    }

    public int size() {
        return diagnostics.size();
    }
}