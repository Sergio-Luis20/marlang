package com.mar.compiler.semantic.pass;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.semantic.model.BuiltinTypes;
import com.mar.compiler.semantic.model.DecodedLiteral;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.*;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Compile-time constant expression evaluator powering {@code const if},
 * {@code core.TargetPlatform} substitution, primitive companion {@code static const}
 * folding (including exact IEEE 754 constants such as {@code 0.0 / 0.0} and
 * {@code 1.0 / 0.0}), and {@code sizeof(T)} folding across generic specializations.
 */
public final class ConstExpressionEvaluator {

    public sealed interface ConstValue permits BoolVal, IntVal, FloatVal, CharVal, StringVal {
    }

    public record BoolVal(boolean value) implements ConstValue {
    }

    public record IntVal(BigInteger value, PrimitiveType type) implements ConstValue {
    }

    public record FloatVal(
            IeeeFloatCodec.EncodedFloat encoded,
            boolean isNaN,
            boolean isPosInf,
            boolean isNegInf,
            PrimitiveType type
    ) implements ConstValue {

        public static FloatVal finite(IeeeFloatCodec.EncodedFloat enc, PrimitiveType type) {
            return new FloatVal(enc, false, false, false, type);
        }

        public static FloatVal nan(PrimitiveType type) {
            return new FloatVal(null, true, false, false, type);
        }

        public static FloatVal posInf(PrimitiveType type) {
            return new FloatVal(null, false, true, false, type);
        }

        public static FloatVal negInf(PrimitiveType type) {
            return new FloatVal(null, false, false, true, type);
        }

        public boolean isZero() {
            return encoded != null && encoded.isFinite()
                    && encoded.biasedExp() == 0 && encoded.fraction().signum() == 0;
        }

        public boolean isNegative() {
            if (isNegInf) return true;
            if (isPosInf || isNaN) return false;
            return encoded != null && encoded.sign() == 1;
        }

        public double toDouble() {
            if (isNaN) return Double.NaN;
            if (isPosInf) return Double.POSITIVE_INFINITY;
            if (isNegInf) return Double.NEGATIVE_INFINITY;
            return encoded != null ? encoded.toApproxDouble() : 0.0;
        }

        public FloatVal negated() {
            if (isNaN) return this;
            if (isPosInf) return negInf(type);
            if (isNegInf) return posInf(type);
            IeeeFloatCodec.EncodedFloat neg = new IeeeFloatCodec.EncodedFloat(
                    encoded.sign() ^ 1, encoded.biasedExp(), encoded.fraction(), encoded.isFinite(), encoded.format()
            );
            return finite(neg, type);
        }

        public String toLlvmHex() {
            if (isNaN) {
                return switch (type) {
                    case HALF -> "0xH7E00";
                    case FLOAT, DOUBLE -> "0x7FF8000000000000";
                    case DECIMAL -> "0xL00000000000000007FFF800000000000";
                    default -> throw new IllegalStateException();
                };
            }
            if (isPosInf) {
                return switch (type) {
                    case HALF -> "0xH7C00";
                    case FLOAT, DOUBLE -> "0x7FF0000000000000";
                    case DECIMAL -> "0xL00000000000000007FFF000000000000";
                    default -> throw new IllegalStateException();
                };
            }
            if (isNegInf) {
                return switch (type) {
                    case HALF -> "0xHFC00";
                    case FLOAT, DOUBLE -> "0xFFF0000000000000";
                    case DECIMAL -> "0xL0000000000000000FFFF000000000000";
                    default -> throw new IllegalStateException();
                };
            }
            return encoded.toLlvmHex();
        }
    }

    public record CharVal(int codePoint) implements ConstValue {
    }

    public record StringVal(String value) implements ConstValue {
    }

    private ConstExpressionEvaluator() {
    }

