package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator.CodegenContext;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.type.SemanticType;

import java.util.ArrayList;
import java.util.List;

/**
 * Emits real LLVM IR inline assembly calls ({@code call ... asm [sideeffect] [alignstack] [inteldialect] ...})
 * with support for multiple typed outputs, indirect memory operands ({@code ptr elementtype(T)}),
 * tied {@code inout} operands, immediate constants, clobbers, and {@code noreturn}.
 * Package-private collaborator of {@link LlvmCodeGenerator}.
 */
final class LlvmAsmCodegen {

    private final LlvmCodeGenerator cg;
    private final SemanticModel model;

    LlvmAsmCodegen(LlvmCodeGenerator cg) {
        this.cg = cg;
        this.model = cg.model;
    }

    LlvmValue emitAsm(com.mar.compiler.ast.concrete.expression.AsmExpression expr, CodegenContext ctx) {
        SemanticModel.AsmPlan plan = model.getAsmPlan(expr).orElseThrow(
                () -> new IllegalStateException("Missing AsmPlan at " + expr.pos())
        );
        FunctionBuilder fn = ctx.fn();

        // 1. Evaluate all call arguments in strict LLVM order:
        //    [indirectOutputs (ptr elementtype)] -> [indirectInputs (ptr elementtype)] -> [directInputs]
        List<String> llvmArgList = new ArrayList<>();
        for (SemanticModel.AsmIndirectOperand io : plan.indirectOutputs()) {
            String addr = cg.emitLValueAddress(io.addressTarget(), ctx);
            String elemLlvm = LlvmTypeMapper.map(io.elementType());
            llvmArgList.add("ptr elementtype(" + elemLlvm + ") " + addr);
        }
        for (SemanticModel.AsmIndirectOperand ii : plan.indirectInputs()) {
            String addr = cg.emitLValueAddress(ii.addressTarget(), ctx);
            String elemLlvm = LlvmTypeMapper.map(ii.elementType());
            llvmArgList.add("ptr elementtype(" + elemLlvm + ") " + addr);
        }
        for (SemanticModel.AsmDirectInput di : plan.directInputs()) {
            String llvmTy = LlvmTypeMapper.map(di.type());
            if (di.immediateConstant() != null) {
                llvmArgList.add(llvmTy + " " + di.immediateConstant());
            } else {
                LlvmValue val = cg.opGen.convertValue(cg.eval(di.valueExpr(), ctx), di.type(), fn);
                llvmArgList.add(val.typed());
            }
        }

        // 2. Determine LLVM call return type from directOutputs (0 -> void, 1 -> T0, N -> { T0, T1, ... })
        List<SemanticModel.AsmDirectOutput> directOuts = plan.directOutputs();
        String callRetLlvm;
        if (directOuts.isEmpty()) {
            callRetLlvm = "void";
        } else if (directOuts.size() == 1) {
            callRetLlvm = LlvmTypeMapper.map(directOuts.getFirst().type());
        } else {
            StringBuilder sb = new StringBuilder("{ ");
            for (int i = 0; i < directOuts.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(LlvmTypeMapper.map(directOuts.get(i).type()));
            }
            sb.append(" }");
            callRetLlvm = sb.toString();
        }

        // 3. Emit LLVM call asm instruction
        StringBuilder asmAttrs = new StringBuilder("asm");
        if (plan.hasSideEffect()) asmAttrs.append(" sideeffect");
        if (plan.alignStack()) asmAttrs.append(" alignstack");
        if (plan.intelDialect()) asmAttrs.append(" inteldialect");

        String escapedTemplate = escapeLlvmString(plan.llvmTemplate());
        String escapedConstraints = escapeLlvmString(plan.llvmConstraints());
        String argsJoined = String.join(", ", llvmArgList);

        String callResultReg = null;
        if ("void".equals(callRetLlvm)) {
            fn.emit("call void " + asmAttrs + " \"" + escapedTemplate + "\", \"" + escapedConstraints + "\"(" + argsJoined + ")");
        } else {
            callResultReg = fn.nextTemp("asm.res");
            fn.emit(callResultReg + " = call " + callRetLlvm + " " + asmAttrs
                    + " \"" + escapedTemplate + "\", \"" + escapedConstraints + "\"(" + argsJoined + ")");
        }

        if (plan.noReturn()) {
            fn.emitTerminator("unreachable");
            return plan.returnType().isVoid()
                    ? LlvmValue.VOID
                    : new LlvmValue(LlvmTypeMapper.map(plan.returnType()), "undef", plan.returnType());
        }

        // 4. Store direct output values into their target lvalues and capture expression return value
        LlvmValue returnVal = LlvmValue.VOID;
        for (int i = 0; i < directOuts.size(); i++) {
            SemanticModel.AsmDirectOutput out = directOuts.get(i);
            String outLlvm = LlvmTypeMapper.map(out.type());
            String elemReg;
            if (directOuts.size() == 1) {
                elemReg = callResultReg;
            } else {
                elemReg = fn.nextTemp("asm.out." + i);
                fn.emit(elemReg + " = extractvalue " + callRetLlvm + " " + callResultReg + ", " + i);
            }
            LlvmValue outVal = new LlvmValue(outLlvm, elemReg, out.type());
            if (out.isReturnValue()) {
                returnVal = outVal;
            } else if (out.targetLValue() != null) {
                storeAsmOutput(out.targetLValue(), out.type(), outVal, ctx);
            }
        }

        return returnVal;
    }

    private void storeAsmOutput(
            com.mar.compiler.ast.Expression targetExpr,
            SemanticType targetType,
            LlvmValue val,
            CodegenContext ctx
    ) {
        FunctionBuilder fn = ctx.fn();
        String addr = cg.emitLValueAddress(targetExpr, ctx);
        boolean unal = cg.isPackedLValue(targetExpr);
        boolean isWeak = cg.isWeakLValue(targetExpr);
        boolean isVol = cg.isVolatileLValue(targetExpr);
        if (isVol) {
            cg.emitVolatileStoreSlot(addr, targetType, val, isWeak, true, fn);
        } else {
            cg.arcGen.emitStoreManagedSlot(addr, targetType, val, isWeak, unal, true, fn);
        }
    }

    private static String escapeLlvmString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\') {
                sb.append("\\5C");
            } else if (c == '"') {
                sb.append("\\22");
            } else if (c == '\n') {
                sb.append("\\0A");
            } else if (c == '\r') {
                sb.append("\\0D");
            } else if (c == '\t') {
                sb.append("\\09");
            } else if (c < 0x20 || c > 0x7E) {
                sb.append(String.format("\\%02X", (int) c & 0xFF));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
