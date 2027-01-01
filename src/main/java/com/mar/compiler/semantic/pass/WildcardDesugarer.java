package com.mar.compiler.semantic.pass;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.ast.concrete.subnodes.Parameter;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.semantic.model.AstCloner;

import java.util.ArrayList;
import java.util.List;

/**
 * Desugars wildcard type arguments ({@code ?}, {@code ? extends T}, {@code ? super T})
 * in function/method parameters into synthetic monomorphized {@link TypeParameter}s,
 * providing zero-overhead PECS polymorphism.
 */
public final class WildcardDesugarer {

    public record Result(
            FunctionDeclarationStatement rewrittenAst,
            List<TypeParameter> allTypeParameters,
            int explicitTypeParamCount,
            boolean hadWildcards
    ) {
    }

    private WildcardDesugarer() {
    }

    public static Result desugar(FunctionDeclarationStatement fn) {
        int explicitCount = fn.typeParameters().size();
        List<TypeParameter> allParams = new ArrayList<>(fn.typeParameters());
        List<Parameter> rewrittenParams = new ArrayList<>(fn.parameters().size());
        int[] counter = {0};

        for (Parameter param : fn.parameters()) {
            if (param.isDestructured()) {
                rewrittenParams.add(param);
                continue;
            }
            MarType rewrittenType = rewriteWildcards(param.type(), allParams, counter);
            if (rewrittenType != param.type()) {
                rewrittenParams.add(new Parameter(param.annotations(), param.modifiers(), rewrittenType, param.name(), param.variadic(), null));
            } else {
                rewrittenParams.add(param);
            }
        }

        if (counter[0] == 0) {
            return new Result(fn, fn.typeParameters(), explicitCount, false);
        }

        FunctionDeclarationStatement rewritten = AstCloner.withRewrittenParameters(fn, rewrittenParams);
        return new Result(rewritten, List.copyOf(allParams), explicitCount, true);
    }

    private static MarType rewriteWildcards(MarType type, List<TypeParameter> sink, int[] counter) {
        return switch (type) {
            case WildcardType wc -> {
                String synthName = "$W" + (counter[0]++);
                Token synthTok = new Token(TokenType.IDENTIFIER, synthName, wc.pos());
                TypeParameter.BoundKind bk = switch (wc.boundKind()) {
                    case UNBOUNDED -> TypeParameter.BoundKind.NONE;
                    case EXTENDS -> TypeParameter.BoundKind.EXTENDS;
                    case SUPER -> TypeParameter.BoundKind.SUPER;
                };
                List<MarType> bounds = wc.bound() != null
                        ? List.of(rewriteWildcards(wc.bound(), sink, counter))
                        : List.of();
                sink.add(new TypeParameter(synthTok, bk, bounds));
                yield new SimpleType(synthTok, false);
            }
            case ParameterizedType pt -> {
                boolean changed = false;
                List<MarType> newArgs = new ArrayList<>(pt.parameterTypes().size());
                for (MarType arg : pt.parameterTypes()) {
                    MarType r = rewriteWildcards(arg, sink, counter);
                    if (r != arg) changed = true;
                    newArgs.add(r);
                }
                yield changed ? new ParameterizedType(pt.baseType(), newArgs) : pt;
            }
            case PointerType ptr -> {
                MarType r = rewriteWildcards(ptr.baseType(), sink, counter);
                yield r != ptr.baseType() ? new PointerType(r) : ptr;
            }
            case ManagedReferenceType ref -> {
                MarType r = rewriteWildcards(ref.baseType(), sink, counter);
                yield r != ref.baseType() ? new ManagedReferenceType(r) : ref;
            }
            case ArrayType arr -> {
                MarType r = rewriteWildcards(arr.baseType(), sink, counter);
                yield r != arr.baseType() ? new ArrayType(r, arr.sizeToken(), arr.closeBracketToken(), arr.rank()) : arr;
            }
            case FunctionType fn -> {
                MarType newRet = rewriteWildcards(fn.returnType(), sink, counter);
                boolean changed = (newRet != fn.returnType());
                List<MarType> newP = new ArrayList<>(fn.parameterTypes().size());
                for (MarType p : fn.parameterTypes()) {
                    MarType r = rewriteWildcards(p, sink, counter);
                    if (r != p) changed = true;
                    newP.add(r);
                }
                yield changed ? new FunctionType(newRet, newP) : fn;
            }
            default -> type;
        };
    }
}