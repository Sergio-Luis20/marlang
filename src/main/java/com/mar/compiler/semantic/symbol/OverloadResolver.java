package com.mar.compiler.semantic.symbol;

import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

public final class OverloadResolver {

    public record CallArgument(
            SemanticType type,
            IntLiteralRange intLiteralRange,
            FloatLiteralGroup floatLiteral
    ) {
        public CallArgument(SemanticType type, BigInteger intLiteralValue) {
            this(type, IntLiteralRange.ofNullable(intLiteralValue), null);
        }
    }

    public sealed interface ResolutionResult permits Resolved, Ambiguous, NoMatch {
    }

    public record Resolved(FunctionSymbol function) implements ResolutionResult {
    }

    public record Ambiguous(List<FunctionSymbol> candidates) implements ResolutionResult {
    }

    public record NoMatch(List<FunctionSymbol> candidates) implements ResolutionResult {
    }

    private record MatchScore(boolean isVariadic, int conversionCost) implements Comparable<MatchScore> {
        @Override
        public int compareTo(MatchScore other) {
            int varCmp = Boolean.compare(this.isVariadic, other.isVariadic);
            return varCmp != 0 ? varCmp : Integer.compare(this.conversionCost, other.conversionCost);
        }
    }

    private OverloadResolver() {
    }

    public static ResolutionResult resolve(List<FunctionSymbol> candidates, List<CallArgument> arguments) {
        if (candidates.isEmpty()) {
            return new NoMatch(List.of());
        }

        MatchScore bestScore = null;
        List<FunctionSymbol> bestMatches = new ArrayList<>();

        for (FunctionSymbol candidate : candidates) {
            MatchScore score = scoreCandidate(candidate, arguments);
            if (score == null) {
                continue;
            }

            if (bestScore == null || score.compareTo(bestScore) < 0) {
                bestScore = score;
                bestMatches.clear();
                bestMatches.add(candidate);
            } else if (score.compareTo(bestScore) == 0) {
                bestMatches.add(candidate);
            }
        }

        if (bestMatches.isEmpty()) {
            return new NoMatch(List.copyOf(candidates));
        }
        if (bestMatches.size() == 1) {
            return new Resolved(bestMatches.getFirst());
        }
        return new Ambiguous(List.copyOf(bestMatches));
    }

    private static MatchScore scoreCandidate(FunctionSymbol candidate, List<CallArgument> arguments) {
        FunctionSemanticType sig = candidate.signature();
        List<SemanticType> params = sig.parameterTypes();
        int argCount = arguments.size();

        if (!sig.variadic()) {
            if (argCount != params.size()) {
                return null;
            }
            int cost = scoreRange(params, arguments, 0, argCount, false);
            return cost < 0 ? null : new MatchScore(false, cost);
        }

        int fixedCount = params.size() - 1;
        if (argCount < fixedCount) {
            return null;
        }

        int fixedCost = scoreRange(params, arguments, 0, fixedCount, false);
        if (fixedCost < 0) {
            return null;
        }

        SemanticType variadicElem = sig.variadicElementType();

        // Permite repassar diretamente um slice T[] no parâmetro variádico de funções Mar (não-extern).
        if (!candidate.isExtern()
                && argCount == params.size()
                && arguments.getLast().type().equals(new SliceSemanticType(variadicElem))) {
            return new MatchScore(false, fixedCost + 1);
        }

        int varCost = 0;
        for (int i = fixedCount; i < argCount; i++) {
            int argCost = scoreArgument(variadicElem, arguments.get(i), candidate.isExtern());
            if (argCost < 0) {
                return null;
            }
            varCost += argCost;
        }

        return new MatchScore(true, fixedCost + varCost);
    }

    private static int scoreRange(
            List<SemanticType> params,
            List<CallArgument> arguments,
            int start,
            int end,
            boolean externVariadic
    ) {
        int total = 0;
        for (int i = start; i < end; i++) {
            int cost = scoreArgument(params.get(i), arguments.get(i), externVariadic);
            if (cost < 0) {
                return -1;
            }
            total += cost;
        }
        return total;
    }

    private static int scoreArgument(SemanticType target, CallArgument arg, boolean isExternVariadic) {
        SemanticType source = arg.type();

        if (target.isError() || source.isError()) {
            return 0;
        }
        if (isExternVariadic && target == ObjectSemanticType.INSTANCE) {
            if (source == NullType.INSTANCE) {
                return 3;
            }
            return TypeCompatibility.isCApiCompatible(source, false, false) ? 3 : -1;
        }
        if (target.equals(source)) {
            return 0;
        }
        if (source == NullType.INSTANCE) {
            return target.isNullable() ? 1 : -1;
        }
        if (arg.intLiteralRange() != null
                && target instanceof PrimitiveType tp && tp.isInteger()
                && source instanceof PrimitiveType sp && (sp.isInteger() || sp.isChar())) {
            return arg.intLiteralRange().fitsIn(tp) ? 1 : -1;
        }
        if (arg.floatLiteral() != null
                && target instanceof PrimitiveType tp && tp.isFloating()
                && source instanceof PrimitiveType sp && sp.isFloating()) {
            return arg.floatLiteral().fitsFloat(tp) ? 1 : -1;
        }
        if (TypeCompatibility.isAssignable(target, source, null, null, false)) {
            return 2;
        }
        if (arg.intLiteralRange() != null
                && target instanceof PrimitiveType tp && tp.isFloating()
                && source instanceof PrimitiveType sp && sp.isInteger()) {
            return arg.intLiteralRange().fitsExactIntegerInFloat(tp) ? 3 : -1;
        }
        return -1;
    }
}