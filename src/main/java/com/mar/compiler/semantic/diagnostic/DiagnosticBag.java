package com.mar.compiler.semantic.diagnostic;

import com.mar.compiler.Position;
import com.mar.compiler.semantic.diagnostic.SemanticDiagnostic.Severity;
import com.mar.compiler.semantic.model.ModuleId;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

public final class DiagnosticBag {

    private record InstantiationFrame(ModuleId originModule, String description) {
    }

    private final List<SemanticDiagnostic> diagnostics = new ArrayList<>();
    private final Deque<InstantiationFrame> instantiationStack = new ArrayDeque<>();

    public void pushInstantiationContext(ModuleId originModule, String description) {
        instantiationStack.push(new InstantiationFrame(originModule, description));
    }

    public void popInstantiationContext() {
        if (!instantiationStack.isEmpty()) {
            instantiationStack.pop();
        }
    }

    public void error(String code, Position pos, String message) {
        addDiagnostic(Severity.ERROR, code, pos, message);
    }

    public void warning(String code, Position pos, String message) {
        addDiagnostic(Severity.WARNING, code, pos, message);
    }

    private void addDiagnostic(Severity severity, String code, Position pos, String message) {
        InstantiationFrame frame = instantiationStack.peek();
        if (frame != null) {
            String suffix = (frame.description() != null && !frame.description().isEmpty())
                    ? " (in instantiation of '" + frame.description() + "')"
                    : "";
            diagnostics.add(new SemanticDiagnostic(severity, code, pos, message + suffix, frame.originModule()));
        } else {
            diagnostics.add(new SemanticDiagnostic(severity, code, pos, message, null));
        }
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
