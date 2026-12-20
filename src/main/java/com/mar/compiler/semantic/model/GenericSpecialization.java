package com.mar.compiler.semantic.model;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Records a concrete monomorphized generic type or function specialization.
 */
public final class GenericSpecialization {

    private GenericSpecialization() {
    }

    public record TypeSpecialization(
            GenericTypeTemplate template,
            List<SemanticType> typeArguments,
            CompositeSemanticType concreteType,
            Statement clonedAst,
            Map<String, SemanticType> bindings
    ) {
        public TypeSpecialization {
            typeArguments = List.copyOf(typeArguments);
            bindings = Collections.unmodifiableMap(new LinkedHashMap<>(bindings));
        }
    }

    public record FunctionSpecialization(
            GenericFunctionTemplate template,
            List<SemanticType> typeArguments,
            FunctionSymbol concreteSymbol,
            FunctionDeclarationStatement clonedAst,
            Map<String, SemanticType> bindings
    ) {
        public FunctionSpecialization {
            typeArguments = List.copyOf(typeArguments);
            bindings = Collections.unmodifiableMap(new LinkedHashMap<>(bindings));
        }
    }
}