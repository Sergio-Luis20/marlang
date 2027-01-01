package com.mar.compiler.codegen.llvm;

import com.mar.compiler.TokenType;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.semantic.model.*;
import com.mar.compiler.semantic.symbol.*;
import com.mar.compiler.semantic.type.*;
import java.util.*;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;

/**
 * Emits LLVM IR for logical/arithmetic/comparison operators, polymorphic/reference casts, and numeric/type conversions.
 */
final class LlvmOperatorCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;
    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmOperatorCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
        this.module = cg.module;
        this.runtime = cg.runtime;
    }

    LlvmValue emitShortCircuitLogical(BinaryExpression expr, boolean isAnd, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        LlvmValue lhs = cg.eval(expr.left(), ctx);
        String startBlock = fn.currentBlock();
        String rhsLbl = fn.nextLabel(isAnd ? "and.rhs" : "or.rhs");
        String mergeLbl = fn.nextLabel(isAnd ? "and.end" : "or.end");

        if (isAnd) {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + rhsLbl + ", label %" + mergeLbl);
        } else {
            fn.emitTerminator("br i1 " + lhs.operand() + ", label %" + mergeLbl + ", label %" + rhsLbl);
        }

        fn.startBlock(rhsLbl);
        LlvmValue rhs = cg.eval(expr.right(), ctx);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp(isAnd ? "and" : "or");
        String shortVal = isAnd ? "false" : "true";
        fn.emit(phi + " = phi i1 [ " + shortVal + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue("i1", phi, PrimitiveType.BOOLEAN);
    }

    LlvmValue emitNullCoalescing(BinaryExpression expr, CodegenContext ctx) {
        FunctionBuilder fn = ctx.fn();
        SemanticType resultType = cg.exprType(expr);
        String resLlvm = LlvmTypeMapper.map(resultType);
        LlvmValue rawLhs = cg.eval(expr.left(), ctx);

        if (rawLhs.semanticType() instanceof OptionalSemanticType(SemanticType leftInner)
                && !(resultType instanceof OptionalSemanticType)) {
            String isNull = cg.emitIsNull(rawLhs, fn);
            String someLbl = fn.nextLabel("coalesce.some");
            String rhsLbl = fn.nextLabel("coalesce.rhs");
            String mergeLbl = fn.nextLabel("coalesce.end");
            fn.emitTerminator("br i1 " + isNull + ", label %" + rhsLbl + ", label %" + someLbl);

            fn.startBlock(someLbl);
            String rawInner = fn.nextTemp("coalesce.v");
            fn.emit(rawInner + " = extractvalue " + rawLhs.llvmType() + " " + rawLhs.operand() + ", 1");
            LlvmValue unwrapped = convertValue(new LlvmValue(LlvmTypeMapper.map(leftInner), rawInner, leftInner), resultType, fn);
            String someEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + mergeLbl);

            fn.startBlock(rhsLbl);
            LlvmValue rhs = convertValue(cg.eval(expr.right(), ctx), resultType, fn);
            String rhsEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + mergeLbl);

            fn.startBlock(mergeLbl);
            String phi = fn.nextTemp("coalesce");
            fn.emit(phi + " = phi " + resLlvm + " [ " + unwrapped.operand() + ", %" + someEnd + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
            return new LlvmValue(resLlvm, phi, resultType);
        }

        LlvmValue lhs = convertValue(rawLhs, resultType, fn);
        String startBlock = fn.currentBlock();
        String isNull = cg.emitIsNull(lhs, fn);
        String rhsLbl = fn.nextLabel("coalesce.rhs");
        String mergeLbl = fn.nextLabel("coalesce.end");

        fn.emitTerminator("br i1 " + isNull + ", label %" + rhsLbl + ", label %" + mergeLbl);

        fn.startBlock(rhsLbl);
        LlvmValue rhs = convertValue(cg.eval(expr.right(), ctx), resultType, fn);
        String rhsEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + mergeLbl);

        fn.startBlock(mergeLbl);
        String phi = fn.nextTemp("coalesce");
        fn.emit(phi + " = phi " + resLlvm + " [ " + lhs.operand() + ", %" + startBlock + " ], [ " + rhs.operand() + ", %" + rhsEnd + " ]");
        return new LlvmValue(resLlvm, phi, resultType);
    }

    LlvmValue emitBinaryOp(
            TokenType op,
            LlvmValue left,
            LlvmValue right,
            SemanticType resultType,
            FunctionBuilder fn
    ) {
        if (op == TokenType.PLUS && resultType == StringSemanticType.INSTANCE) {
            boolean leftOwned = cg.isRuntimeToStringType(left.semanticType());
            boolean rightOwned = cg.isRuntimeToStringType(right.semanticType());
            LlvmValue leftStr = left.semanticType() == StringSemanticType.INSTANCE ? left : cg.builtInGen.emitToString(left, fn);
            LlvmValue rightStr = right.semanticType() == StringSemanticType.INSTANCE ? right : cg.builtInGen.emitToString(right, fn);
            LlvmValue res = cg.concatStringValues(leftStr, rightStr, fn);
            if (leftOwned) cg.arcGen.emitReleaseValue(leftStr, fn);
            if (rightOwned) cg.arcGen.emitReleaseValue(rightStr, fn);
            return res;
        }

        if (op == TokenType.PLUS && left.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.PLUS && right.semanticType() instanceof PointerSemanticType ptr) {
            LlvmValue idx = convertValue(left, PrimitiveType.LONG, fn);
            String res = fn.nextTemp("padd");
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + right.operand() + ", i64 " + idx.operand());
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType ptr && right.semanticType().isInteger()) {
            LlvmValue idx = convertValue(right, PrimitiveType.LONG, fn);
            String neg = fn.nextTemp("negidx");
            String res = fn.nextTemp("psub");
            fn.emit(neg + " = sub i64 0, " + idx.operand());
            fn.emit(res + " = getelementptr " + LlvmTypeMapper.map(ptr.pointee()) + ", ptr " + left.operand() + ", i64 " + neg);
            return new LlvmValue("ptr", res, ptr);
        }
        if (op == TokenType.DASH && left.semanticType() instanceof PointerSemanticType(SemanticType pointee) && right.semanticType() instanceof PointerSemanticType) {
            long elemSize = model.layout().sizeOf(pointee).orElseThrow();
            String li = fn.nextTemp("p1");
            String ri = fn.nextTemp("p2");
            String diff = fn.nextTemp("pdiff");
            String scaled = fn.nextTemp("pscaled");
            fn.emit(li + " = ptrtoint ptr " + left.operand() + " to i64");
            fn.emit(ri + " = ptrtoint ptr " + right.operand() + " to i64");
            fn.emit(diff + " = sub i64 " + li + ", " + ri);
            fn.emit(scaled + " = sdiv exact i64 " + diff + ", " + elemSize);
            return new LlvmValue("i64", scaled, PrimitiveType.LONG);
        }

        if (op == TokenType.STRICT_EQ || op == TokenType.STRICT_DIFF) {
            String pred = (op == TokenType.STRICT_DIFF) ? "ne" : "eq";
            String lp = cg.extractNullablePtr(left, fn);
            String rp = cg.extractNullablePtr(right, fn);
            String res = fn.nextTemp("ideq");
            fn.emit(res + " = icmp " + pred + " ptr " + lp + ", " + rp);
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }
        if (op == TokenType.EQ || op == TokenType.DIFF) {
            return emitEqualityComparison(left, right, op == TokenType.DIFF, fn);
        }
        if (op == TokenType.LT || op == TokenType.LE || op == TokenType.GT || op == TokenType.GE) {
            return emitRelationalComparison(op, left, right, fn);
        }
        if (op == TokenType.BIT_LSHIFT || op == TokenType.BIT_RSHIFT) {
            LlvmValue lConv = convertValue(left, resultType, fn);
            LlvmValue rConv = convertValue(right, resultType, fn);
            String inst = op == TokenType.BIT_LSHIFT ? "shl"
                    : (resultType.isSignedInteger() ? "ashr" : "lshr");
            String res = fn.nextTemp("sh");
            fn.emit(res + " = " + inst + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
            return new LlvmValue(lConv.llvmType(), res, resultType);
        }

        LlvmValue lConv = convertValue(left, resultType, fn);
        LlvmValue rConv = convertValue(right, resultType, fn);
        if (resultType == PrimitiveType.DECIMAL) {
            String helper = switch (op) {
                case PLUS -> { runtime.requireF128Add(); yield LlvmRuntimeEmitter.F128_ADD_FN; }
                case DASH -> { runtime.requireF128Sub(); yield LlvmRuntimeEmitter.F128_SUB_FN; }
                case STAR -> { runtime.requireF128Mul(); yield LlvmRuntimeEmitter.F128_MUL_FN; }
                case SLASH -> { runtime.requireF128Div(); yield LlvmRuntimeEmitter.F128_DIV_FN; }
                case PERCENT -> { runtime.requireF128Rem(); yield LlvmRuntimeEmitter.F128_REM_FN; }
                default -> throw new UnsupportedOperationException("Unsupported binary operator for decimal: " + op);
            };
            String res = fn.nextTemp("qbin");
            fn.emit(res + " = call fp128 @" + helper + "(fp128 " + lConv.operand() + ", fp128 " + rConv.operand() + ")");
            return new LlvmValue("fp128", res, resultType);
        }
        if ((resultType == PrimitiveType.CENT || resultType == PrimitiveType.UCENT)
                && (op == TokenType.SLASH || op == TokenType.PERCENT)) {
            boolean signed128 = (resultType == PrimitiveType.CENT);
            String helper;
            if (op == TokenType.SLASH) {
                if (signed128) {
                    runtime.requireI128Sdiv();
                    helper = LlvmRuntimeEmitter.I128_SDIV_FN;
                } else {
                    runtime.requireI128Udiv();
                    helper = LlvmRuntimeEmitter.I128_UDIV_FN;
                }
            } else {
                if (signed128) {
                    runtime.requireI128Srem();
                    helper = LlvmRuntimeEmitter.I128_SREM_FN;
                } else {
                    runtime.requireI128Urem();
                    helper = LlvmRuntimeEmitter.I128_UREM_FN;
                }
            }
            String res = fn.nextTemp("i128div");
            fn.emit(res + " = call i128 @" + helper + "(i128 " + lConv.operand() + ", i128 " + rConv.operand() + ")");
            return new LlvmValue("i128", res, resultType);
        }
        boolean isFloat = resultType.isFloating();
        boolean isSigned = resultType.isSignedInteger();

        String inst = switch (op) {
            case PLUS -> isFloat ? "fadd" : "add";
            case DASH -> isFloat ? "fsub" : "sub";
            case STAR -> isFloat ? "fmul" : "mul";
            case SLASH -> isFloat ? "fdiv" : (isSigned ? "sdiv" : "udiv");
            case PERCENT -> isFloat ? "frem" : (isSigned ? "srem" : "urem");
            case AMPERSAND -> "and";
            case BAR -> "or";
            case XOR -> "xor";
            default -> throw new UnsupportedOperationException("Unsupported binary operator: " + op);
        };

        String res = fn.nextTemp("bin");
        fn.emit(res + " = " + inst + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        return new LlvmValue(lConv.llvmType(), res, resultType);
    }

    private static boolean isDummyType(SemanticType type) {
        return type instanceof DummySemanticType
                || (type instanceof CompositeSemanticType c && c.isDummy());
    }

    LlvmValue emitEqualityComparison(LlvmValue left, LlvmValue right, boolean negate, FunctionBuilder fn) {
        // Optional T? equality (opt == null, opt1 == opt2, opt == val, val == opt)
        if (left.semanticType() instanceof OptionalSemanticType || right.semanticType() instanceof OptionalSemanticType) {
            return emitOptionalEquality(left, right, negate, fn);
        }

        // First-class 'type' equality (pointer fast-path + canonical name fallback across modules)
        if (left.semanticType() == TypeSemanticType.INSTANCE && right.semanticType() == TypeSemanticType.INSTANCE) {
            runtime.requireTypeRuntime();
            String eq = fn.nextTemp("teq");
            fn.emit(eq + " = call i1 @" + LlvmRuntimeEmitter.TYPE_EQ_FN + "(ptr " + left.operand() + ", ptr " + right.operand() + ")");
            return cg.negateBooleanIfNeeded(eq, negate, "tne", fn);
        }

        // Structural equality for static and dynamic dummies
        if (isDummyType(left.semanticType()) && isDummyType(right.semanticType())) {
            runtime.requireDummyEquals();
            String eq = fn.nextTemp("deq");
            fn.emit(eq + " = call i1 @" + LlvmRuntimeEmitter.DUMMY_EQUALS_FN
                    + "(ptr " + left.operand() + ", ptr " + right.operand() + ")");
            return cg.negateBooleanIfNeeded(eq, negate, "dne", fn);
        }

        // OO reference types (class, interface, object)
        if (left.semanticType() instanceof CompositeSemanticType lc && lc.isClass()
                && right.semanticType() instanceof CompositeSemanticType rc && rc.isClass()) {
            Optional<FunctionSymbol> customEq = findCustomClassEquals(lc, rc);
            if (customEq.isPresent()) {
                return emitNullSafeClassEquals(lc, customEq.get(), left, right, negate, fn);
            }
            String pred = negate ? "ne" : "eq";
            String res = fn.nextTemp("clseq");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        // Value composites (struct / union / enum)
        if (left.semanticType() instanceof CompositeSemanticType comp && comp.isValueType()
                && right.semanticType().equals(comp)) {
            if (comp.isEnum()) {
                String res = fn.nextTemp("eeq");
                fn.emit(res + " = icmp " + (negate ? "ne " : "eq ")
                        + left.llvmType() + " " + left.operand() + ", " + right.operand());
                return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            Optional<FunctionSymbol> customEq = comp.findExactInstanceMethod("equals", List.of(comp))
                    .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
            if (customEq.isPresent()) {
                String slot = cg.spillToTempSlot(left, fn);
                FunctionSymbol target = customEq.get();
                cg.ensureFunctionDeclared(target);
                String eq = fn.nextTemp("ceq");
                fn.emit(eq + " = call i1 @" + NameMangler.mangleFunction(target, model) + "(ptr " + slot + ", " + right.typed() + ")");
                return cg.negateBooleanIfNeeded(eq, negate, "cne", fn);
            }
            if (comp.isUnion()) {
                runtime.declareMemcmp();
                String lSlot = cg.spillToTempSlot(left, fn);
                String rSlot = cg.spillToTempSlot(right, fn);
                String cmp = fn.nextTemp("ucmp");
                String res = fn.nextTemp("ueq");
                fn.emit(cmp + " = call i32 @memcmp(ptr " + lSlot + ", ptr " + rSlot + ", i64 " + comp.sizeBytes() + ")");
                fn.emit(res + " = icmp " + (negate ? "ne" : "eq") + " i32 " + cmp + ", 0");
                return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
            }
            List<FieldSymbol> fields = comp.instanceFields();
            if (fields.isEmpty()) {
                return new LlvmValue("i1", negate ? "false" : "true", PrimitiveType.BOOLEAN);
            }
            String acc = null;
            for (FieldSymbol field : fields) {
                String fLlvm = LlvmTypeMapper.map(field.type());
                String lf = fn.nextTemp("lf");
                String rf = fn.nextTemp("rf");
                fn.emit(lf + " = extractvalue " + comp.llvmTypeName() + " " + left.operand() + ", " + field.fieldIndex());
                fn.emit(rf + " = extractvalue " + comp.llvmTypeName() + " " + right.operand() + ", " + field.fieldIndex());
                boolean isWeakF = field.modifiers().contains(TokenType.KW_WEAK);
                LlvmValue lVal = new LlvmValue(fLlvm, lf, field.type());
                LlvmValue rVal = new LlvmValue(fLlvm, rf, field.type());
                if (isWeakF) {
                    lVal = cg.arcGen.emitWeakLockValue(lVal, false, fn);
                    rVal = cg.arcGen.emitWeakLockValue(rVal, false, fn);
                }
                LlvmValue feq = emitEqualityComparison(lVal, rVal, false, fn);
                if (isWeakF) {
                    cg.arcGen.emitReleaseValue(lVal, fn);
                    cg.arcGen.emitReleaseValue(rVal, fn);
                }
                if (acc == null) {
                    acc = feq.operand();
                } else {
                    String combined = fn.nextTemp("seq");
                    fn.emit(combined + " = and i1 " + acc + ", " + feq.operand());
                    acc = combined;
                }
            }
            return cg.negateBooleanIfNeeded(acc, negate, "sne", fn);
        }

        if (left.semanticType() == StringSemanticType.INSTANCE && right.semanticType() == StringSemanticType.INSTANCE) {
            runtime.requireStrEq();
            String eq = fn.nextTemp("streq");
            fn.emit(eq + " = call i1 @" + LlvmRuntimeEmitter.STR_EQ_FN + "(" + left.typed() + ", " + right.typed() + ")");
            return cg.negateBooleanIfNeeded(eq, negate, "strne", fn);
        }

        if (left.semanticType() instanceof RectangularArraySemanticType lr
                && right.semanticType() instanceof RectangularArraySemanticType rr
                && lr.rank() == rr.rank()) {
            String rLlvm = LlvmTypeMapper.map(lr);
            String lp = fn.nextTemp("rlp"), rp = fn.nextTemp("rrp");
            String acc = fn.nextTemp("rpeq");
            fn.emit(lp + " = extractvalue " + rLlvm + " " + left.operand() + ", 0");
            fn.emit(rp + " = extractvalue " + rLlvm + " " + right.operand() + ", 0");
            fn.emit(acc + " = icmp eq ptr " + lp + ", " + rp);
            for (int d = 0; d < lr.rank(); d++) {
                String ld = fn.nextTemp("rld" + d), rd = fn.nextTemp("rrd" + d);
                String deq = fn.nextTemp("rdeq" + d), nextAcc = fn.nextTemp("racc" + d);
                fn.emit(ld + " = extractvalue " + rLlvm + " " + left.operand() + ", 1, " + d);
                fn.emit(rd + " = extractvalue " + rLlvm + " " + right.operand() + ", 1, " + d);
                fn.emit(deq + " = icmp eq i64 " + ld + ", " + rd);
                fn.emit(nextAcc + " = and i1 " + acc + ", " + deq);
                acc = nextAcc;
            }
            return cg.negateBooleanIfNeeded(acc, negate, "rne", fn);
        }
        if (left.semanticType() instanceof SliceSemanticType && right.semanticType() instanceof SliceSemanticType) {
            String lp = fn.nextTemp("lp"), ll = fn.nextTemp("ll");
            String rp = fn.nextTemp("rp"), rl = fn.nextTemp("rl");
            String peq = fn.nextTemp("peq"), leq = fn.nextTemp("leq"), both = fn.nextTemp("seq");
            fn.emit(lp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(ll + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rp + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(rl + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(peq + " = icmp eq ptr " + lp + ", " + rp);
            fn.emit(leq + " = icmp eq i64 " + ll + ", " + rl);
            fn.emit(both + " = and i1 " + peq + ", " + leq);
            return cg.negateBooleanIfNeeded(both, negate, "sne", fn);
        }

        if (left.semanticType() instanceof SliceViewSemanticType && right.semanticType() instanceof SliceViewSemanticType) {
            String lp = fn.nextTemp("lp"), ll = fn.nextTemp("ll");
            String rp = fn.nextTemp("rp"), rl = fn.nextTemp("rl");
            String peq = fn.nextTemp("peq"), leq = fn.nextTemp("leq"), both = fn.nextTemp("sveq");
            fn.emit(lp + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(ll + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rp + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(rl + " = extractvalue " + LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(peq + " = icmp eq ptr " + lp + ", " + rp);
            fn.emit(leq + " = icmp eq i64 " + ll + ", " + rl);
            fn.emit(both + " = and i1 " + peq + ", " + leq);
            return cg.negateBooleanIfNeeded(both, negate, "svne", fn);
        }

        if (left.semanticType() instanceof FixedArraySemanticType fa && right.semanticType().equals(fa)) {
            if (fa.length() == 0) {
                return new LlvmValue("i1", negate ? "false" : "true", PrimitiveType.BOOLEAN);
            }
            String arrLlvm = LlvmTypeMapper.map(fa);
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            String lSlot = fn.emitEntryAlloca(arrLlvm, "fa.l");
            String rSlot = fn.emitEntryAlloca(arrLlvm, "fa.r");
            String idxSlot = fn.emitEntryAlloca("i64", "fa.i");
            fn.emit("store " + arrLlvm + " " + left.operand() + ", ptr " + lSlot);
            fn.emit("store " + arrLlvm + " " + right.operand() + ", ptr " + rSlot);
            fn.emit("store i64 0, ptr " + idxSlot);

            String condLbl = fn.nextLabel("faeq.c");
            String bodyLbl = fn.nextLabel("faeq.b");
            String stepLbl = fn.nextLabel("faeq.s");
            String diffLbl = fn.nextLabel("faeq.f");
            String doneLbl = fn.nextLabel("faeq.d");
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String lp = fn.nextTemp("lp");
            String rp = fn.nextTemp("rp");
            fn.emit(lp + " = getelementptr " + elemLlvm + ", ptr " + lSlot + ", i64 " + i);
            fn.emit(rp + " = getelementptr " + elemLlvm + ", ptr " + rSlot + ", i64 " + i);
            LlvmValue lv = cg.loadSlot(lp, fa.elementType(), "lv", fn);
            LlvmValue rv = cg.loadSlot(rp, fa.elementType(), "rv", fn);
            LlvmValue eq = emitEqualityComparison(lv, rv, false, fn);
            fn.emitTerminator("br i1 " + eq.operand() + ", label %" + stepLbl + ", label %" + diffLbl);

            fn.startBlock(stepLbl);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(diffLbl);
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("faeq");
            fn.emit(phi + " = phi i1 [ true, %" + condLbl + " ], [ false, %" + diffLbl + " ]");
            return cg.negateBooleanIfNeeded(phi, negate, "fane", fn);
        }

        if (TypeCompatibility.isDelegateType(left.semanticType())
                && TypeCompatibility.isDelegateType(right.semanticType())) {
            String lf = fn.nextTemp("dlf"), le = fn.nextTemp("dle");
            String rf = fn.nextTemp("drf"), re = fn.nextTemp("dre");
            String feq = fn.nextTemp("dfeq"), eeq = fn.nextTemp("deeq"), both = fn.nextTemp("deq");
            fn.emit(lf + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + left.operand() + ", 0");
            fn.emit(le + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + left.operand() + ", 1");
            fn.emit(rf + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + right.operand() + ", 0");
            fn.emit(re + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + right.operand() + ", 1");
            fn.emit(feq + " = icmp eq ptr " + lf + ", " + rf);
            fn.emit(eeq + " = icmp eq ptr " + le + ", " + re);
            fn.emit(both + " = and i1 " + feq + ", " + eeq);
            return cg.negateBooleanIfNeeded(both, negate, "dne", fn);
        }
        if (left.semanticType() instanceof ManagedRefSemanticType(SemanticType target)
                && right.semanticType() instanceof ManagedRefSemanticType(SemanticType target1)) {
            String aNullLbl = fn.nextLabel("refeq.anull");
            String aNonNullLbl = fn.nextLabel("refeq.anonnull");
            String derefLbl = fn.nextLabel("refeq.deref");
            String doneLbl = fn.nextLabel("refeq.done");

            String aIsNull = fn.nextTemp("a.isnull");
            fn.emit(aIsNull + " = icmp eq ptr " + left.operand() + ", null");
            fn.emitTerminator("br i1 " + aIsNull + ", label %" + aNullLbl + ", label %" + aNonNullLbl);

            fn.startBlock(aNullLbl);
            String bIsNull1 = fn.nextTemp("b.isnull1");
            fn.emit(bIsNull1 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(aNonNullLbl);
            String bIsNull2 = fn.nextTemp("b.isnull2");
            fn.emit(bIsNull2 + " = icmp eq ptr " + right.operand() + ", null");
            fn.emitTerminator("br i1 " + bIsNull2 + ", label %" + doneLbl + ", label %" + derefLbl);

            fn.startBlock(derefLbl);
            LlvmValue av = cg.loadSlot(left.operand(), target, "a.val", fn);
            LlvmValue bv = cg.loadSlot(right.operand(), target1, "b.val", fn);
            LlvmValue eqVal = emitEqualityComparison(av, bv, false, fn);
            String derefEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("refeq");
            fn.emit(phi + " = phi i1 [ " + bIsNull1 + ", %" + aNullLbl + " ], [ false, %"
                    + aNonNullLbl + " ], [ " + eqVal.operand() + ", %" + derefEnd + " ]");
            return cg.negateBooleanIfNeeded(phi, negate, "refne", fn);
        }

        if (left.semanticType() == DynamicValueType.INSTANCE && right.semanticType() == NullType.INSTANCE) {
            return cg.negateBooleanIfNeeded(cg.emitIsNull(left, fn), negate, "dne", fn);
        }
        if (right.semanticType() == DynamicValueType.INSTANCE && left.semanticType() == NullType.INSTANCE) {
            return cg.negateBooleanIfNeeded(cg.emitIsNull(right, fn), negate, "dne", fn);
        }
        if (left.semanticType().isNullable() || right.semanticType().isNullable()) {
            String pred = negate ? "ne" : "eq";
            String lp = cg.extractNullablePtr(left, fn);
            String rp = cg.extractNullablePtr(right, fn);
            String res = fn.nextTemp("peq");
            fn.emit(res + " = icmp " + pred + " ptr " + lp + ", " + rp);
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        if (isMixedSignedUnsigned(left.semanticType(), right.semanticType())) {
            return emitMixedSignedUnsignedComparison(negate ? TokenType.DIFF : TokenType.EQ, left, right, fn);
        }

        SemanticType common = cg.resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");
        if (common == PrimitiveType.DECIMAL) {
            runtime.requireF128Cmp();
            String ord = fn.nextTemp("qcmp");
            fn.emit(ord + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + lConv.operand() + ", fp128 " + rConv.operand() + ")");
            fn.emit(res + " = icmp " + (negate ? "ne " : "eq ") + "i32 " + ord + ", 0");
        } else if (common.isFloating()) {
            fn.emit(res + " = fcmp " + (negate ? "one " : "oeq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            fn.emit(res + " = icmp " + (negate ? "ne " : "eq ") + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitOptionalEquality(LlvmValue left, LlvmValue right, boolean negate, FunctionBuilder fn) {
        if (left.semanticType() instanceof OptionalSemanticType && right.semanticType() == NullType.INSTANCE) {
            String isNull = cg.emitIsNull(left, fn);
            return cg.negateBooleanIfNeeded(isNull, negate, "optne", fn);
        }
        if (right.semanticType() instanceof OptionalSemanticType && left.semanticType() == NullType.INSTANCE) {
            String isNull = cg.emitIsNull(right, fn);
            return cg.negateBooleanIfNeeded(isNull, negate, "optne", fn);
        }
        if (left.semanticType() instanceof OptionalSemanticType(SemanticType lInner)
                && right.semanticType() instanceof OptionalSemanticType(SemanticType rInner)) {
            String lhv = fn.nextTemp("ol.hv");
            String rhv = fn.nextTemp("or.hv");
            String bothSame = fn.nextTemp("o.same");
            String bothPresent = fn.nextTemp("o.both");
            String cmpLbl = fn.nextLabel("oeq.cmp");
            String doneLbl = fn.nextLabel("oeq.done");
            String startBlk = fn.currentBlock();
            fn.emit(lhv + " = extractvalue " + left.llvmType() + " " + left.operand() + ", 0");
            fn.emit(rhv + " = extractvalue " + right.llvmType() + " " + right.operand() + ", 0");
            fn.emit(bothSame + " = icmp eq i1 " + lhv + ", " + rhv);
            fn.emit(bothPresent + " = and i1 " + lhv + ", " + rhv);
            fn.emitTerminator("br i1 " + bothPresent + ", label %" + cmpLbl + ", label %" + doneLbl);

            fn.startBlock(cmpLbl);
            String lv = fn.nextTemp("ol.v");
            String rv = fn.nextTemp("or.v");
            fn.emit(lv + " = extractvalue " + left.llvmType() + " " + left.operand() + ", 1");
            fn.emit(rv + " = extractvalue " + right.llvmType() + " " + right.operand() + ", 1");
            LlvmValue innerEq = emitEqualityComparison(
                    new LlvmValue(LlvmTypeMapper.map(lInner), lv, lInner),
                    new LlvmValue(LlvmTypeMapper.map(rInner), rv, rInner),
                    false, fn
            );
            String cmpEnd = fn.currentBlock();
            fn.emitTerminator("br label %" + doneLbl);

            fn.startBlock(doneLbl);
            String phi = fn.nextTemp("oeq");
            fn.emit(phi + " = phi i1 [ " + bothSame + ", %" + startBlk + " ], [ " + innerEq.operand() + ", %" + cmpEnd + " ]");
            return cg.negateBooleanIfNeeded(phi, negate, "one", fn);
        }
        LlvmValue optSide = (left.semanticType() instanceof OptionalSemanticType) ? left : right;
        LlvmValue valSide = (left.semanticType() instanceof OptionalSemanticType) ? right : left;
        SemanticType optInner = ((OptionalSemanticType) optSide.semanticType()).innerType();
        String hv = fn.nextTemp("ov.hv");
        String cmpLbl = fn.nextLabel("oveq.cmp");
        String doneLbl = fn.nextLabel("oveq.done");
        String startBlk = fn.currentBlock();
        fn.emit(hv + " = extractvalue " + optSide.llvmType() + " " + optSide.operand() + ", 0");
        fn.emitTerminator("br i1 " + hv + ", label %" + cmpLbl + ", label %" + doneLbl);

        fn.startBlock(cmpLbl);
        String ov = fn.nextTemp("ov.v");
        fn.emit(ov + " = extractvalue " + optSide.llvmType() + " " + optSide.operand() + ", 1");
        LlvmValue innerEq = emitEqualityComparison(
                new LlvmValue(LlvmTypeMapper.map(optInner), ov, optInner),
                valSide,
                false, fn
        );
        String cmpEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String phi = fn.nextTemp("oveq");
        fn.emit(phi + " = phi i1 [ false, %" + startBlk + " ], [ " + innerEq.operand() + ", %" + cmpEnd + " ]");
        return cg.negateBooleanIfNeeded(phi, negate, "ovne", fn);
    }

    private Optional<FunctionSymbol> findCustomClassEquals(CompositeSemanticType left, CompositeSemanticType right) {
        if (left.equals(right)) {
            Optional<FunctionSymbol> exact = left.findExactInstanceMethod("equals", List.of(left))
                    .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
            if (exact.isPresent()) {
                return exact;
            }
        }
        return left.findExactInstanceMethod("equals", List.of(ObjectSemanticType.INSTANCE))
                .filter(m -> m.signature().returnType() == PrimitiveType.BOOLEAN);
    }

    private LlvmValue emitNullSafeClassEquals(
            CompositeSemanticType leftClass,
            FunctionSymbol eqMethod,
            LlvmValue left,
            LlvmValue right,
            boolean negate,
            FunctionBuilder fn
    ) {
        String aNullLbl = fn.nextLabel("clseq.anull");
        String aNonNullLbl = fn.nextLabel("clseq.anonnull");
        String callLbl = fn.nextLabel("clseq.call");
        String doneLbl = fn.nextLabel("clseq.done");

        String aIsNull = fn.nextTemp("a.isnull");
        fn.emit(aIsNull + " = icmp eq ptr " + left.operand() + ", null");
        fn.emitTerminator("br i1 " + aIsNull + ", label %" + aNullLbl + ", label %" + aNonNullLbl);

        fn.startBlock(aNullLbl);
        String bIsNull1 = fn.nextTemp("b.isnull1");
        fn.emit(bIsNull1 + " = icmp eq ptr " + right.operand() + ", null");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(aNonNullLbl);
        String bIsNull2 = fn.nextTemp("b.isnull2");
        fn.emit(bIsNull2 + " = icmp eq ptr " + right.operand() + ", null");
        fn.emitTerminator("br i1 " + bIsNull2 + ", label %" + doneLbl + ", label %" + callLbl);

        fn.startBlock(callLbl);
        LlvmValue eqRes = cg.emitClassMethodCall(leftClass, eqMethod, left.operand(), List.of(right), null, fn);
        String callEnd = fn.currentBlock();
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String phi = fn.nextTemp("clseq");
        fn.emit(phi + " = phi i1 [ " + bIsNull1 + ", %" + aNullLbl + " ], [ false, %"
                + aNonNullLbl + " ], [ " + eqRes.operand() + ", %" + callEnd + " ]");
        return cg.negateBooleanIfNeeded(phi, negate, "clsne", fn);
    }

    private LlvmValue emitRelationalComparison(TokenType op, LlvmValue left, LlvmValue right, FunctionBuilder fn) {
        if (left.semanticType() instanceof PointerSemanticType) {
            String pred = switch (op) {
                case LT -> "ult";
                case LE -> "ule";
                case GT -> "ugt";
                case GE -> "uge";
                default -> throw new IllegalStateException();
            };
            String res = fn.nextTemp("pcmp");
            fn.emit(res + " = icmp " + pred + " ptr " + left.operand() + ", " + right.operand());
            return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
        }

        if (isMixedSignedUnsigned(left.semanticType(), right.semanticType())) {
            return emitMixedSignedUnsignedComparison(op, left, right, fn);
        }

        SemanticType common = cg.resolveCommonComparisonType(left.semanticType(), right.semanticType());
        LlvmValue lConv = convertValue(left, common, fn);
        LlvmValue rConv = convertValue(right, common, fn);
        String res = fn.nextTemp("cmp");

        if (common == PrimitiveType.DECIMAL) {
            runtime.requireF128Cmp();
            String ord = fn.nextTemp("qcmp");
            fn.emit(ord + " = call i32 @" + LlvmRuntimeEmitter.F128_CMP_FN + "(fp128 " + lConv.operand() + ", fp128 " + rConv.operand() + ")");
            switch (op) {
                case LT -> fn.emit(res + " = icmp eq i32 " + ord + ", -1");
                case LE -> {
                    String le = fn.nextTemp("qle");
                    fn.emit(le + " = icmp sle i32 " + ord + ", 0");
                    fn.emit(res + " = and i1 " + le + ", true");
                }
                case GT -> fn.emit(res + " = icmp eq i32 " + ord + ", 1");
                case GE -> {
                    String ge = fn.nextTemp("qge");
                    String notU = fn.nextTemp("qnu");
                    fn.emit(ge + " = icmp sge i32 " + ord + ", 0");
                    fn.emit(notU + " = icmp ne i32 " + ord + ", 2");
                    fn.emit(res + " = and i1 " + ge + ", " + notU);
                }
                default -> throw new IllegalStateException();
            }
        } else if (common.isFloating()) {
            String pred = switch (op) {
                case LT -> "olt";
                case LE -> "ole";
                case GT -> "ogt";
                case GE -> "oge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = fcmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        } else {
            boolean signed = common.isSignedInteger();
            String pred = switch (op) {
                case LT -> signed ? "slt" : "ult";
                case LE -> signed ? "sle" : "ule";
                case GT -> signed ? "sgt" : "ugt";
                case GE -> signed ? "sge" : "uge";
                default -> throw new IllegalStateException();
            };
            fn.emit(res + " = icmp " + pred + " " + lConv.llvmType() + " " + lConv.operand() + ", " + rConv.operand());
        }
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    private boolean isMixedSignedUnsigned(SemanticType left, SemanticType right) {
        return left instanceof PrimitiveType lp && right instanceof PrimitiveType rp
                && (lp.isInteger() || lp.isChar()) && (rp.isInteger() || rp.isChar())
                && lp.isSignedInteger() != rp.isSignedInteger();
    }

    private LlvmValue emitMixedSignedUnsignedComparison(
            TokenType op,
            LlvmValue left,
            LlvmValue right,
            FunctionBuilder fn
    ) {
        boolean leftSigned = left.semanticType().isSignedInteger();
        LlvmValue signedVal = leftSigned ? left : right;
        LlvmValue unsignedVal = leftSigned ? right : left;
        TokenType normalizedOp = leftSigned ? op : switch (op) {
            case LT -> TokenType.GT;
            case LE -> TokenType.GE;
            case GT -> TokenType.LT;
            case GE -> TokenType.LE;
            case EQ, DIFF -> op;
            default -> throw new IllegalStateException("Unexpected comparison op: " + op);
        };

        int sBits = LlvmTypeMapper.intBitWidth((PrimitiveType) signedVal.semanticType());
        int uBits = LlvmTypeMapper.intBitWidth((PrimitiveType) unsignedVal.semanticType());
        int wideBits = Math.max(sBits, uBits);
        String wideType = "i" + wideBits;

        String isNeg = fn.nextTemp("sneg");
        fn.emit(isNeg + " = icmp slt " + signedVal.typed() + ", 0");

        String sWide = widenInteger(signedVal.operand(), sBits, wideBits, true, fn);
        String uWide = widenInteger(unsignedVal.operand(), uBits, wideBits, false, fn);

        String pred = switch (normalizedOp) {
            case EQ -> "eq";
            case DIFF -> "ne";
            case LT -> "ult";
            case LE -> "ule";
            case GT -> "ugt";
            case GE -> "uge";
            default -> throw new IllegalStateException("Unexpected comparison op: " + normalizedOp);
        };
        boolean resultWhenNeg = (normalizedOp == TokenType.DIFF || normalizedOp == TokenType.LT || normalizedOp == TokenType.LE);

        String magCmp = fn.nextTemp("sucmp");
        String res = fn.nextTemp("sures");
        fn.emit(magCmp + " = icmp " + pred + " " + wideType + " " + sWide + ", " + uWide);
        fn.emit(res + " = select i1 " + isNeg + ", i1 " + resultWhenNeg + ", i1 " + magCmp);
        return new LlvmValue("i1", res, PrimitiveType.BOOLEAN);
    }

    LlvmValue emitPolymorphicOrRefCast(LlvmValue src, SemanticType targetType, FunctionBuilder fn) {
        SemanticType srcType = src.semanticType();
        if (srcType == NullType.INSTANCE) {
            return new LlvmValue(LlvmTypeMapper.map(targetType), LlvmTypeMapper.zeroValue(targetType), targetType);
        }
        if (srcType instanceof OptionalSemanticType || targetType instanceof OptionalSemanticType) {
            return convertValue(src, targetType, fn);
        }
        if (srcType instanceof ManagedRefSemanticType && targetType instanceof ManagedRefSemanticType) {
            return new LlvmValue(LlvmTypeMapper.map(targetType), src.operand(), targetType);
        }
        if (TypeCompatibility.isAssignable(targetType, srcType, null, false)) {
            return convertValue(src, targetType, fn);
        }

        // Downcast to dynamic dummy
        if (targetType instanceof DummySemanticType) {
            runtime.requireOoCheckClassCast();
            runtime.requireDummyTypeInfo();
            String checked = fn.nextTemp("dc");
            fn.emit(checked + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + src.operand() + ", ptr @" + LlvmRuntimeEmitter.DUMMY_TYPEINFO_GLOBAL + ")");
            return new LlvmValue("ptr", checked, DummySemanticType.INSTANCE);
        }

        // Downcast / cross-cast to Class or Static Dummy
        if (targetType instanceof CompositeSemanticType tc && (tc.isClass() || tc.isDummy())) {
            cg.ooMeta.ensureTypeInfoDeclared(tc);
            String targetTi = "@" + NameMangler.mangleTypeInfo(tc);
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoCheckTypeInfo();
                String obj = fn.nextTemp("ic.obj");
                String it = fn.nextTemp("ic.it");
                String isNull = fn.nextTemp("ic.isnull");
                String checkLbl = fn.nextLabel("ic.check");
                String doneLbl = fn.nextLabel("ic.done");
                fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
                fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 1");
                fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + checkLbl);

                fn.startBlock(checkLbl);
                String actualTi = fn.nextTemp("ic.ti");
                fn.emit(actualTi + " = load ptr, ptr " + it);
                fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN + "(ptr " + actualTi + ", ptr " + targetTi + ")");
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                return new LlvmValue("ptr", obj, tc);
            }
            runtime.requireOoCheckClassCast();
            String checked = fn.nextTemp("cc");
            fn.emit(checked + " = call ptr @" + LlvmRuntimeEmitter.OO_CHECK_CLASS_CAST_FN
                    + "(ptr " + src.operand() + ", ptr " + targetTi + ")");
            return new LlvmValue("ptr", checked, tc);
        }

        // Dynamic cast to Interface
        if (targetType instanceof CompositeSemanticType tc && tc.isInterface()) {
            cg.ooMeta.ensureIfaceIdDeclared(tc);
            String ifaceId = "@" + NameMangler.mangleIfaceId(tc);
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoIfaceCast();
                String res = fn.nextTemp("ifcast");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                        + "(" + src.typed() + ", ptr " + ifaceId + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
            runtime.requireOoDynToIface();
            String res = fn.nextTemp("d2i");
            fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                    + "(ptr " + src.operand() + ", ptr " + ifaceId + ")");
            return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
        }

        // Unbox Interface -> Struct / Union value type
        if (targetType instanceof CompositeSemanticType tc && tc.isValueType()
                && srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
            runtime.requireOoCheckTypeInfo();
            cg.ooMeta.ensureTypeInfoDeclared(tc);
            String obj = fn.nextTemp("ub.obj");
            String it = fn.nextTemp("ub.it");
            String isNull = fn.nextTemp("ub.isnull");
            String trapLbl = fn.nextLabel("ub.trap");
            String okLbl = fn.nextLabel("ub.ok");
            fn.emit(obj + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 0");
            fn.emit(it + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + src.operand() + ", 1");
            fn.emit(isNull + " = icmp eq ptr " + obj + ", null");
            fn.emitTerminator("br i1 " + isNull + ", label %" + trapLbl + ", label %" + okLbl);

            fn.startBlock(trapLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot unbox null interface to value type", fn);

            fn.startBlock(okLbl);
            String actualTi = fn.nextTemp("ub.ti");
            fn.emit(actualTi + " = load ptr, ptr " + it);
            fn.emit("call void @" + LlvmRuntimeEmitter.OO_CHECK_TYPEINFO_FN
                    + "(ptr " + actualTi + ", ptr @" + NameMangler.mangleTypeInfo(tc) + ")");
            return cg.loadSlot(obj, tc, "unbox", fn);
        }

        return convertValue(src, targetType, fn);
    }

    LlvmValue convertValue(LlvmValue val, SemanticType targetType, FunctionBuilder fn) {
        SemanticType srcType = val.semanticType();
        if (srcType.equals(targetType)) {
            return val;
        }
        if (srcType instanceof QualifiedSemanticType qs) {
            return convertValue(new LlvmValue(val.llvmType(), val.operand(), qs.innerType()), targetType, fn);
        }
        if (targetType instanceof QualifiedSemanticType qt) {
            LlvmValue conv = convertValue(val, qt.innerType(), fn);
            return new LlvmValue(conv.llvmType(), conv.operand(), targetType);
        }
        if (targetType instanceof OptionalSemanticType(SemanticType tgtInner)) {
            String optLlvm = LlvmTypeMapper.map(targetType);
            if (srcType == NullType.INSTANCE) {
                return new LlvmValue(optLlvm, "zeroinitializer", targetType);
            }
            if (srcType == DynamicValueType.INSTANCE) {
                return cg.dummyGen.emitUnboxDynamicValue(val, targetType, false, fn);
            }
            if (srcType instanceof OptionalSemanticType(SemanticType srcInner)) {
                String hv = fn.nextTemp("oc.hv");
                String someLbl = fn.nextLabel("oc.some");
                String doneLbl = fn.nextLabel("oc.done");
                String startBlk = fn.currentBlock();
                fn.emit(hv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 0");
                fn.emitTerminator("br i1 " + hv + ", label %" + someLbl + ", label %" + doneLbl);

                fn.startBlock(someLbl);
                String raw = fn.nextTemp("oc.raw");
                fn.emit(raw + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
                LlvmValue convInner = convertValue(new LlvmValue(LlvmTypeMapper.map(srcInner), raw, srcInner), tgtInner, fn);
                String w0 = fn.nextTemp("oc.w0"), w1 = fn.nextTemp("oc.w1");
                fn.emit(w0 + " = insertvalue " + optLlvm + " undef, i1 true, 0");
                fn.emit(w1 + " = insertvalue " + optLlvm + " " + w0 + ", " + convInner.typed() + ", 1");
                String someEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("oc.res");
                fn.emit(phi + " = phi " + optLlvm + " [ zeroinitializer, %" + startBlk + " ], [ " + w1 + ", %" + someEnd + " ]");
                return new LlvmValue(optLlvm, phi, targetType);
            }
            LlvmValue convInner = convertValue(val, tgtInner, fn);
            String o0 = fn.nextTemp("opt.0");
            String o1 = fn.nextTemp("opt.1");
            fn.emit(o0 + " = insertvalue " + optLlvm + " undef, i1 true, 0");
            fn.emit(o1 + " = insertvalue " + optLlvm + " " + o0 + ", " + convInner.typed() + ", 1");
            return new LlvmValue(optLlvm, o1, targetType);
        }
        if (srcType instanceof OptionalSemanticType(SemanticType srcInner)) {
            String hv = fn.nextTemp("ou.hv");
            String trapLbl = fn.nextLabel("ou.trap");
            String okLbl = fn.nextLabel("ou.ok");
            fn.emit(hv + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 0");
            fn.emitTerminator("br i1 " + hv + ", label %" + okLbl + ", label %" + trapLbl);

            fn.startBlock(trapLbl);
            runtime.emitThrowBuiltin(BuiltinTypes.NULL_POINTER_EXCEPTION, "Cannot cast empty optional to '" + targetType.displayName() + "'", fn);

            fn.startBlock(okLbl);
            String raw = fn.nextTemp("ou.v");
            fn.emit(raw + " = extractvalue " + val.llvmType() + " " + val.operand() + ", 1");
            return convertValue(new LlvmValue(LlvmTypeMapper.map(srcInner), raw, srcInner), targetType, fn);
        }
        if (targetType instanceof RectangularArraySemanticType && srcType instanceof RectangularArraySemanticType) {
            return new LlvmValue(LlvmTypeMapper.map(targetType), val.operand(), targetType);
        }
        if (targetType instanceof SliceSemanticType && srcType instanceof SliceSemanticType) {
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, val.operand(), targetType);
        }
        if (targetType instanceof SliceViewSemanticType && srcType instanceof SliceViewSemanticType) {
            return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, val.operand(), targetType);
        }
        String dstLlvm = LlvmTypeMapper.map(targetType);
        if (targetType == DynamicValueType.INSTANCE) {
            return cg.dummyGen.emitBoxDynamicValue(val, srcType, fn);
        }
        if (srcType == DynamicValueType.INSTANCE) {
            return cg.dummyGen.emitUnboxDynamicValue(val, targetType, false, fn);
        }
        if (targetType instanceof DummySemanticType dt) {
            if (srcType instanceof DummySemanticType
                    || (srcType instanceof CompositeSemanticType sc && sc.isDummy())) {
                return new LlvmValue("ptr", val.operand(), dt);
            }
        }
        if (targetType instanceof StructuralDummyType sd) {
            return cg.dummyGen.emitConvertToStructuralDummy(val, sd, fn);
        }
        if (srcType == NullType.INSTANCE) {
            return new LlvmValue(dstLlvm, LlvmTypeMapper.zeroValue(targetType), targetType);
        }

        // FixedArray T[N] -> Slice T[]
        if (targetType instanceof SliceSemanticType && srcType instanceof FixedArraySemanticType fa) {
            String slot = cg.spillToTempSlot(val, fn);
            String packed = LlvmRuntimeEmitter.packSlice(fn, slot, Long.toString(fa.length()), "fa2sl");
            return new LlvmValue(LlvmTypeMapper.SLICE_LLVM_TYPE, packed, targetType);
        }

        // FixedArray T[N] -> Slice<T>
        if (targetType instanceof SliceViewSemanticType && srcType instanceof FixedArraySemanticType fa) {
            String slot = cg.spillToTempSlot(val, fn);
            String packed = LlvmRuntimeEmitter.packSliceView(fn, slot, Long.toString(fa.length()), "null", "fa2sv");
            return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, targetType);
        }

        // Slice T[] -> Slice<T> (zero-copy: owner = buffer)
        if (targetType instanceof SliceViewSemanticType && srcType instanceof SliceSemanticType) {
            String buf = fn.nextTemp("sl.buf");
            String len = fn.nextTemp("sl.len");
            fn.emit(buf + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 0");
            fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + val.operand() + ", 1");
            String packed = LlvmRuntimeEmitter.packSliceView(fn, buf, len, buf, "sl2sv");
            return new LlvmValue(LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE, packed, targetType);
        }

        // Slice T[] or Slice<T> -> FixedArray T[N] (runtime length check + element-wise copy by value)
        if (targetType instanceof FixedArraySemanticType fa
                && (srcType instanceof SliceSemanticType || srcType instanceof SliceViewSemanticType)) {
            String srcLlvm = (srcType instanceof SliceViewSemanticType)
                    ? LlvmTypeMapper.SLICE_VIEW_LLVM_TYPE
                    : LlvmTypeMapper.SLICE_LLVM_TYPE;
            String srcBuf = fn.nextTemp("s2f.buf");
            String srcLen = fn.nextTemp("s2f.len");
            fn.emit(srcBuf + " = extractvalue " + srcLlvm + " " + val.operand() + ", 0");
            fn.emit(srcLen + " = extractvalue " + srcLlvm + " " + val.operand() + ", 1");
            if (!cg.isCurrentlyUnsafe()) {
                String lenOk = fn.nextTemp("s2f.ok");
                String errLbl = fn.nextLabel("s2f.err");
                String copyLbl = fn.nextLabel("s2f.copy");
                fn.emit(lenOk + " = icmp eq i64 " + srcLen + ", " + fa.length());
                fn.emitTerminator("br i1 " + lenOk + ", label %" + copyLbl + ", label %" + errLbl);

                fn.startBlock(errLbl);
                runtime.emitThrowBuiltin(
                        BuiltinTypes.INDEX_OUT_OF_BOUNDS_EXCEPTION,
                        "Slice length does not match fixed array length " + fa.length(),
                        fn
                );

                fn.startBlock(copyLbl);
            }
            if (fa.length() == 0) {
                return new LlvmValue(dstLlvm, "zeroinitializer", fa);
            }
            String resSlot = fn.emitEntryAlloca(dstLlvm, "s2f.res");
            String elemLlvm = LlvmTypeMapper.map(fa.elementType());
            if (!cg.arcGen.needsArc(fa.elementType())) {
                runtime.declareMemcpy();
                long totalBytes = model.layout().sizeOf(fa).orElseThrow();
                fn.emit("call ptr @memcpy(ptr " + resSlot + ", ptr " + srcBuf + ", i64 " + totalBytes + ")");
                return cg.loadSlot(resSlot, fa, "s2f.val", fn);
            }
            fn.emit("store " + dstLlvm + " zeroinitializer, ptr " + resSlot);
            String idxSlot = fn.emitEntryAlloca("i64", "s2f.i");
            String condLbl = fn.nextLabel("s2f.c");
            String bodyLbl = fn.nextLabel("s2f.b");
            String doneLbl = fn.nextLabel("s2f.d");
            fn.emit("store i64 0, ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(condLbl);
            String i = fn.nextTemp("i");
            String more = fn.nextTemp("m");
            fn.emit(i + " = load i64, ptr " + idxSlot);
            fn.emit(more + " = icmp ult i64 " + i + ", " + fa.length());
            fn.emitTerminator("br i1 " + more + ", label %" + bodyLbl + ", label %" + doneLbl);

            fn.startBlock(bodyLbl);
            String sp = fn.nextTemp("sp");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr " + elemLlvm + ", ptr " + srcBuf + ", i64 " + i);
            fn.emit(dp + " = getelementptr " + elemLlvm + ", ptr " + resSlot + ", i64 " + i);
            LlvmValue ev = cg.loadSlot(sp, fa.elementType(), "ev", fn);
            cg.arcGen.emitRetainValue(ev.operand(), fa.elementType(), false, fn);
            cg.emitStore(ev.llvmType(), ev.operand(), dp, false, fn);
            String ni = fn.nextTemp("ni");
            fn.emit(ni + " = add i64 " + i + ", 1");
            fn.emit("store i64 " + ni + ", ptr " + idxSlot);
            fn.emitTerminator("br label %" + condLbl);

            fn.startBlock(doneLbl);
            LlvmValue resVal = cg.loadSlot(resSlot, fa, "s2f.val", fn);
            cg.arcGen.trackOwnedSlotTemp(resSlot, fa, fn);
            return resVal;
        }

        // OO conversions involving Interface / Class / Object / Implementing Struct / Built-in Arrays & Slices
        if (targetType instanceof CompositeSemanticType tc && tc.isInterface()) {
            // SAM conversion: Ret(P...) or Ret(P...)^ -> SAM interface (Runnable, Consumer, Predicate, Function, Supplier, or custom)
            if (BuiltinTypes.isSamConvertible(tc, srcType)) {
                runtime.requireArcRuntime();
                boolean isDel = TypeCompatibility.isDelegateType(srcType);
                String itable = cg.ooMeta.ensureSamItable(srcType, tc);
                String fnCheck;
                if (isDel) {
                    String fp = fn.nextTemp("sam.fp");
                    fn.emit(fp + " = extractvalue " + LlvmTypeMapper.DELEGATE_LLVM_TYPE + " " + val.operand() + ", 0");
                    fnCheck = fp;
                } else {
                    fnCheck = val.operand();
                }
                String isNull = fn.nextTemp("sam.null");
                String nonNullLbl = fn.nextLabel("sam.box");
                String doneLbl = fn.nextLabel("sam.done");
                String startBlock = fn.currentBlock();
                fn.emit(isNull + " = icmp eq ptr " + fnCheck + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                fn.startBlock(nonNullLbl);
                String box = fn.nextTemp("sambox");
                if (isDel) {
                    fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                            + "(i64 16, ptr @" + LlvmRuntimeEmitter.ARC_SLOT_RELEASE_FAT1_FN + ")");
                    cg.arcGen.emitRetainValue(val, fn);
                    fn.emit("store " + val.typed() + ", ptr " + box);
                } else {
                    fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN + "(i64 8, ptr null)");
                    fn.emit("store ptr " + val.operand() + ", ptr " + box);
                }
                String packed = LlvmRuntimeEmitter.packInterface(fn, box, itable, "samif");
                String boxEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("sam.res");
                fn.emit(phi + " = phi " + LlvmTypeMapper.IFACE_LLVM_TYPE
                        + " [ zeroinitializer, %" + startBlock + " ], [ " + packed + ", %" + boxEnd + " ]");
                return cg.arcGen.trackOwnedTemp(new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, phi, tc), fn);
            }
            // Built-in T[], Slice<T>, T[N] -> Indexable / WritableIndexable / Sliceable / WritableSliceable
            if (BuiltinTypes.satisfiesBuiltInArrayProtocol(srcType, tc)) {
                runtime.requireArcRuntime();
                long boxSize = model.layout().sizeOf(srcType).orElseThrow();
                String dropOp = cg.arcGen.needsArc(srcType)
                        ? cg.arcGen.getSlotReleaseFnOperand(srcType, false)
                        : "null";
                String itable = cg.ooMeta.ensureBuiltInArrayProtocolItable(srcType, tc);
                String box = fn.nextTemp("arrbox");
                fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                        + "(i64 " + boxSize + ", ptr " + dropOp + ")");
                cg.arcGen.emitRetainValue(val, fn);
                fn.emit("store " + val.typed() + ", ptr " + box);
                LlvmValue ifaceVal = new LlvmValue(
                        LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, box, itable, "arrif"),
                        tc
                );
                return cg.arcGen.trackOwnedTemp(ifaceVal, fn);
            }
            // Built-in Comparable<T> (numeric primitives, char, boolean, string) -> Comparable<T> interface box
            if (BuiltinTypes.satisfiesBuiltInComparableProtocol(srcType, tc)) {
                runtime.requireArcRuntime();
                long boxSize = model.layout().sizeOf(srcType).orElseThrow();
                String dropOp = cg.arcGen.needsArc(srcType)
                        ? cg.arcGen.getSlotReleaseFnOperand(srcType, false)
                        : "null";
                String itable = cg.ooMeta.ensureBuiltInComparableItable(srcType, tc);
                String box = fn.nextTemp("cmpbox");
                fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                        + "(i64 " + boxSize + ", ptr " + dropOp + ")");
                cg.arcGen.emitRetainValue(val, fn);
                fn.emit("store " + val.typed() + ", ptr " + box);
                LlvmValue ifaceVal = new LlvmValue(
                        LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, box, itable, "cmpif"),
                        tc
                );
                return cg.arcGen.trackOwnedTemp(ifaceVal, fn);
            }
            // Built-in primitive or string -> Interface declared on its Mar companion struct (e.g. string -> ReadOnlyIterable<char>)
            if (BuiltinTypes.satisfiesCompanionInterface(srcType, tc)) {
                CompositeSemanticType companion = BuiltinTypes.primitiveCompanionOf(srcType);
                cg.requireBuiltinType(companion);
                runtime.requireArcRuntime();
                cg.ooMeta.ensureItableDeclared(companion, tc);
                String dropOp = cg.arcGen.needsArc(srcType)
                        ? cg.arcGen.getSlotReleaseFnOperand(srcType, false)
                        : "null";
                String box = fn.nextTemp("compbox");
                fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                        + "(i64 " + companion.sizeBytes() + ", ptr " + dropOp + ")");
                cg.arcGen.emitRetainValue(val, fn);
                fn.emit("store " + val.typed() + ", ptr " + box);
                LlvmValue ifaceVal = new LlvmValue(
                        LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, box, "@" + NameMangler.mangleItable(companion, tc), "compif"),
                        tc
                );
                return cg.arcGen.trackOwnedTemp(ifaceVal, fn);
            }
            // Class -> Interface (consulta dinâmica via TypeInfo para preservar overrides e tipo real de subclasses)
            if (srcType instanceof CompositeSemanticType sc && sc.isClass() && sc.isSubtypeOf(tc)) {
                runtime.requireOoDynToIface();
                cg.ooMeta.ensureIfaceIdDeclared(tc);
                String res = fn.nextTemp("cls2if");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_DYN_TO_IFACE_FN
                        + "(ptr " + val.operand() + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
            // Enum -> Interface (zero-malloc: points directly into static @__mar_enum_data_<E>[ord])
            if (srcType instanceof CompositeSemanticType sc && sc.isEnum() && sc.isSubtypeOf(tc)) {
                cg.ooMeta.ensureItableDeclared(sc, tc);
                String dataPtr = cg.enumGen.emitEnumDataEntryPtr(sc, val.operand(), fn);
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, dataPtr, "@" + NameMangler.mangleItable(sc, tc), "iface"), tc);
            }
            // Value Struct/Union -> Interface (box on ARC heap)
            if (srcType instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
                runtime.requireArcRuntime();
                cg.ooMeta.ensureItableDeclared(sc, tc);
                String dropOp = cg.arcGen.getDropFnOperand(sc);
                String box = fn.nextTemp("box");
                fn.emit(box + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN
                        + "(i64 " + sc.sizeBytes() + ", ptr " + dropOp + ")");
                cg.arcGen.emitRetainValue(val, fn);
                fn.emit("store " + val.typed() + ", ptr " + box);
                LlvmValue ifaceVal = new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, box, "@" + NameMangler.mangleItable(sc, tc), "iface"), tc);
                return cg.arcGen.trackOwnedTemp(ifaceVal, fn);
            }
            // ManagedRef(Enum) -> Interface (null-safe lookup into static @__mar_enum_data_<E>[ord])
            if (srcType instanceof ManagedRefSemanticType(SemanticType refTarget)
                    && refTarget instanceof CompositeSemanticType sc && sc.isEnum() && sc.isSubtypeOf(tc)) {
                cg.ooMeta.ensureItableDeclared(sc, tc);
                String isNull = fn.nextTemp("up.isnull");
                String nonNullLbl = fn.nextLabel("up.enum.nn");
                String doneLbl = fn.nextLabel("up.enum.done");
                String startBlock = fn.currentBlock();
                fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                fn.emitTerminator("br i1 " + isNull + ", label %" + doneLbl + ", label %" + nonNullLbl);

                fn.startBlock(nonNullLbl);
                LlvmValue enumVal = cg.loadSlot(val.operand(), sc, "up.enum", fn);
                String dataPtr = cg.enumGen.emitEnumDataEntryPtr(sc, enumVal.operand(), fn);
                String packed = LlvmRuntimeEmitter.packInterface(fn, dataPtr, "@" + NameMangler.mangleItable(sc, tc), "iface");
                String nnEnd = fn.currentBlock();
                fn.emitTerminator("br label %" + doneLbl);

                fn.startBlock(doneLbl);
                String phi = fn.nextTemp("up.if");
                fn.emit(phi + " = phi " + LlvmTypeMapper.IFACE_LLVM_TYPE
                        + " [ zeroinitializer, %" + startBlock + " ], [ " + packed + ", %" + nnEnd + " ]");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, phi, tc);
            }
            // ManagedRef(Struct/Union) -> Interface (zero-copy heap pointer)
            if (srcType instanceof ManagedRefSemanticType(SemanticType refTarget)
                    && refTarget instanceof CompositeSemanticType sc && sc.isValueType() && sc.isSubtypeOf(tc)) {
                cg.ooMeta.ensureItableDeclared(sc, tc);
                String isNull = fn.nextTemp("up.isnull");
                String itPtr = fn.nextTemp("up.it");
                fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
                fn.emit(itPtr + " = select i1 " + isNull + ", ptr null, ptr @" + NameMangler.mangleItable(sc, tc));
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE,
                        LlvmRuntimeEmitter.packInterface(fn, val.operand(), itPtr, "iface"), tc);
            }
            // SubInterface -> SuperInterface
            if (srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
                runtime.requireOoIfaceCast();
                cg.ooMeta.ensureIfaceIdDeclared(tc);
                String res = fn.nextTemp("ifup");
                fn.emit(res + " = call " + LlvmTypeMapper.IFACE_LLVM_TYPE + " @" + LlvmRuntimeEmitter.OO_IFACE_CAST_FN
                        + "(" + val.typed() + ", ptr @" + NameMangler.mangleIfaceId(tc) + ")");
                return new LlvmValue(LlvmTypeMapper.IFACE_LLVM_TYPE, res, tc);
            }
        }

        // Raw function pointer Ret(P...) -> Managed Delegate Ret(P...)^
        if (TypeCompatibility.isDelegateType(targetType) && srcType instanceof FunctionSemanticType fnSig) {
            String tramp = cg.hasGen.emitRawFnDelegateTrampoline(fnSig);
            String isNull = fn.nextTemp("fn.isnull");
            String fnSlot = fn.nextTemp("del.fn");
            fn.emit(isNull + " = icmp eq ptr " + val.operand() + ", null");
            fn.emit(fnSlot + " = select i1 " + isNull + ", ptr null, ptr @" + tramp);
            return new LlvmValue(
                    LlvmTypeMapper.DELEGATE_LLVM_TYPE,
                    LlvmRuntimeEmitter.packDelegate(fn, fnSlot, val.operand(), "del"),
                    targetType
            );
        }

        // Interface -> Object (extract object ptr)
        if (targetType == ObjectSemanticType.INSTANCE
                && srcType instanceof CompositeSemanticType sc && sc.isInterface()) {
            String objPtr = fn.nextTemp("if.to.obj");
            fn.emit(objPtr + " = extractvalue " + LlvmTypeMapper.IFACE_LLVM_TYPE + " " + val.operand() + ", 0");
            return new LlvmValue("ptr", objPtr, ObjectSemanticType.INSTANCE);
        }

        if ("ptr".equals(val.llvmType()) && "ptr".equals(dstLlvm)) {
            return new LlvmValue("ptr", val.operand(), targetType);
        }

        if (srcType instanceof PrimitiveType sp && targetType instanceof PrimitiveType tp) {
            boolean srcIntLike = sp.isInteger() || sp.isChar() || sp.isBoolean();
            boolean dstIntLike = tp.isInteger() || tp.isChar() || tp.isBoolean();

            if (srcIntLike && dstIntLike) {
                int srcBits = LlvmTypeMapper.intBitWidth(sp);
                int dstBits = LlvmTypeMapper.intBitWidth(tp);
                if (srcBits == dstBits) {
                    return new LlvmValue(dstLlvm, val.operand(), tp);
                }
                String temp = fn.nextTemp("conv");
                if (srcBits < dstBits) {
                    String op = sp.isSignedInteger() ? "sext" : "zext";
                    fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                } else {
                    fn.emit(temp + " = trunc " + val.typed() + " to " + dstLlvm);
                }
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (srcIntLike && tp.isFloating()) {
                int srcBits = LlvmTypeMapper.intBitWidth(sp);
                if (tp == PrimitiveType.DECIMAL) {
                    runtime.requireI128ToF128();
                    LlvmValue w128 = srcBits == 128 ? val : convertValue(val, sp.isSignedInteger() ? PrimitiveType.CENT : PrimitiveType.UCENT, fn);
                    String res = fn.nextTemp("i2q");
                    fn.emit(res + " = call fp128 @" + LlvmRuntimeEmitter.I128_TO_F128_FN
                            + "(i128 " + w128.operand() + ", i1 " + sp.isSignedInteger() + ")");
                    return new LlvmValue("fp128", res, tp);
                }
                if (srcBits == 128) {
                    runtime.requireI128ToIeeeBits();
                    int expB = ieeeExpBits(tp), fracB = ieeeFracBits(tp);
                    String raw64 = fn.nextTemp("i128f");
                    fn.emit(raw64 + " = call i64 @" + LlvmRuntimeEmitter.I128_TO_IEEE_BITS_FN
                            + "(i128 " + val.operand() + ", i1 " + sp.isSignedInteger() + ", i32 " + expB + ", i32 " + fracB + ")");
                    return unpackIeee64ToFloat(raw64, tp, fn);
                }
                String temp = fn.nextTemp("i2f");
                String op = sp.isSignedInteger() ? "sitofp" : "uitofp";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && dstIntLike) {
                int dstBits = LlvmTypeMapper.intBitWidth(tp);
                if (sp == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToI128();
                    String v128 = fn.nextTemp("q2i");
                    fn.emit(v128 + " = call i128 @" + LlvmRuntimeEmitter.F128_TO_I128_FN
                            + "(fp128 " + val.operand() + ", i1 " + tp.isSignedInteger() + ")");
                    if (dstBits == 128) {
                        return new LlvmValue("i128", v128, tp);
                    }
                    String tr = fn.nextTemp("q2it");
                    fn.emit(tr + " = trunc i128 " + v128 + " to " + dstLlvm);
                    return new LlvmValue(dstLlvm, tr, tp);
                }
                if (dstBits == 128) {
                    runtime.requireF64ToF128();
                    runtime.requireF128ToI128();
                    LlvmValue d = sp == PrimitiveType.DOUBLE ? val : convertValue(val, PrimitiveType.DOUBLE, fn);
                    String q = fn.nextTemp("d2q");
                    String v128 = fn.nextTemp("q2i");
                    fn.emit(q + " = call fp128 @" + LlvmRuntimeEmitter.F64_TO_F128_FN + "(double " + d.operand() + ")");
                    fn.emit(v128 + " = call i128 @" + LlvmRuntimeEmitter.F128_TO_I128_FN
                            + "(fp128 " + q + ", i1 " + tp.isSignedInteger() + ")");
                    return new LlvmValue("i128", v128, tp);
                }
                String temp = fn.nextTemp("f2i");
                String op = tp.isSignedInteger() ? "fptosi" : "fptoui";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }

            if (sp.isFloating() && tp.isFloating()) {
                if (sp == PrimitiveType.DECIMAL) {
                    runtime.requireF128ToIeeeBits();
                    int expB = ieeeExpBits(tp), fracB = ieeeFracBits(tp);
                    String raw64 = fn.nextTemp("q2f");
                    fn.emit(raw64 + " = call i64 @" + LlvmRuntimeEmitter.F128_TO_IEEE_BITS_FN
                            + "(fp128 " + val.operand() + ", i32 " + expB + ", i32 " + fracB + ")");
                    return unpackIeee64ToFloat(raw64, tp, fn);
                }
                if (tp == PrimitiveType.DECIMAL) {
                    runtime.requireF64ToF128();
                    LlvmValue d = sp == PrimitiveType.DOUBLE ? val : convertValue(val, PrimitiveType.DOUBLE, fn);
                    String res = fn.nextTemp("d2q");
                    fn.emit(res + " = call fp128 @" + LlvmRuntimeEmitter.F64_TO_F128_FN + "(double " + d.operand() + ")");
                    return new LlvmValue("fp128", res, tp);
                }
                if (tp == PrimitiveType.HALF) {
                    runtime.requireF64ToF16();
                    LlvmValue asDouble = (sp == PrimitiveType.DOUBLE) ? val : convertValue(val, PrimitiveType.DOUBLE, fn);
                    String res = fn.nextTemp("d2h");
                    fn.emit(res + " = call half @" + LlvmRuntimeEmitter.F64_TO_F16_FN + "(double " + asDouble.operand() + ")");
                    return new LlvmValue("half", res, PrimitiveType.HALF);
                }
                if (sp == PrimitiveType.HALF) {
                    runtime.requireF16ToF32();
                    String f32 = fn.nextTemp("h2f");
                    fn.emit(f32 + " = call float @" + LlvmRuntimeEmitter.F16_TO_F32_FN + "(half " + val.operand() + ")");
                    if (tp == PrimitiveType.FLOAT) {
                        return new LlvmValue("float", f32, PrimitiveType.FLOAT);
                    }
                    String f64 = fn.nextTemp("f2d");
                    fn.emit(f64 + " = fpext float " + f32 + " to double");
                    return new LlvmValue("double", f64, PrimitiveType.DOUBLE);
                }
                int srcRank = LlvmTypeMapper.floatRank(sp);
                int dstRank = LlvmTypeMapper.floatRank(tp);
                String temp = fn.nextTemp("fconv");
                String op = srcRank < dstRank ? "fpext" : "fptrunc";
                fn.emit(temp + " = " + op + " " + val.typed() + " to " + dstLlvm);
                return new LlvmValue(dstLlvm, temp, tp);
            }
        }

        return new LlvmValue(dstLlvm, val.operand(), targetType);
    }

    private static int ieeeExpBits(PrimitiveType p) {
        return switch (p) {
            case HALF -> 5;
            case FLOAT -> 8;
            case DOUBLE -> 11;
            case DECIMAL -> 15;
            default -> throw new IllegalStateException("Not a floating type: " + p);
        };
    }

    private static int ieeeFracBits(PrimitiveType p) {
        return switch (p) {
            case HALF -> 10;
            case FLOAT -> 23;
            case DOUBLE -> 52;
            case DECIMAL -> 112;
            default -> throw new IllegalStateException("Not a floating type: " + p);
        };
    }

    private static LlvmValue unpackIeee64ToFloat(String raw64, PrimitiveType tp, FunctionBuilder fn) {
        String flTy = LlvmTypeMapper.map(tp);
        return switch (tp) {
            case HALF -> {
                String b16 = fn.nextTemp("fb16"), fv = fn.nextTemp("fv");
                fn.emit(b16 + " = trunc i64 " + raw64 + " to i16");
                fn.emit(fv + " = bitcast i16 " + b16 + " to " + flTy);
                yield new LlvmValue(flTy, fv, tp);
            }
            case FLOAT -> {
                String b32 = fn.nextTemp("fb32"), fv = fn.nextTemp("fv");
                fn.emit(b32 + " = trunc i64 " + raw64 + " to i32");
                fn.emit(fv + " = bitcast i32 " + b32 + " to float");
                yield new LlvmValue("float", fv, tp);
            }
            case DOUBLE -> {
                String fv = fn.nextTemp("fv");
                fn.emit(fv + " = bitcast i64 " + raw64 + " to double");
                yield new LlvmValue("double", fv, tp);
            }
            default -> throw new IllegalStateException("Unexpected target float type: " + tp);
        };
    }

    private String widenInteger(String operand, int srcBits, int dstBits, boolean signed, FunctionBuilder fn) {
        if (srcBits == dstBits) {
            return operand;
        }
        String ext = signed ? "sext" : "zext";
        String tmp = fn.nextTemp("wint");
        fn.emit(tmp + " = " + ext + " i" + srcBits + " " + operand + " to i" + dstBits);
        return tmp;
    }
}