    public static ConstValue resolveTargetPlatformField(String fieldName, TargetPlatform platform) {
        TargetPlatform tp = platform != null ? platform : TargetPlatform.hostDefault();
        String osName = switch (tp.os()) {
            case WINDOWS -> "windows";
            case LINUX -> "linux";
            case MACOS -> "macos";
            case OTHER -> "other";
        };
        String osFamily = tp.isWindows() ? "windows" : "unix";
        String archName = switch (tp.arch()) {
            case X86_64 -> "x86_64";
            case AARCH64 -> "aarch64";
            case OTHER -> "other";
        };
        return switch (fieldName) {
            case "OS" -> new StringVal(osName);
            case "OS_FAMILY" -> new StringVal(osFamily);
            case "ARCH" -> new StringVal(archName);
            case "ENDIAN" -> new StringVal("little");
            case "POINTER_WIDTH" -> new IntVal(BigInteger.valueOf(64L), PrimitiveType.ULONG);
            case "IS_WINDOWS" -> new BoolVal(tp.isWindows());
            case "IS_UNIX" -> new BoolVal(tp.isPosix());
            case "IS_LINUX" -> new BoolVal(tp.isLinux());
            case "IS_MACOS" -> new BoolVal(tp.isMacOs());
            case "IS_X86_64" -> new BoolVal(tp.arch() == TargetPlatform.Arch.X86_64);
            case "IS_AARCH64" -> new BoolVal(tp.arch() == TargetPlatform.Arch.AARCH64);
            case "IS_LITTLE_ENDIAN" -> new BoolVal(true);
            default -> null;
        };
    }

