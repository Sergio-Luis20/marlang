package com.mar.compiler.semantic;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.DevirtualizationAnalyzer;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.TargetLayout;

import java.util.List;

public final class SemanticChecker {

    private final TargetLayout layout;

    public SemanticChecker() {
        this(TargetLayout.DEFAULT_64BIT);
    }

    public SemanticChecker(TargetLayout layout) {
        this.layout = layout;
    }

    public SemanticModel analyze(List<Statement> topLevelDeclarations) {
        SemanticModel model = new SemanticModel(layout);

        DeclarationCollector collector = new DeclarationCollector(model);
        collector.collect(topLevelDeclarations);

        SemanticAnalyzer analyzer = new SemanticAnalyzer(model);
        analyzer.analyze(topLevelDeclarations);

        FlowValidator flowValidator = new FlowValidator(model);
        flowValidator.validate(topLevelDeclarations);

        if (!model.hasErrors()) {
            new DevirtualizationAnalyzer(model).analyze(topLevelDeclarations);
        }

        return model;
    }
}