    public static Optional<ConstValue> tryEvaluate(Expression expr, SemanticModel model) {
        if (expr == null || model == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(eval(expr, model, 0));
    }

    public static Optional<ConstValue> tryEvaluateForTargetType(
            Expression expr,
            SemanticType targetType,
            SemanticModel model
    ) {
        Optional<ConstValue> rawOpt = tryEvaluate(expr, model);
        if (rawOpt.isEmpty()) {
            return Optional.empty();
        }
        ConstValue raw = rawOpt.get();
        SemanticType unwrapped = QualifiedSemanticType.unwrap(targetType);
        if (unwrapped instanceof PrimitiveType pt && !pt.isVoid()) {
            ConstValue coerced = coerceToPrimitive(raw, pt);
            return Optional.ofNullable(coerced);
        }
        return Optional.of(raw);
    }

    private static ConstValue eval(Expression expr, SemanticModel model, int depth) {
        if (expr == null || depth > 64) {
            return null;
        }
        return switch (expr) {
            case LiteralExpression lit -> evalLiteral(lit, model);
            case UnaryExpression u -> evalUnary(u, model, depth + 1);
            case BinaryExpression b -> evalBinary(b, model, depth + 1);
            case TernaryExpression t -> evalTernary(t, model, depth + 1);
            case CastExpression c -> evalCast(c, model, depth + 1);
            case SizeofExpression sz -> evalSizeof(sz, model);
            case IdentifierExpression id -> evalIdentifier(id, model);
            case MemberAccessExpression mem -> evalMemberAccess(mem, model);
            case StringInterpolationExpression si -> evalStringInterpolation(si, model, depth + 1);
            case CallExpression call -> model.getIsUnsafeCall(call).map(BoolVal::new).orElse(null);
            default -> null;
        };
    }

    private static ConstValue evalLiteral(LiteralExpression lit, SemanticModel model) {
        Optional<DecodedLiteral> decOpt = model.getDecodedLiteral(lit);
        if (decOpt.isEmpty()) {
            return null;
        }
        SemanticType exprType = model.getExpressionType(lit)
                .map(QualifiedSemanticType::unwrap)
                .orElse(ErrorType.INSTANCE);
        return switch (decOpt.get()) {
            case DecodedLiteral.BoolLiteral(boolean b) -> new BoolVal(b);
            case DecodedLiteral.CharLiteral(int cp) -> new CharVal(cp);
            case DecodedLiteral.StringLiteral(DecodedLiteral.StringPrefix _, String s) -> new StringVal(s);
            case DecodedLiteral.IntLiteral(BigInteger v) -> {
                PrimitiveType pt = (exprType instanceof PrimitiveType p && p.isInteger())
                        ? p : PrimitiveType.LONG;
                yield new IntVal(v, pt);
            }
            case DecodedLiteral.FloatLiteral fl -> {
                PrimitiveType pt = (exprType instanceof PrimitiveType p && p.isFloating())
                        ? p : PrimitiveType.DOUBLE;
                IeeeFloatCodec.EncodedFloat enc = IeeeFloatCodec.encode(fl.rawText(), fl.isHexFloat(), pt, false);
                if (!enc.isFinite()) {
                    yield enc.sign() == 1 ? FloatVal.negInf(pt) : FloatVal.posInf(pt);
                }
                yield FloatVal.finite(enc, pt);
            }
            default -> null;
        };
    }

    private static ConstValue evalUnary(UnaryExpression u, SemanticModel model, int depth) {
        TokenType op = u.operator().type();
        if (op == TokenType.DASH && u.operand() instanceof LiteralExpression lit) {
            Optional<DecodedLiteral> decOpt = model.getDecodedLiteral(lit);
            if (decOpt.isPresent()) {
                SemanticType exprType = model.getExpressionType(u)
                        .map(QualifiedSemanticType::unwrap)
                        .orElse(ErrorType.INSTANCE);
                if (decOpt.get() instanceof DecodedLiteral.IntLiteral(BigInteger v)) {
                    PrimitiveType pt = (exprType instanceof PrimitiveType p && p.isInteger())
                            ? p : PrimitiveType.LONG;
                    return new IntVal(v.negate(), pt);
                }
                if (decOpt.get() instanceof DecodedLiteral.FloatLiteral fl) {
                    PrimitiveType pt = (exprType instanceof PrimitiveType p && p.isFloating())
                            ? p : PrimitiveType.DOUBLE;
                    IeeeFloatCodec.EncodedFloat enc = IeeeFloatCodec.encode(fl.rawText(), fl.isHexFloat(), pt, true);
                    if (!enc.isFinite()) {
                        return FloatVal.negInf(pt);
                    }
                    return FloatVal.finite(enc, pt);
                }
            }
        }
        ConstValue v = eval(u.operand(), model, depth);
        if (v == null) {
            return null;
        }
        return switch (op) {
            case BANG -> (v instanceof BoolVal(boolean b)) ? new BoolVal(!b) : null;
            case PLUS -> (v instanceof IntVal || v instanceof FloatVal) ? v : null;
            case DASH -> switch (v) {
                case IntVal(BigInteger n, PrimitiveType pt) -> new IntVal(n.negate(), pt);
                case FloatVal fv -> fv.negated();
                default -> null;
            };
            case BIT_NOT -> {
                if (v instanceof IntVal(BigInteger n, PrimitiveType pt)) {
                    yield new IntVal(maskInteger(n.not(), pt), pt);
                }
                yield null;
            }
            default -> null;
        };
    }

    private static ConstValue evalBinary(BinaryExpression b, SemanticModel model, int depth) {
        TokenType op = b.operator().type();
        if (op == TokenType.AND) {
            ConstValue lv = eval(b.left(), model, depth);
            if (!(lv instanceof BoolVal(boolean lb))) return null;
            if (!lb) return new BoolVal(false);
            ConstValue rv = eval(b.right(), model, depth);
            return (rv instanceof BoolVal) ? rv : null;
        }
        if (op == TokenType.OR) {
            ConstValue lv = eval(b.left(), model, depth);
            if (!(lv instanceof BoolVal(boolean lb))) return null;
            if (lb) return new BoolVal(true);
            ConstValue rv = eval(b.right(), model, depth);
            return (rv instanceof BoolVal) ? rv : null;
        }

        ConstValue lv = eval(b.left(), model, depth);
        ConstValue rv = eval(b.right(), model, depth);
        if (lv == null || rv == null) {
            return null;
        }

        if (lv instanceof StringVal(String ls) && rv instanceof StringVal(String rs)) {
            return switch (op) {
                case PLUS -> new StringVal(ls + rs);
                case EQ -> new BoolVal(ls.equals(rs));
                case DIFF -> new BoolVal(!ls.equals(rs));
                case LT -> new BoolVal(ls.compareTo(rs) < 0);
                case LE -> new BoolVal(ls.compareTo(rs) <= 0);
                case GT -> new BoolVal(ls.compareTo(rs) > 0);
                case GE -> new BoolVal(ls.compareTo(rs) >= 0);
                default -> null;
            };
        }

        if (lv instanceof BoolVal(boolean lb) && rv instanceof BoolVal(boolean rb)) {
            return switch (op) {
                case EQ -> new BoolVal(lb == rb);
                case DIFF -> new BoolVal(lb != rb);
                case AMPERSAND -> new BoolVal(lb & rb);
                case BAR -> new BoolVal(lb | rb);
                case XOR -> new BoolVal(lb ^ rb);
                default -> null;
            };
        }

        if (lv instanceof CharVal(int lc) && rv instanceof CharVal(int rc)) {
            return switch (op) {
                case EQ -> new BoolVal(lc == rc);
                case DIFF -> new BoolVal(lc != rc);
                case LT -> new BoolVal(lc < rc);
                case LE -> new BoolVal(lc <= rc);
                case GT -> new BoolVal(lc > rc);
                case GE -> new BoolVal(lc >= rc);
                case DASH -> new IntVal(BigInteger.valueOf((long) lc - (long) rc), PrimitiveType.INT);
                default -> null;
            };
        }

        if (lv instanceof CharVal(int lc) && rv instanceof IntVal) {
            lv = new IntVal(BigInteger.valueOf(lc), PrimitiveType.INT);
        } else if (rv instanceof CharVal(int rc) && lv instanceof IntVal) {
            rv = new IntVal(BigInteger.valueOf(rc), PrimitiveType.INT);
        }

        if (lv instanceof IntVal(BigInteger li, PrimitiveType lpt)
                && rv instanceof IntVal(BigInteger ri, PrimitiveType rpt)) {
            SemanticType exprType = model.getExpressionType(b).map(QualifiedSemanticType::unwrap).orElse(ErrorType.INSTANCE);
            PrimitiveType resInt = (exprType instanceof PrimitiveType p && p.isInteger())
                    ? p : (lpt.sizeBytes() >= rpt.sizeBytes() ? lpt : rpt);
            return switch (op) {
                case EQ -> new BoolVal(li.compareTo(ri) == 0);
                case DIFF -> new BoolVal(li.compareTo(ri) != 0);
                case LT -> new BoolVal(li.compareTo(ri) < 0);
                case LE -> new BoolVal(li.compareTo(ri) <= 0);
                case GT -> new BoolVal(li.compareTo(ri) > 0);
                case GE -> new BoolVal(li.compareTo(ri) >= 0);
                case PLUS -> new IntVal(maskInteger(li.add(ri), resInt), resInt);
                case DASH -> new IntVal(maskInteger(li.subtract(ri), resInt), resInt);
                case STAR -> new IntVal(maskInteger(li.multiply(ri), resInt), resInt);
                case SLASH -> ri.signum() == 0 ? null : new IntVal(maskInteger(li.divide(ri), resInt), resInt);
                case PERCENT -> ri.signum() == 0 ? null : new IntVal(maskInteger(li.remainder(ri), resInt), resInt);
                case AMPERSAND -> new IntVal(maskInteger(li.and(ri), resInt), resInt);
                case BAR -> new IntVal(maskInteger(li.or(ri), resInt), resInt);
                case XOR -> new IntVal(maskInteger(li.xor(ri), resInt), resInt);
                case BIT_LSHIFT -> new IntVal(maskInteger(li.shiftLeft(ri.intValue() & ((int) (resInt.sizeBytes() * 8) - 1)), resInt), resInt);
                case BIT_RSHIFT -> new IntVal(maskInteger(li.shiftRight(ri.intValue() & ((int) (resInt.sizeBytes() * 8) - 1)), resInt), resInt);
                default -> null;
            };
        }

        if ((lv instanceof FloatVal || lv instanceof IntVal) && (rv instanceof FloatVal || rv instanceof IntVal)) {
            SemanticType exprType = model.getExpressionType(b).map(QualifiedSemanticType::unwrap).orElse(ErrorType.INSTANCE);
            PrimitiveType targetFloat = (exprType instanceof PrimitiveType p && p.isFloating())
                    ? p
                    : (lv instanceof FloatVal f1 ? f1.type() : ((FloatVal) rv).type());
            FloatVal lf = (lv instanceof FloatVal f) ? f : intToFloat(lv, targetFloat);
            FloatVal rf = (rv instanceof FloatVal f) ? f : intToFloat(rv, targetFloat);
            if (lf == null || rf == null) return null;

            double ld = lf.toDouble();
            double rd = rf.toDouble();
            return switch (op) {
                case EQ -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld == rd);
                case DIFF -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld != rd);
                case LT -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld < rd);
                case LE -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld <= rd);
                case GT -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld > rd);
                case GE -> new BoolVal(!lf.isNaN() && !rf.isNaN() && ld >= rd);
                case SLASH -> {
                    if (lf.isNaN() || rf.isNaN()) {
                        yield FloatVal.nan(targetFloat);
                    }
                    if (rf.isZero()) {
                        if (lf.isZero()) {
                            yield FloatVal.nan(targetFloat);
                        }
                        boolean negSign = lf.isNegative() ^ rf.isNegative();
                        yield negSign ? FloatVal.negInf(targetFloat) : FloatVal.posInf(targetFloat);
                    }
                    yield encodeDoubleToFloatVal(ld / rd, targetFloat);
                }
                case PLUS -> encodeDoubleToFloatVal(ld + rd, targetFloat);
                case DASH -> encodeDoubleToFloatVal(ld - rd, targetFloat);
                case STAR -> encodeDoubleToFloatVal(ld * rd, targetFloat);
                default -> null;
            };
        }

        return null;
    }

    private static ConstValue evalTernary(TernaryExpression t, SemanticModel model, int depth) {
        ConstValue cond = eval(t.condition(), model, depth);
        if (!(cond instanceof BoolVal(boolean b))) {
            return null;
        }
        return eval(b ? t.thenBranch() : t.elseBranch(), model, depth);
    }

    private static ConstValue evalCast(CastExpression c, SemanticModel model, int depth) {
        ConstValue inner = eval(c.expression(), model, depth);
        if (inner == null) return null;
        SemanticType target = model.getExpressionType(c).map(QualifiedSemanticType::unwrap).orElse(ErrorType.INSTANCE);
        if (target instanceof PrimitiveType pt && !pt.isVoid()) {
            return coerceToPrimitive(inner, pt);
        }
        return null;
    }

    private static ConstValue evalSizeof(SizeofExpression sz, SemanticModel model) {
        Optional<SemanticType> targetOpt = model.getSizeofType(sz);
        if (targetOpt.isEmpty()) {
            return null;
        }
        OptionalLong bytes = model.layout().sizeOf(targetOpt.get());
        return bytes.isPresent() ? new IntVal(BigInteger.valueOf(bytes.getAsLong()), PrimitiveType.ULONG) : null;
    }

    private static ConstValue evalIdentifier(IdentifierExpression id, SemanticModel model) {
        Optional<CompositeSemanticType.EnumVariantInfo> evOpt = model.getResolvedEnumVariant(id);
        if (evOpt.isPresent()) {
            SemanticType t = model.getExpressionType(id).map(QualifiedSemanticType::unwrap).orElse(PrimitiveType.INT);
            PrimitiveType backing = (t instanceof CompositeSemanticType comp && comp.isEnum())
                    ? comp.enumBackingType() : PrimitiveType.INT;
            return new IntVal(evOpt.get().value(), backing);
        }
        Optional<Symbol> symOpt = model.getSymbol(id);
        if (symOpt.isEmpty()) {
            return null;
        }
        Symbol sym = symOpt.get();
        if (sym instanceof FieldSymbol f && f.isStatic() && f.isConst() && !f.modifiers().contains(TokenType.KW_VOLATILE)) {
            if (f.owner() == BuiltinTypes.TARGET_PLATFORM) {
                return resolveTargetPlatformField(f.name(), model.layout().platform());
            }
            return model.findConstValue(f).orElse(null);
        }
        if (sym instanceof VariableSymbol v && v.isConst() && !v.modifiers().contains(TokenType.KW_VOLATILE)) {
            Optional<ConstValue> found = model.findConstValue(v);
            if (found.isPresent()) {
                return found.get();
            }
            return model.getConstStringValue(v).map(StringVal::new).orElse(null);
        }
        return null;
    }

    private static ConstValue evalMemberAccess(MemberAccessExpression mem, SemanticModel model) {
        if (mem.safe()) {
            return null;
        }
        Optional<CompositeSemanticType.EnumVariantInfo> evOpt = model.getResolvedEnumVariant(mem);
        if (evOpt.isPresent()) {
            SemanticType t = model.getExpressionType(mem).map(QualifiedSemanticType::unwrap).orElse(PrimitiveType.INT);
            PrimitiveType backing = (t instanceof CompositeSemanticType comp && comp.isEnum())
                    ? comp.enumBackingType() : PrimitiveType.INT;
            return new IntVal(evOpt.get().value(), backing);
        }
        Optional<FieldSymbol> fieldOpt = model.getResolvedField(mem);
        if (fieldOpt.isPresent()) {
            FieldSymbol field = fieldOpt.get();
            if (field.isStatic() && field.isConst() && !field.modifiers().contains(TokenType.KW_VOLATILE)) {
                if (field.owner() == BuiltinTypes.TARGET_PLATFORM) {
                    return resolveTargetPlatformField(field.name(), model.layout().platform());
                }
                return model.findConstValue(field).orElse(null);
            }
            return null;
        }
        Optional<Symbol> symOpt = model.getSymbol(mem);
        if (symOpt.isPresent() && symOpt.get() instanceof VariableSymbol v
                && v.isConst() && !v.modifiers().contains(TokenType.KW_VOLATILE)) {
            Optional<ConstValue> found = model.findConstValue(v);
            if (found.isPresent()) {
                return found.get();
            }
            return model.getConstStringValue(v).map(StringVal::new).orElse(null);
        }
        return null;
    }

    private static ConstValue evalStringInterpolation(StringInterpolationExpression si, SemanticModel model, int depth) {
        Optional<List<String>> partsOpt = model.getInterpolatedParts(si);
        if (partsOpt.isEmpty()) {
            return null;
        }
        List<String> parts = partsOpt.get();
        List<Expression> exprs = si.expressions();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            sb.append(parts.get(i));
            if (i < exprs.size()) {
                ConstValue ev = eval(exprs.get(i), model, depth);
                if (ev == null) {
                    return null;
                }
                sb.append(formatConstForString(ev));
            }
        }
        return new StringVal(sb.toString());
    }

    private static String formatConstForString(ConstValue v) {
        return switch (v) {
            case BoolVal(boolean b) -> Boolean.toString(b);
            case IntVal(BigInteger n, PrimitiveType _) -> n.toString();
            case CharVal(int cp) -> new String(Character.toChars(cp));
            case StringVal(String s) -> s;
            case FloatVal fv -> {
                if (fv.isNaN()) yield "NaN";
                if (fv.isPosInf()) yield "Infinity";
                if (fv.isNegInf()) yield "-Infinity";
                yield Double.toString(fv.toDouble());
            }
        };
    }

    private static ConstValue coerceToPrimitive(ConstValue raw, PrimitiveType target) {
        if (target.isBoolean()) {
            return (raw instanceof BoolVal) ? raw : null;
        }
        if (target.isChar()) {
            return switch (raw) {
                case CharVal cv -> cv;
                case IntVal(BigInteger n, PrimitiveType _) -> new CharVal(n.intValue());
                default -> null;
            };
        }
        if (target.isInteger()) {
            return switch (raw) {
                case IntVal(BigInteger n, PrimitiveType _) -> new IntVal(maskInteger(n, target), target);
                case CharVal(int cp) -> new IntVal(maskInteger(BigInteger.valueOf(cp), target), target);
                case FloatVal fv -> fv.isNaN() || fv.isPosInf() || fv.isNegInf()
                        ? null : new IntVal(maskInteger(BigInteger.valueOf((long) fv.toDouble()), target), target);
                default -> null;
            };
        }
        if (target.isFloating()) {
            return switch (raw) {
                case FloatVal fv -> {
                    if (fv.type() == target) yield fv;
                    if (fv.isNaN()) yield FloatVal.nan(target);
                    if (fv.isPosInf()) yield FloatVal.posInf(target);
                    if (fv.isNegInf()) yield FloatVal.negInf(target);
                    yield encodeDoubleToFloatVal(fv.toDouble(), target);
                }
                case IntVal iv -> intToFloat(iv, target);
                default -> null;
            };
        }
        return null;
    }

    private static FloatVal intToFloat(ConstValue iv, PrimitiveType target) {
        if (!(iv instanceof IntVal(BigInteger n, PrimitiveType _))) return null;
        IeeeFloatCodec.EncodedFloat enc = IeeeFloatCodec.encode(n.abs().toString(), false, target, n.signum() < 0);
        if (!enc.isFinite()) {
            return n.signum() < 0 ? FloatVal.negInf(target) : FloatVal.posInf(target);
        }
        return FloatVal.finite(enc, target);
    }

    private static FloatVal encodeDoubleToFloatVal(double d, PrimitiveType target) {
        if (Double.isNaN(d)) return FloatVal.nan(target);
        if (Double.isInfinite(d)) return d < 0 ? FloatVal.negInf(target) : FloatVal.posInf(target);
        boolean neg = Double.doubleToRawLongBits(d) < 0;
        IeeeFloatCodec.EncodedFloat enc = IeeeFloatCodec.encode(Double.toHexString(Math.abs(d)), true, target, neg);
        if (!enc.isFinite()) {
            return neg ? FloatVal.negInf(target) : FloatVal.posInf(target);
        }
        return FloatVal.finite(enc, target);
    }

    private static BigInteger maskInteger(BigInteger v, PrimitiveType pt) {
        int bits = (int) (pt.sizeBytes() * 8L);
        BigInteger mask = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE);
        BigInteger masked = v.and(mask);
        if (pt.isSignedInteger() && masked.testBit(bits - 1)) {
            return masked.subtract(BigInteger.ONE.shiftLeft(bits));
        }
        return masked;
    }
}
