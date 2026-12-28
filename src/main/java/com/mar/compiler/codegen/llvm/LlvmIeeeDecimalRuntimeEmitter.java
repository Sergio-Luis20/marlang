package com.mar.compiler.codegen.llvm;

import com.mar.compiler.semantic.model.BuiltinTypes;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import com.mar.compiler.codegen.llvm.IrModuleBuilder.StringGlobal;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits pure-LLVM-IR IEEE 754 binary128 formatting and arbitrary-precision decimal-to-IEEE-754 parsing helpers.
 */
final class LlvmIeeeDecimalRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmIeeeDecimalRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
    }

    void emitF128ToStringHelper() {
        runtime.requireArcRuntime();
        StringGlobal nanStr = module.internString("NaN");
        StringGlobal infStr = module.internString("Infinity");
        StringGlobal negInfStr = module.internString("-Infinity");
        StringGlobal zeroStr = module.internString("0");
        StringGlobal negZeroStr = module.internString("-0");

        FunctionBuilder fn = new FunctionBuilder(
                "define internal " + LlvmTypeMapper.SLICE_LLVM_TYPE + " @" + F128_TO_STR_FN + "(fp128 %val)"
        );

        // Stack slots (all in entry block)
        String bArr = fn.emitEntryAlloca("[4 x i64]", "b");
        String chunksArr = fn.emitEntryAlloca("[4 x i64]", "chunks");
        String limbsArr = fn.emitEntryAlloca("[9 x i64]", "limbs");
        String digsArr = fn.emitEntryAlloca("[64 x i8]", "digs");
        String t0Arr = fn.emitEntryAlloca("[12 x i8]", "t0");
        String ebufArr = fn.emitEntryAlloca("[8 x i8]", "ebuf");
        String mAddr = fn.emitEntryAlloca("i128", "m");
        String e2Addr = fn.emitEntryAlloca("i32", "e2");
        String scaleAddr = fn.emitEntryAlloca("i32", "scale");
        String lAddr = fn.emitEntryAlloca("i64", "lcnt");
        String ciAddr = fn.emitEntryAlloca("i64", "ci");
        String jAddr = fn.emitEntryAlloca("i64", "j");
        String kAddr = fn.emitEntryAlloca("i64", "k");
        String carryAddr = fn.emitEntryAlloca("i64", "carry");
        String curAddr = fn.emitEntryAlloca("i64", "cur");
        String d0LenAddr = fn.emitEntryAlloca("i64", "d0len");
        String digPosAddr = fn.emitEntryAlloca("i64", "dpos");
        String exp10Addr = fn.emitEntryAlloca("i32", "exp10");
        String sigLenAddr = fn.emitEntryAlloca("i64", "siglen");
        String outPosAddr = fn.emitEntryAlloca("i64", "opos");
        String eLenAddr = fn.emitEntryAlloca("i64", "elen");

        // Unpack fp128 bits
        String bits = fn.nextTemp("bits");
        String hi128 = fn.nextTemp("hi128");
        String hi = fn.nextTemp("hi");
        String lo = fn.nextTemp("lo");
        String sign = fn.nextTemp("sign");
        String expSh = fn.nextTemp("expsh");
        String exp64 = fn.nextTemp("exp64");
        String exp = fn.nextTemp("exp");
        String fracHi = fn.nextTemp("frachi");
        String fhZero = fn.nextTemp("fhz");
        String loZero = fn.nextTemp("loz");
        String fracZero = fn.nextTemp("fracz");

        fn.emit(bits + " = bitcast fp128 %val to i128");
        fn.emit(hi128 + " = lshr i128 " + bits + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(lo + " = trunc i128 " + bits + " to i64");
        fn.emit(sign + " = icmp slt i64 " + hi + ", 0");
        fn.emit(expSh + " = lshr i64 " + hi + ", 48");
        fn.emit(exp64 + " = and i64 " + expSh + ", 32767");
        fn.emit(exp + " = trunc i64 " + exp64 + " to i32");
        fn.emit(fracHi + " = and i64 " + hi + ", 281474976710655");
        fn.emit(fhZero + " = icmp eq i64 " + fracHi + ", 0");
        fn.emit(loZero + " = icmp eq i64 " + lo + ", 0");
        fn.emit(fracZero + " = and i1 " + fhZero + ", " + loZero);

        String specLbl = fn.nextLabel("q.spec");
        String finiteLbl = fn.nextLabel("q.finite");
        String nanLbl = fn.nextLabel("q.nan");
        String infLbl = fn.nextLabel("q.inf");
        String zeroLbl = fn.nextLabel("q.zero");
        String nzLbl = fn.nextLabel("q.nz");
        String subLbl = fn.nextLabel("q.sub");
        String normLbl = fn.nextLabel("q.norm");
        String unpackLbl = fn.nextLabel("q.unpack");

        String isMaxExp = fn.nextTemp("ismaxe");
        fn.emit(isMaxExp + " = icmp eq i32 " + exp + ", 32767");
        fn.emitTerminator("br i1 " + isMaxExp + ", label %" + specLbl + ", label %" + finiteLbl);

        fn.startBlock(specLbl);
        fn.emitTerminator("br i1 " + fracZero + ", label %" + infLbl + ", label %" + nanLbl);

        fn.startBlock(nanLbl);
        LlvmValue nanVal = buildConstantStringValue(nanStr, fn);
        fn.emitTerminator("ret " + nanVal.typed());

        fn.startBlock(infLbl);
        LlvmValue infVal = buildConstantStringValue(infStr, fn);
        LlvmValue negInfVal = buildConstantStringValue(negInfStr, fn);
        String infRes = fn.nextTemp("infres");
        fn.emit(infRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + negInfVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + infRes);

        fn.startBlock(finiteLbl);
        String isExpZero = fn.nextTemp("ise0");
        String isZeroVal = fn.nextTemp("isz");
        fn.emit(isExpZero + " = icmp eq i32 " + exp + ", 0");
        fn.emit(isZeroVal + " = and i1 " + isExpZero + ", " + fracZero);
        fn.emitTerminator("br i1 " + isZeroVal + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        LlvmValue zVal = buildConstantStringValue(zeroStr, fn);
        LlvmValue nzVal = buildConstantStringValue(negZeroStr, fn);
        String zRes = fn.nextTemp("zres");
        fn.emit(zRes + " = select i1 " + sign + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + nzVal.operand()
                + ", " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zVal.operand());
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + zRes);

        fn.startBlock(nzLbl);
        fn.emitTerminator("br i1 " + isExpZero + ", label %" + subLbl + ", label %" + normLbl);

        fn.startBlock(subLbl);
        String sfh128 = fn.nextTemp("sfh128");
        String sfhSh = fn.nextTemp("sfhsh");
        String slo128 = fn.nextTemp("slo128");
        String sm = fn.nextTemp("sm");
        fn.emit(sfh128 + " = zext i64 " + fracHi + " to i128");
        fn.emit(sfhSh + " = shl i128 " + sfh128 + ", 64");
        fn.emit(slo128 + " = zext i64 " + lo + " to i128");
        fn.emit(sm + " = or i128 " + sfhSh + ", " + slo128);
        fn.emit("store i128 " + sm + ", ptr " + mAddr);
        fn.emit("store i32 -16494, ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        fn.startBlock(normLbl);
        String nfh = fn.nextTemp("nfh");
        String nfh128 = fn.nextTemp("nfh128");
        String nfhSh = fn.nextTemp("nfhsh");
        String nlo128 = fn.nextTemp("nlo128");
        String nm = fn.nextTemp("nm");
        String ne2 = fn.nextTemp("ne2");
        fn.emit(nfh + " = or i64 " + fracHi + ", 281474976710656");
        fn.emit(nfh128 + " = zext i64 " + nfh + " to i128");
        fn.emit(nfhSh + " = shl i128 " + nfh128 + ", 64");
        fn.emit(nlo128 + " = zext i64 " + lo + " to i128");
        fn.emit(nm + " = or i128 " + nfhSh + ", " + nlo128);
        fn.emit(ne2 + " = sub i32 " + exp + ", 16495");
        fn.emit("store i128 " + nm + ", ptr " + mAddr);
        fn.emit("store i32 " + ne2 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + unpackLbl);

        // Unpack 113-bit m into 4 chunks of 29 bits and convert to base-10^9 limbs
        fn.startBlock(unpackLbl);
        String mv = fn.nextTemp("mv");
        fn.emit(mv + " = load i128, ptr " + mAddr);
        String m87 = fn.nextTemp("m87");
        String c3 = fn.nextTemp("c3");
        String m58 = fn.nextTemp("m58");
        String c2r = fn.nextTemp("c2r");
        String c2 = fn.nextTemp("c2");
        String m29 = fn.nextTemp("m29");
        String c1r = fn.nextTemp("c1r");
        String c1 = fn.nextTemp("c1");
        String c0r = fn.nextTemp("c0r");
        String c0 = fn.nextTemp("c0");
        fn.emit(m87 + " = lshr i128 " + mv + ", 87");
        fn.emit(c3 + " = trunc i128 " + m87 + " to i64");
        fn.emit(m58 + " = lshr i128 " + mv + ", 58");
        fn.emit(c2r + " = trunc i128 " + m58 + " to i64");
        fn.emit(c2 + " = and i64 " + c2r + ", 536870911");
        fn.emit(m29 + " = lshr i128 " + mv + ", 29");
        fn.emit(c1r + " = trunc i128 " + m29 + " to i64");
        fn.emit(c1 + " = and i64 " + c1r + ", 536870911");
        fn.emit(c0r + " = trunc i128 " + mv + " to i64");
        fn.emit(c0 + " = and i64 " + c0r + ", 536870911");

        String[] chunkVals = {c3, c2, c1, c0};
        for (int idx = 0; idx < 4; idx++) {
            String cp = fn.nextTemp("chp");
            String bp = fn.nextTemp("bp");
            fn.emit(cp + " = getelementptr i64, ptr " + chunksArr + ", i64 " + idx);
            fn.emit("store i64 " + chunkVals[idx] + ", ptr " + cp);
            fn.emit(bp + " = getelementptr i64, ptr " + bArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + bp);
        }
        for (int idx = 0; idx < 9; idx++) {
            String lp = fn.nextTemp("lp");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + lp);
        }
        fn.emit("store i64 0, ptr " + ciAddr);

        String chCond = fn.nextLabel("q.ch.cond");
        String chBody = fn.nextLabel("q.ch.body");
        String bCond = fn.nextLabel("q.b.cond");
        String bBody = fn.nextLabel("q.b.body");
        String chStep = fn.nextLabel("q.ch.step");
        String chDone = fn.nextLabel("q.ch.done");
        fn.emitTerminator("br label %" + chCond);

        fn.startBlock(chCond);
        String civ = fn.nextTemp("ci");
        String ciLt = fn.nextTemp("cilt");
        fn.emit(civ + " = load i64, ptr " + ciAddr);
        fn.emit(ciLt + " = icmp ult i64 " + civ + ", 4");
        fn.emitTerminator("br i1 " + ciLt + ", label %" + chBody + ", label %" + chDone);

        fn.startBlock(chBody);
        String chPtr = fn.nextTemp("chp");
        String chVal = fn.nextTemp("chv");
        fn.emit(chPtr + " = getelementptr i64, ptr " + chunksArr + ", i64 " + civ);
        fn.emit(chVal + " = load i64, ptr " + chPtr);
        fn.emit("store i64 " + chVal + ", ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(bCond);
        String bjv = fn.nextTemp("bj");
        String bjLt = fn.nextTemp("bjlt");
        fn.emit(bjv + " = load i64, ptr " + jAddr);
        fn.emit(bjLt + " = icmp ult i64 " + bjv + ", 4");
        fn.emitTerminator("br i1 " + bjLt + ", label %" + bBody + ", label %" + chStep);

        fn.startBlock(bBody);
        String bPtr = fn.nextTemp("bp");
        String bCur = fn.nextTemp("bcur");
        String bSh = fn.nextTemp("bsh");
        String cCur = fn.nextTemp("ccur");
        String bSum = fn.nextTemp("bsum");
        String bRem = fn.nextTemp("brem");
        String bDiv = fn.nextTemp("bdiv");
        String bNextJ = fn.nextTemp("bnj");
        fn.emit(bPtr + " = getelementptr i64, ptr " + bArr + ", i64 " + bjv);
        fn.emit(bCur + " = load i64, ptr " + bPtr);
        fn.emit(bSh + " = shl i64 " + bCur + ", 29");
        fn.emit(cCur + " = load i64, ptr " + carryAddr);
        fn.emit(bSum + " = add i64 " + bSh + ", " + cCur);
        fn.emit(bRem + " = urem i64 " + bSum + ", 1000000000");
        fn.emit(bDiv + " = udiv i64 " + bSum + ", 1000000000");
        fn.emit("store i64 " + bRem + ", ptr " + bPtr);
        fn.emit("store i64 " + bDiv + ", ptr " + carryAddr);
        fn.emit(bNextJ + " = add i64 " + bjv + ", 1");
        fn.emit("store i64 " + bNextJ + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + bCond);

        fn.startBlock(chStep);
        String nci = fn.nextTemp("nci");
        fn.emit(nci + " = add i64 " + civ + ", 1");
        fn.emit("store i64 " + nci + ", ptr " + ciAddr);
        fn.emitTerminator("br label %" + chCond);

        // Find highest non-zero limb L in b[0..3] and copy reversed into limbs[0..L-1]
        fn.startBlock(chDone);
        fn.emit("store i64 4, ptr " + lAddr);
        String trimCond = fn.nextLabel("q.trim.cond");
        String trimChk = fn.nextLabel("q.trim.chk");
        String trimDec = fn.nextLabel("q.trim.dec");
        String copyInit = fn.nextLabel("q.cp.init");
        String copyCond = fn.nextLabel("q.cp.cond");
        String copyBody = fn.nextLabel("q.cp.body");
        String scaleBranch = fn.nextLabel("q.sc.br");
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(trimCond);
        String lv = fn.nextTemp("lv");
        String lGt1 = fn.nextTemp("lgt1");
        fn.emit(lv + " = load i64, ptr " + lAddr);
        fn.emit(lGt1 + " = icmp ugt i64 " + lv + ", 1");
        fn.emitTerminator("br i1 " + lGt1 + ", label %" + trimChk + ", label %" + copyInit);

        fn.startBlock(trimChk);
        String lm1 = fn.nextTemp("lm1");
        String blp = fn.nextTemp("blp");
        String blv = fn.nextTemp("blv");
        String blz = fn.nextTemp("blz");
        fn.emit(lm1 + " = sub i64 " + lv + ", 1");
        fn.emit(blp + " = getelementptr i64, ptr " + bArr + ", i64 " + lm1);
        fn.emit(blv + " = load i64, ptr " + blp);
        fn.emit(blz + " = icmp eq i64 " + blv + ", 0");
        fn.emitTerminator("br i1 " + blz + ", label %" + trimDec + ", label %" + copyInit);

        fn.startBlock(trimDec);
        fn.emit("store i64 " + lm1 + ", ptr " + lAddr);
        fn.emitTerminator("br label %" + trimCond);

        fn.startBlock(copyInit);
        String lFinal = fn.nextTemp("lfin");
        String l32 = fn.nextTemp("l32");
        String initSc = fn.nextTemp("initsc");
        fn.emit(lFinal + " = load i64, ptr " + lAddr);
        fn.emit(l32 + " = trunc i64 " + lFinal + " to i32");
        fn.emit(initSc + " = sub i32 " + l32 + ", 9");
        fn.emit("store i32 " + initSc + ", ptr " + scaleAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        fn.startBlock(copyCond);
        String cjv = fn.nextTemp("cj");
        String cjLt = fn.nextTemp("cjlt");
        fn.emit(cjv + " = load i64, ptr " + jAddr);
        fn.emit(cjLt + " = icmp ult i64 " + cjv + ", " + lFinal);
        fn.emitTerminator("br i1 " + cjLt + ", label %" + copyBody + ", label %" + scaleBranch);

        fn.startBlock(copyBody);
        String revIdx0 = fn.nextTemp("ri0");
        String revIdx = fn.nextTemp("ri");
        String srcBp = fn.nextTemp("sbp");
        String srcBv = fn.nextTemp("sbv");
        String dstLp = fn.nextTemp("dlp");
        String ncj = fn.nextTemp("ncj");
        fn.emit(revIdx0 + " = sub i64 " + lFinal + ", 1");
        fn.emit(revIdx + " = sub i64 " + revIdx0 + ", " + cjv);
        fn.emit(srcBp + " = getelementptr i64, ptr " + bArr + ", i64 " + revIdx);
        fn.emit(srcBv + " = load i64, ptr " + srcBp);
        fn.emit(dstLp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + cjv);
        fn.emit("store i64 " + srcBv + ", ptr " + dstLp);
        fn.emit(ncj + " = add i64 " + cjv + ", 1");
        fn.emit("store i64 " + ncj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + copyCond);

        // Apply binary exponent e2 (> 0 multiply by 2^s; < 0 divide by 2^s)
        fn.startBlock(scaleBranch);
        String e2v = fn.nextTemp("e2v");
        String e2Pos = fn.nextTemp("e2pos");
        String posCond = fn.nextLabel("q.pos.cond");
        String chkNeg = fn.nextLabel("q.chkneg");
        String negInit = fn.nextLabel("q.neg.init");
        String extractDigs = fn.nextLabel("q.digs");
        fn.emit(e2v + " = load i32, ptr " + e2Addr);
        fn.emit(e2Pos + " = icmp sgt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Pos + ", label %" + posCond + ", label %" + chkNeg);

        // Positive e2 loop
        String posBody = fn.nextLabel("q.pos.body");
        String posInCond = fn.nextLabel("q.pos.icond");
        String posInBody = fn.nextLabel("q.pos.ibody");
        String posCarryChk = fn.nextLabel("q.pos.cchk");
        String posShift = fn.nextLabel("q.pos.sh");
        String posStep = fn.nextLabel("q.pos.step");

        fn.startBlock(posCond);
        String pe = fn.nextTemp("pe");
        String peGt0 = fn.nextTemp("pegt0");
        fn.emit(pe + " = load i32, ptr " + e2Addr);
        fn.emit(peGt0 + " = icmp sgt i32 " + pe + ", 0");
        fn.emitTerminator("br i1 " + peGt0 + ", label %" + posBody + ", label %" + extractDigs);

        fn.startBlock(posBody);
        String peGt29 = fn.nextTemp("pgt29");
        String ps32 = fn.nextTemp("ps32");
        String ps64 = fn.nextTemp("ps64");
        fn.emit(peGt29 + " = icmp sgt i32 " + pe + ", 29");
        fn.emit(ps32 + " = select i1 " + peGt29 + ", i32 29, i32 " + pe);
        fn.emit(ps64 + " = zext i32 " + ps32 + " to i64");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 8, ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posInCond);
        String pjv = fn.nextTemp("pj");
        String pjGe0 = fn.nextTemp("pjge0");
        fn.emit(pjv + " = load i64, ptr " + jAddr);
        fn.emit(pjGe0 + " = icmp sge i64 " + pjv + ", 0");
        fn.emitTerminator("br i1 " + pjGe0 + ", label %" + posInBody + ", label %" + posCarryChk);

        fn.startBlock(posInBody);
        String plp = fn.nextTemp("plp");
        String plv = fn.nextTemp("plv");
        String psh = fn.nextTemp("psh");
        String pcr = fn.nextTemp("pcr");
        String psum = fn.nextTemp("psum");
        String prem = fn.nextTemp("prem");
        String pdiv = fn.nextTemp("pdiv");
        String npj = fn.nextTemp("npj");
        fn.emit(plp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + pjv);
        fn.emit(plv + " = load i64, ptr " + plp);
        fn.emit(psh + " = shl i64 " + plv + ", " + ps64);
        fn.emit(pcr + " = load i64, ptr " + carryAddr);
        fn.emit(psum + " = add i64 " + psh + ", " + pcr);
        fn.emit(prem + " = urem i64 " + psum + ", 1000000000");
        fn.emit(pdiv + " = udiv i64 " + psum + ", 1000000000");
        fn.emit("store i64 " + prem + ", ptr " + plp);
        fn.emit("store i64 " + pdiv + ", ptr " + carryAddr);
        fn.emit(npj + " = sub i64 " + pjv + ", 1");
        fn.emit("store i64 " + npj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + posInCond);

        fn.startBlock(posCarryChk);
        String finCr = fn.nextTemp("fcr");
        String hasCr = fn.nextTemp("hascr");
        fn.emit(finCr + " = load i64, ptr " + carryAddr);
        fn.emit(hasCr + " = icmp ne i64 " + finCr + ", 0");
        fn.emitTerminator("br i1 " + hasCr + ", label %" + posShift + ", label %" + posStep);

        fn.startBlock(posShift);
        for (int idx = 8; idx >= 1; idx--) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        fn.emit("store i64 " + finCr + ", ptr " + limbsArr);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = add i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
        fn.emitTerminator("br label %" + posStep);

        fn.startBlock(posStep);
        String npe = fn.nextTemp("npe");
        fn.emit(npe + " = sub i32 " + pe + ", " + ps32);
        fn.emit("store i32 " + npe + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + posCond);

        // Negative e2 loop
        fn.startBlock(chkNeg);
        String e2Neg = fn.nextTemp("e2neg");
        fn.emit(e2Neg + " = icmp slt i32 " + e2v + ", 0");
        fn.emitTerminator("br i1 " + e2Neg + ", label %" + negInit + ", label %" + extractDigs);

        fn.startBlock(negInit);
        String remE0 = fn.nextTemp("reme0");
        fn.emit(remE0 + " = sub i32 0, " + e2v);
        fn.emit("store i32 " + remE0 + ", ptr " + e2Addr);
        String negCond = fn.nextLabel("q.neg.cond");
        String negChkLead = fn.nextLabel("q.neg.lead");
        String negLeadShift = fn.nextLabel("q.neg.lsh");
        String negDivInit = fn.nextLabel("q.neg.dinit");
        String negInCond = fn.nextLabel("q.neg.icond");
        String negInBody = fn.nextLabel("q.neg.ibody");
        String negPostChk = fn.nextLabel("q.neg.pchk");
        String negPostShift = fn.nextLabel("q.neg.psh");
        String negStep = fn.nextLabel("q.neg.step");
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negCond);
        String ne = fn.nextTemp("ne");
        String neGt0 = fn.nextTemp("negt0");
        fn.emit(ne + " = load i32, ptr " + e2Addr);
        fn.emit(neGt0 + " = icmp sgt i32 " + ne + ", 0");
        fn.emitTerminator("br i1 " + neGt0 + ", label %" + negChkLead + ", label %" + extractDigs);

        fn.startBlock(negChkLead);
        String l0v = fn.nextTemp("l0v");
        String l0z = fn.nextTemp("l0z");
        fn.emit(l0v + " = load i64, ptr " + limbsArr);
        fn.emit(l0z + " = icmp eq i64 " + l0v + ", 0");
        fn.emitTerminator("br i1 " + l0z + ", label %" + negLeadShift + ", label %" + negDivInit);

        fn.startBlock(negLeadShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negCond);

        fn.startBlock(negDivInit);
        String neGt29 = fn.nextTemp("ngt29");
        String ns32 = fn.nextTemp("ns32");
        String ns64 = fn.nextTemp("ns64");
        String oneSh = fn.nextTemp("onesh");
        String nmask = fn.nextTemp("nmask");
        fn.emit(neGt29 + " = icmp sgt i32 " + ne + ", 29");
        fn.emit(ns32 + " = select i1 " + neGt29 + ", i32 29, i32 " + ne);
        fn.emit(ns64 + " = zext i32 " + ns32 + " to i64");
        fn.emit(oneSh + " = shl i64 1, " + ns64);
        fn.emit(nmask + " = sub i64 " + oneSh + ", 1");
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negInCond);
        String njv = fn.nextTemp("nj");
        String njLt9 = fn.nextTemp("njlt9");
        fn.emit(njv + " = load i64, ptr " + jAddr);
        fn.emit(njLt9 + " = icmp ult i64 " + njv + ", 9");
        fn.emitTerminator("br i1 " + njLt9 + ", label %" + negInBody + ", label %" + negPostChk);

        fn.startBlock(negInBody);
        String nlp = fn.nextTemp("nlp");
        String nlv = fn.nextTemp("nlv");
        String nrm = fn.nextTemp("nrm");
        String nmul = fn.nextTemp("nmul");
        String nsum = fn.nextTemp("nsum");
        String nq = fn.nextTemp("nq");
        String nrem = fn.nextTemp("nrem");
        String nnj = fn.nextTemp("nnj");
        fn.emit(nlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + njv);
        fn.emit(nlv + " = load i64, ptr " + nlp);
        fn.emit(nrm + " = load i64, ptr " + carryAddr);
        fn.emit(nmul + " = mul i64 " + nrm + ", 1000000000");
        fn.emit(nsum + " = add i64 " + nmul + ", " + nlv);
        fn.emit(nq + " = lshr i64 " + nsum + ", " + ns64);
        fn.emit(nrem + " = and i64 " + nsum + ", " + nmask);
        fn.emit("store i64 " + nq + ", ptr " + nlp);
        fn.emit("store i64 " + nrem + ", ptr " + carryAddr);
        fn.emit(nnj + " = add i64 " + njv + ", 1");
        fn.emit("store i64 " + nnj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + negInCond);

        fn.startBlock(negPostChk);
        String pl0v = fn.nextTemp("pl0v");
        String pl0z = fn.nextTemp("pl0z");
        fn.emit(pl0v + " = load i64, ptr " + limbsArr);
        fn.emit(pl0z + " = icmp eq i64 " + pl0v + ", 0");
        fn.emitTerminator("br i1 " + pl0z + ", label %" + negPostShift + ", label %" + negStep);

        fn.startBlock(negPostShift);
        emitShiftLimbsLeft(fn, limbsArr, scaleAddr);
        fn.emitTerminator("br label %" + negStep);

        fn.startBlock(negStep);
        String nne = fn.nextTemp("nne");
        fn.emit(nne + " = sub i32 " + ne + ", " + ns32);
        fn.emit("store i32 " + nne + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + negCond);

        // Extract digits from limbs[0..5] into digs[0..54]
        fn.startBlock(extractDigs);
        String firstLimb = fn.nextTemp("flimb");
        fn.emit(firstLimb + " = load i64, ptr " + limbsArr);
        fn.emit("store i64 " + firstLimb + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + d0LenAddr);

        String d0Loop = fn.nextLabel("q.d0.loop");
        String d0RevInit = fn.nextLabel("q.d0.rinit");
        String d0RevCond = fn.nextLabel("q.d0.rcond");
        String d0RevBody = fn.nextLabel("q.d0.rbody");
        String restInit = fn.nextLabel("q.rest.init");
        String restCond = fn.nextLabel("q.rest.cond");
        String restBody = fn.nextLabel("q.rest.body");
        String restInCond = fn.nextLabel("q.rest.icond");
        String restInBody = fn.nextLabel("q.rest.ibody");
        String restStep = fn.nextLabel("q.rest.step");
        String roundLbl = fn.nextLabel("q.round");
        fn.emitTerminator("br label %" + d0Loop);

        fn.startBlock(d0Loop);
        String d0c = fn.nextTemp("d0c");
        String d0q = fn.nextTemp("d0q");
        String d0r = fn.nextTemp("d0r");
        String d0r8 = fn.nextTemp("d0r8");
        String d0l = fn.nextTemp("d0l");
        String t0p = fn.nextTemp("t0p");
        String d0nl = fn.nextTemp("d0nl");
        String d0more = fn.nextTemp("d0more");
        fn.emit(d0c + " = load i64, ptr " + curAddr);
        fn.emit(d0q + " = udiv i64 " + d0c + ", 10");
        fn.emit(d0r + " = urem i64 " + d0c + ", 10");
        fn.emit(d0r8 + " = trunc i64 " + d0r + " to i8");
        fn.emit(d0l + " = load i64, ptr " + d0LenAddr);
        fn.emit(t0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + d0l);
        fn.emit("store i8 " + d0r8 + ", ptr " + t0p);
        fn.emit(d0nl + " = add i64 " + d0l + ", 1");
        fn.emit("store i64 " + d0nl + ", ptr " + d0LenAddr);
        fn.emit("store i64 " + d0q + ", ptr " + curAddr);
        fn.emit(d0more + " = icmp ne i64 " + d0q + ", 0");
        fn.emitTerminator("br i1 " + d0more + ", label %" + d0Loop + ", label %" + d0RevInit);

        fn.startBlock(d0RevInit);
        String d0Final = fn.nextTemp("d0fin");
        String scFin = fn.nextTemp("scfin");
        String scP8 = fn.nextTemp("scp8");
        String scM9 = fn.nextTemp("scm9");
        String d0f32 = fn.nextTemp("d0f32");
        String e10a = fn.nextTemp("e10a");
        String e10 = fn.nextTemp("e10");
        fn.emit(d0Final + " = load i64, ptr " + d0LenAddr);
        fn.emit(scFin + " = load i32, ptr " + scaleAddr);
        fn.emit(scP8 + " = add i32 " + scFin + ", 8");
        fn.emit(scM9 + " = mul i32 " + scP8 + ", 9");
        fn.emit(d0f32 + " = trunc i64 " + d0Final + " to i32");
        fn.emit(e10a + " = add i32 " + scM9 + ", " + d0f32);
        fn.emit(e10 + " = sub i32 " + e10a + ", 1");
        fn.emit("store i32 " + e10 + ", ptr " + exp10Addr);
        fn.emit("store i64 0, ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        fn.startBlock(d0RevCond);
        String dj = fn.nextTemp("dj");
        String djLt = fn.nextTemp("djlt");
        fn.emit(dj + " = load i64, ptr " + jAddr);
        fn.emit(djLt + " = icmp ult i64 " + dj + ", " + d0Final);
        fn.emitTerminator("br i1 " + djLt + ", label %" + d0RevBody + ", label %" + restInit);

        fn.startBlock(d0RevBody);
        String d0m1 = fn.nextTemp("d0m1");
        String srcI = fn.nextTemp("srci");
        String st0p = fn.nextTemp("st0p");
        String st0v = fn.nextTemp("st0v");
        String dgp = fn.nextTemp("dgp");
        String ndj = fn.nextTemp("ndj");
        fn.emit(d0m1 + " = sub i64 " + d0Final + ", 1");
        fn.emit(srcI + " = sub i64 " + d0m1 + ", " + dj);
        fn.emit(st0p + " = getelementptr i8, ptr " + t0Arr + ", i64 " + srcI);
        fn.emit(st0v + " = load i8, ptr " + st0p);
        fn.emit(dgp + " = getelementptr i8, ptr " + digsArr + ", i64 " + dj);
        fn.emit("store i8 " + st0v + ", ptr " + dgp);
        fn.emit(ndj + " = add i64 " + dj + ", 1");
        fn.emit("store i64 " + ndj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + d0RevCond);

        // Limbs 1..5 -> 9 digits each
        fn.startBlock(restInit);
        fn.emit("store i64 " + d0Final + ", ptr " + digPosAddr);
        fn.emit("store i64 1, ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        fn.startBlock(restCond);
        String rj = fn.nextTemp("rj");
        String rjLt = fn.nextTemp("rjlt");
        fn.emit(rj + " = load i64, ptr " + jAddr);
        fn.emit(rjLt + " = icmp ult i64 " + rj + ", 6");
        fn.emitTerminator("br i1 " + rjLt + ", label %" + restBody + ", label %" + roundLbl);

        fn.startBlock(restBody);
        String rlp = fn.nextTemp("rlp");
        String rlv = fn.nextTemp("rlv");
        fn.emit(rlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + rj);
        fn.emit(rlv + " = load i64, ptr " + rlp);
        fn.emit("store i64 " + rlv + ", ptr " + curAddr);
        fn.emit("store i64 8, ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restInCond);
        String rk = fn.nextTemp("rk");
        String rkGe0 = fn.nextTemp("rkge0");
        fn.emit(rk + " = load i64, ptr " + kAddr);
        fn.emit(rkGe0 + " = icmp sge i64 " + rk + ", 0");
        fn.emitTerminator("br i1 " + rkGe0 + ", label %" + restInBody + ", label %" + restStep);

        fn.startBlock(restInBody);
        String rc = fn.nextTemp("rc");
        String rq = fn.nextTemp("rq");
        String rr = fn.nextTemp("rr");
        String rr8 = fn.nextTemp("rr8");
        String rdp = fn.nextTemp("rdp");
        String rIdx = fn.nextTemp("ridx");
        String rDst = fn.nextTemp("rdst");
        String nrk = fn.nextTemp("nrk");
        fn.emit(rc + " = load i64, ptr " + curAddr);
        fn.emit(rq + " = udiv i64 " + rc + ", 10");
        fn.emit(rr + " = urem i64 " + rc + ", 10");
        fn.emit(rr8 + " = trunc i64 " + rr + " to i8");
        fn.emit(rdp + " = load i64, ptr " + digPosAddr);
        fn.emit(rIdx + " = add i64 " + rdp + ", " + rk);
        fn.emit(rDst + " = getelementptr i8, ptr " + digsArr + ", i64 " + rIdx);
        fn.emit("store i8 " + rr8 + ", ptr " + rDst);
        fn.emit("store i64 " + rq + ", ptr " + curAddr);
        fn.emit(nrk + " = sub i64 " + rk + ", 1");
        fn.emit("store i64 " + nrk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + restInCond);

        fn.startBlock(restStep);
        String cdp = fn.nextTemp("cdp");
        String ndp = fn.nextTemp("ndp");
        String nrj = fn.nextTemp("nrj");
        fn.emit(cdp + " = load i64, ptr " + digPosAddr);
        fn.emit(ndp + " = add i64 " + cdp + ", 9");
        fn.emit("store i64 " + ndp + ", ptr " + digPosAddr);
        fn.emit(nrj + " = add i64 " + rj + ", 1");
        fn.emit("store i64 " + nrj + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + restCond);

        // Round digs[0..33] using digs[34] >= 5
        fn.startBlock(roundLbl);
        String d34p = fn.nextTemp("d34p");
        String d34 = fn.nextTemp("d34");
        String needRnd = fn.nextTemp("nrnd");
        String rndInit = fn.nextLabel("q.rnd.init");
        String rndCond = fn.nextLabel("q.rnd.cond");
        String rndBody = fn.nextLabel("q.rnd.body");
        String rndWrap = fn.nextLabel("q.rnd.wrap");
        String rndStop = fn.nextLabel("q.rnd.stop");
        String rndCarryOut = fn.nextLabel("q.rnd.cout");
        String rndOverflow = fn.nextLabel("q.rnd.ovf");
        String stripInit = fn.nextLabel("q.strip.init");

        fn.emit(d34p + " = getelementptr i8, ptr " + digsArr + ", i64 34");
        fn.emit(d34 + " = load i8, ptr " + d34p);
        fn.emit(needRnd + " = icmp uge i8 " + d34 + ", 5");
        fn.emitTerminator("br i1 " + needRnd + ", label %" + rndInit + ", label %" + stripInit);

        fn.startBlock(rndInit);
        fn.emit("store i64 33, ptr " + kAddr);
        fn.emit("store i64 1, ptr " + carryAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndCond);
        String rdk = fn.nextTemp("rdk");
        String rdkGe0 = fn.nextTemp("rdkge0");
        fn.emit(rdk + " = load i64, ptr " + kAddr);
        fn.emit(rdkGe0 + " = icmp sge i64 " + rdk + ", 0");
        fn.emitTerminator("br i1 " + rdkGe0 + ", label %" + rndBody + ", label %" + rndCarryOut);

        fn.startBlock(rndBody);
        String rkp = fn.nextTemp("rkp");
        String rkv = fn.nextTemp("rkv");
        String rkInc = fn.nextTemp("rkinc");
        String isTen = fn.nextTemp("isten");
        fn.emit(rkp + " = getelementptr i8, ptr " + digsArr + ", i64 " + rdk);
        fn.emit(rkv + " = load i8, ptr " + rkp);
        fn.emit(rkInc + " = add i8 " + rkv + ", 1");
        fn.emit(isTen + " = icmp eq i8 " + rkInc + ", 10");
        fn.emitTerminator("br i1 " + isTen + ", label %" + rndWrap + ", label %" + rndStop);

        fn.startBlock(rndWrap);
        String nrdk = fn.nextTemp("nrdk");
        fn.emit("store i8 0, ptr " + rkp);
        fn.emit(nrdk + " = sub i64 " + rdk + ", 1");
        fn.emit("store i64 " + nrdk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + rndCond);

        fn.startBlock(rndStop);
        fn.emit("store i8 " + rkInc + ", ptr " + rkp);
        fn.emit("store i64 0, ptr " + carryAddr);
        fn.emitTerminator("br label %" + stripInit);

        fn.startBlock(rndCarryOut);
        String rcOut = fn.nextTemp("rcout");
        String hasCO = fn.nextTemp("hasco");
        fn.emit(rcOut + " = load i64, ptr " + carryAddr);
        fn.emit(hasCO + " = icmp ne i64 " + rcOut + ", 0");
        fn.emitTerminator("br i1 " + hasCO + ", label %" + rndOverflow + ", label %" + stripInit);

        fn.startBlock(rndOverflow);
        // All 34 digits wrapped to 0 -> set digs[0] = 1 and exp10 += 1
        fn.emit("store i8 1, ptr " + digsArr);
        String oe10 = fn.nextTemp("oe10");
        String ne10 = fn.nextTemp("ne10");
        fn.emit(oe10 + " = load i32, ptr " + exp10Addr);
        fn.emit(ne10 + " = add i32 " + oe10 + ", 1");
        fn.emit("store i32 " + ne10 + ", ptr " + exp10Addr);
        fn.emitTerminator("br label %" + stripInit);

        // Strip trailing zeros from digs[0..33]
        fn.startBlock(stripInit);
        fn.emit("store i64 34, ptr " + sigLenAddr);
        String stripCond = fn.nextLabel("q.strip.cond");
        String stripChk = fn.nextLabel("q.strip.chk");
        String stripDec = fn.nextLabel("q.strip.dec");
        String fmtInit = fn.nextLabel("q.fmt.init");
        fn.emitTerminator("br label %" + stripCond);

        fn.startBlock(stripCond);
        String slv = fn.nextTemp("slv");
        String slGt1 = fn.nextTemp("slgt1");
        fn.emit(slv + " = load i64, ptr " + sigLenAddr);
        fn.emit(slGt1 + " = icmp ugt i64 " + slv + ", 1");
        fn.emitTerminator("br i1 " + slGt1 + ", label %" + stripChk + ", label %" + fmtInit);

        fn.startBlock(stripChk);
        String slm1 = fn.nextTemp("slm1");
        String slp = fn.nextTemp("slp");
        String sld = fn.nextTemp("sld");
        String sldz = fn.nextTemp("sldz");
        fn.emit(slm1 + " = sub i64 " + slv + ", 1");
        fn.emit(slp + " = getelementptr i8, ptr " + digsArr + ", i64 " + slm1);
        fn.emit(sld + " = load i8, ptr " + slp);
        fn.emit(sldz + " = icmp eq i8 " + sld + ", 0");
        fn.emitTerminator("br i1 " + sldz + ", label %" + stripDec + ", label %" + fmtInit);

        fn.startBlock(stripDec);
        fn.emit("store i64 " + slm1 + ", ptr " + sigLenAddr);
        fn.emitTerminator("br label %" + stripCond);

        // Format into heap buffer (96 bytes)
        fn.startBlock(fmtInit);
        String buf = fn.nextTemp("buf");
        String sigLen = fn.nextTemp("siglen");
        String e10Fin = fn.nextTemp("e10f");
        fn.emit(buf + " = call ptr @" + LlvmRuntimeEmitter.ARC_ALLOC_UNINIT_FN + "(i64 96, ptr null)");
        fn.emit("store i64 0, ptr " + outPosAddr);
        fn.emit(sigLen + " = load i64, ptr " + sigLenAddr);
        fn.emit(e10Fin + " = load i32, ptr " + exp10Addr);

        String signWriteLbl = fn.nextLabel("q.fmt.sign");
        String modeDecideLbl = fn.nextLabel("q.fmt.mode");
        fn.emitTerminator("br i1 " + sign + ", label %" + signWriteLbl + ", label %" + modeDecideLbl);

        fn.startBlock(signWriteLbl);
        emitAppendByte(fn, buf, outPosAddr, "45");
        fn.emitTerminator("br label %" + modeDecideLbl);

        fn.startBlock(modeDecideLbl);
        String geM4 = fn.nextTemp("gem4");
        String lt34 = fn.nextTemp("lt34");
        String useFixed = fn.nextTemp("usefix");
        String fixedLbl = fn.nextLabel("q.fmt.fix");
        String sciLbl = fn.nextLabel("q.fmt.sci");
        String doneLbl = fn.nextLabel("q.fmt.done");
        fn.emit(geM4 + " = icmp sge i32 " + e10Fin + ", -4");
        fn.emit(lt34 + " = icmp slt i32 " + e10Fin + ", 34");
        fn.emit(useFixed + " = and i1 " + geM4 + ", " + lt34);
        fn.emitTerminator("br i1 " + useFixed + ", label %" + fixedLbl + ", label %" + sciLbl);

        // Fixed notation
        fn.startBlock(fixedLbl);
        String e10Lt0 = fn.nextTemp("e10lt0");
        String fixSmallLbl = fn.nextLabel("q.fix.small");
        String fixGe0Lbl = fn.nextLabel("q.fix.ge0");
        String fixIntLbl = fn.nextLabel("q.fix.int");
        String fixFracLbl = fn.nextLabel("q.fix.frac");
        fn.emit(e10Lt0 + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Lt0 + ", label %" + fixSmallLbl + ", label %" + fixGe0Lbl);

        // 0.000...<digs>
        fn.startBlock(fixSmallLbl);
        emitAppendByte(fn, buf, outPosAddr, "48"); // '0'
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        String negE10 = fn.nextTemp("ne10");
        String leadZ32 = fn.nextTemp("lz32");
        String leadZ64 = fn.nextTemp("lz64");
        fn.emit(negE10 + " = sub i32 0, " + e10Fin);
        fn.emit(leadZ32 + " = sub i32 " + negE10 + ", 1");
        fn.emit(leadZ64 + " = zext i32 " + leadZ32 + " to i64");
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", leadZ64, jAddr);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(fixGe0Lbl);
        String e10Ext = fn.nextTemp("e10ext");
        String sigM1 = fn.nextTemp("sigm1");
        String isIntFmt = fn.nextTemp("isint");
        fn.emit(e10Ext + " = sext i32 " + e10Fin + " to i64");
        fn.emit(sigM1 + " = sub i64 " + sigLen + ", 1");
        fn.emit(isIntFmt + " = icmp sge i64 " + e10Ext + ", " + sigM1);
        fn.emitTerminator("br i1 " + isIntFmt + ", label %" + fixIntLbl + ", label %" + fixFracLbl);

        // <digs>000...
        fn.startBlock(fixIntLbl);
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", sigLen, jAddr);
        String trailZ = fn.nextTemp("tz");
        fn.emit(trailZ + " = sub i64 " + e10Ext + ", " + sigM1);
        emitAppendRepeatedByte(fn, buf, outPosAddr, "48", trailZ, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // <digs[0..dotPos)>.<digs[dotPos..sigLen)>
        fn.startBlock(fixFracLbl);
        String dotPos = fn.nextTemp("dotpos");
        fn.emit(dotPos + " = add i64 " + e10Ext + ", 1");
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "0", dotPos, jAddr);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, dotPos, sigLen, jAddr);
        fn.emitTerminator("br label %" + doneLbl);

        // Scientific notation: d[.ddd...]e[+/-]ee...
        fn.startBlock(sciLbl);
        String d0b = fn.nextTemp("d0b");
        String d0ch = fn.nextTemp("d0ch");
        String hasMoreDigs = fn.nextTemp("hmd");
        String sciFracLbl = fn.nextLabel("q.sci.frac");
        String sciExpLbl = fn.nextLabel("q.sci.exp");
        fn.emit(d0b + " = load i8, ptr " + digsArr);
        fn.emit(d0ch + " = add i8 " + d0b + ", 48");
        emitAppendByte(fn, buf, outPosAddr, d0ch);
        fn.emit(hasMoreDigs + " = icmp ugt i64 " + sigLen + ", 1");
        fn.emitTerminator("br i1 " + hasMoreDigs + ", label %" + sciFracLbl + ", label %" + sciExpLbl);

        fn.startBlock(sciFracLbl);
        emitAppendByte(fn, buf, outPosAddr, "46"); // '.'
        emitAppendDigitsRange(fn, buf, outPosAddr, digsArr, "1", sigLen, jAddr);
        fn.emitTerminator("br label %" + sciExpLbl);

        fn.startBlock(sciExpLbl);
        emitAppendByte(fn, buf, outPosAddr, "101"); // 'e'
        String eNeg = fn.nextTemp("eneg");
        String eSignCh = fn.nextTemp("esch");
        String eNegVal = fn.nextTemp("env");
        String eAbs32 = fn.nextTemp("ea32");
        String eAbs64 = fn.nextTemp("ea64");
        fn.emit(eNeg + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emit(eSignCh + " = select i1 " + eNeg + ", i8 45, i8 43"); // '-' : '+'
        emitAppendByte(fn, buf, outPosAddr, eSignCh);
        fn.emit(eNegVal + " = sub i32 0, " + e10Fin);
        fn.emit(eAbs32 + " = select i1 " + eNeg + ", i32 " + eNegVal + ", i32 " + e10Fin);
        fn.emit(eAbs64 + " = zext i32 " + eAbs32 + " to i64");
        fn.emit("store i64 " + eAbs64 + ", ptr " + curAddr);
        fn.emit("store i64 0, ptr " + eLenAddr);

        String eLoop = fn.nextLabel("q.exp.loop");
        String ePadChk = fn.nextLabel("q.exp.pchk");
        String ePadZero = fn.nextLabel("q.exp.p0");
        String eEmitInit = fn.nextLabel("q.exp.einit");
        String eEmitCond = fn.nextLabel("q.exp.econd");
        String eEmitBody = fn.nextLabel("q.exp.ebody");
        fn.emitTerminator("br label %" + eLoop);

        fn.startBlock(eLoop);
        String ec = fn.nextTemp("ec");
        String eq = fn.nextTemp("eq");
        String er = fn.nextTemp("er");
        String er8 = fn.nextTemp("er8");
        String erch = fn.nextTemp("erch");
        String el = fn.nextTemp("el");
        String ep = fn.nextTemp("ep");
        String enl = fn.nextTemp("enl");
        String emore = fn.nextTemp("emore");
        fn.emit(ec + " = load i64, ptr " + curAddr);
        fn.emit(eq + " = udiv i64 " + ec + ", 10");
        fn.emit(er + " = urem i64 " + ec + ", 10");
        fn.emit(er8 + " = trunc i64 " + er + " to i8");
        fn.emit(erch + " = add i8 " + er8 + ", 48");
        fn.emit(el + " = load i64, ptr " + eLenAddr);
        fn.emit(ep + " = getelementptr i8, ptr " + ebufArr + ", i64 " + el);
        fn.emit("store i8 " + erch + ", ptr " + ep);
        fn.emit(enl + " = add i64 " + el + ", 1");
        fn.emit("store i64 " + enl + ", ptr " + eLenAddr);
        fn.emit("store i64 " + eq + ", ptr " + curAddr);
        fn.emit(emore + " = icmp ne i64 " + eq + ", 0");
        fn.emitTerminator("br i1 " + emore + ", label %" + eLoop + ", label %" + ePadChk);

        fn.startBlock(ePadChk);
        String elFin = fn.nextTemp("elfin");
        String needPad = fn.nextTemp("npad");
        fn.emit(elFin + " = load i64, ptr " + eLenAddr);
        fn.emit(needPad + " = icmp ult i64 " + elFin + ", 2");
        fn.emitTerminator("br i1 " + needPad + ", label %" + ePadZero + ", label %" + eEmitInit);

        fn.startBlock(ePadZero);
        emitAppendByte(fn, buf, outPosAddr, "48");
        fn.emitTerminator("br label %" + eEmitInit);

        fn.startBlock(eEmitInit);
        String elM1 = fn.nextTemp("elm1");
        fn.emit(elM1 + " = sub i64 " + elFin + ", 1");
        fn.emit("store i64 " + elM1 + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        fn.startBlock(eEmitCond);
        String ej = fn.nextTemp("ej");
        String ejGe0 = fn.nextTemp("ejge0");
        fn.emit(ej + " = load i64, ptr " + jAddr);
        fn.emit(ejGe0 + " = icmp sge i64 " + ej + ", 0");
        fn.emitTerminator("br i1 " + ejGe0 + ", label %" + eEmitBody + ", label %" + doneLbl);

        fn.startBlock(eEmitBody);
        String ebp = fn.nextTemp("ebp");
        String ebch = fn.nextTemp("ebch");
        String nej = fn.nextTemp("nej");
        fn.emit(ebp + " = getelementptr i8, ptr " + ebufArr + ", i64 " + ej);
        fn.emit(ebch + " = load i8, ptr " + ebp);
        emitAppendByte(fn, buf, outPosAddr, ebch);
        fn.emit(nej + " = sub i64 " + ej + ", 1");
        fn.emit("store i64 " + nej + ", ptr " + jAddr);
        fn.emitTerminator("br label %" + eEmitCond);

        // Null-terminate and return { ptr, i64 }
        fn.startBlock(doneLbl);
        String finalLen = fn.nextTemp("flen");
        String nulPtr = fn.nextTemp("nul");
        fn.emit(finalLen + " = load i64, ptr " + outPosAddr);
        fn.emit(nulPtr + " = getelementptr i8, ptr " + buf + ", i64 " + finalLen);
        fn.emit("store i8 0, ptr " + nulPtr);
        String packed = packSlice(fn, buf, finalLen, "qs");
        fn.emitTerminator("ret " + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + packed);
        module.addFunction(fn);
    }


    private void emitShiftLimbsLeft(FunctionBuilder fn, String limbsArr, String scaleAddr) {
        for (int idx = 0; idx < 8; idx++) {
            String sp = fn.nextTemp("sp");
            String sv = fn.nextTemp("sv");
            String dp = fn.nextTemp("dp");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx + 1));
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        String lastP = fn.nextTemp("lp8");
        fn.emit(lastP + " = getelementptr i64, ptr " + limbsArr + ", i64 8");
        fn.emit("store i64 0, ptr " + lastP);
        String sc1 = fn.nextTemp("sc1");
        String sc2 = fn.nextTemp("sc2");
        fn.emit(sc1 + " = load i32, ptr " + scaleAddr);
        fn.emit(sc2 + " = sub i32 " + sc1 + ", 1");
        fn.emit("store i32 " + sc2 + ", ptr " + scaleAddr);
    }


    private void emitAppendByte(FunctionBuilder fn, String buf, String outPosAddr, String byteOperand) {
        String p = fn.nextTemp("op");
        String dst = fn.nextTemp("od");
        String np = fn.nextTemp("nop");
        fn.emit(p + " = load i64, ptr " + outPosAddr);
        fn.emit(dst + " = getelementptr i8, ptr " + buf + ", i64 " + p);
        fn.emit("store i8 " + byteOperand + ", ptr " + dst);
        fn.emit(np + " = add i64 " + p + ", 1");
        fn.emit("store i64 " + np + ", ptr " + outPosAddr);
    }


    private void emitAppendRepeatedByte(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String byteOperand,
            String countOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.rep.cond");
        String bodyLbl = fn.nextLabel("q.rep.body");
        String endLbl = fn.nextLabel("q.rep.end");
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("ri");
        String cmp = fn.nextTemp("rcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + countOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        emitAppendByte(fn, buf, outPosAddr, byteOperand);
        String ni = fn.nextTemp("rni");
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }


    private void emitAppendDigitsRange(
            FunctionBuilder fn,
            String buf,
            String outPosAddr,
            String digsArr,
            String startOperand,
            String endOperand,
            String idxAddr
    ) {
        String condLbl = fn.nextLabel("q.dr.cond");
        String bodyLbl = fn.nextLabel("q.dr.body");
        String endLbl = fn.nextLabel("q.dr.end");
        fn.emit("store i64 " + startOperand + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(condLbl);
        String i = fn.nextTemp("di");
        String cmp = fn.nextTemp("dcmp");
        fn.emit(i + " = load i64, ptr " + idxAddr);
        fn.emit(cmp + " = icmp ult i64 " + i + ", " + endOperand);
        fn.emitTerminator("br i1 " + cmp + ", label %" + bodyLbl + ", label %" + endLbl);

        fn.startBlock(bodyLbl);
        String dp = fn.nextTemp("ddp");
        String dv = fn.nextTemp("ddv");
        String ch = fn.nextTemp("dch");
        String ni = fn.nextTemp("dni");
        fn.emit(dp + " = getelementptr i8, ptr " + digsArr + ", i64 " + i);
        fn.emit(dv + " = load i8, ptr " + dp);
        fn.emit(ch + " = add i8 " + dv + ", 48");
        emitAppendByte(fn, buf, outPosAddr, ch);
        fn.emit(ni + " = add i64 " + i + ", 1");
        fn.emit("store i64 " + ni + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + condLbl);

        fn.startBlock(endLbl);
    }


    /**
     * Exact pure-LLVM-IR IEEE 754 decimal-to-binary parser returning raw bit pattern in {@code i128}.
     * Supports {@code half} (5, 10), {@code float} (8, 23),
     * {@code double} (11, 52), and {@code decimal}/{@code fp128} (15, 112) with 448-bit internal
     * precision (exact up to 130+ significant decimal digits + sticky bit, exact ties-to-even,
     * full binary128 exponent range 1e-4966..1.1897e+4932, plus NaN/Infinity/-Infinity/-0).
     */
    void emitParseIeeeBitsHelper() {
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        StringGlobal nanStr = module.internString("NaN");
        StringGlobal infStr = module.internString("Infinity");
        module.addGlobalDefinition(
                "@__mar_pow5_tbl = internal constant [14 x i64] [ "
                        + "i64 1, i64 5, i64 25, i64 125, i64 625, i64 3125, i64 15625, "
                        + "i64 78125, i64 390625, i64 1953125, i64 9765625, i64 48828125, "
                        + "i64 244140625, i64 1220703125 ]"
        );

        FunctionBuilder fn = new FunctionBuilder(
                "define internal i128 @" + PARSE_IEEE_BITS_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, i32 %expBits, i32 %fracBits)"
        );

        String limbsArr = fn.emitEntryAlloca("[7 x i64]", "limbs");
        String idxAddr = fn.emitEntryAlloca("i64", "idx");
        String signAddr = fn.emitEntryAlloca("i1", "sign");
        String sigDigAddr = fn.emitEntryAlloca("i32", "sigdig");
        String totDigAddr = fn.emitEntryAlloca("i32", "totdig");
        String inFracAddr = fn.emitEntryAlloca("i1", "infrac");
        String e10Addr = fn.emitEntryAlloca("i32", "e10");
        String stickyAddr = fn.emitEntryAlloca("i1", "sticky");
        String expNegAddr = fn.emitEntryAlloca("i1", "expneg");
        String expValAddr = fn.emitEntryAlloca("i32", "expval");
        String expDigAddr = fn.emitEntryAlloca("i32", "expdig");
        String e2Addr = fn.emitEntryAlloca("i32", "e2");
        String rem5Addr = fn.emitEntryAlloca("i32", "rem5");
        String carryAddr = fn.emitEntryAlloca("i128", "carry");
        String kAddr = fn.emitEntryAlloca("i64", "k");

        // Precompute format parameters
        String em1 = fn.nextTemp("em1");
        String shBias = fn.nextTemp("shbias");
        String bias = fn.nextTemp("bias");
        String minExp = fn.nextTemp("minexp");
        String infExpSh = fn.nextTemp("infsh");
        String infExp32 = fn.nextTemp("infexp32");
        String infExp128 = fn.nextTemp("infexp128");
        String totBits32 = fn.nextTemp("tbits32");
        String totBits128 = fn.nextTemp("tbits128");
        String fracBits128 = fn.nextTemp("fbits128");
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(shBias + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + shBias + ", 1");
        fn.emit(minExp + " = sub i32 1, " + bias);
        fn.emit(infExpSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infExpSh + ", 1");
        fn.emit(infExp128 + " = zext i32 " + infExp32 + " to i128");
        fn.emit(totBits32 + " = add i32 %expBits, %fracBits");
        fn.emit(totBits128 + " = zext i32 " + totBits32 + " to i128");
        fn.emit(fracBits128 + " = zext i32 %fracBits to i128");

        String ptr = fn.nextTemp("p");
        String len = fn.nextTemp("len");
        String isEmpty = fn.nextTemp("empty");
        String failLbl = fn.nextLabel("pf.fail");
        String startLbl = fn.nextLabel("pf.start");
        String signDoneLbl = fn.nextLabel("pf.signdone");
        String chkNanLbl = fn.nextLabel("pf.chknan");
        String retNanLbl = fn.nextLabel("pf.retnan");
        String chkInfLbl = fn.nextLabel("pf.chkinf");
        String retInfLbl = fn.nextLabel("pf.retinf");
        String retZeroLbl = fn.nextLabel("pf.retzero");
        String parseInitLbl = fn.nextLabel("pf.pinit");

        fn.emit(ptr + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 0");
        fn.emit(len + " = extractvalue " + LlvmTypeMapper.SLICE_LLVM_TYPE + " %s, 1");
        fn.emit(isEmpty + " = icmp eq i64 " + len + ", 0");
        fn.emitTerminator("br i1 " + isEmpty + ", label %" + failLbl + ", label %" + startLbl);

        fn.startBlock(startLbl);
        fn.emit("store i64 0, ptr " + idxAddr);
        fn.emit("store i1 false, ptr " + signAddr);
        String c0 = fn.nextTemp("c0");
        String isMin = fn.nextTemp("ismin");
        String setMinLbl = fn.nextLabel("pf.setmin");
        String chkPlusLbl = fn.nextLabel("pf.chkplus");
        String setPlusLbl = fn.nextLabel("pf.setplus");
        fn.emit(c0 + " = load i8, ptr " + ptr);
        fn.emit(isMin + " = icmp eq i8 " + c0 + ", 45");
        fn.emitTerminator("br i1 " + isMin + ", label %" + setMinLbl + ", label %" + chkPlusLbl);

        fn.startBlock(setMinLbl);
        fn.emit("store i1 true, ptr " + signAddr);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + signDoneLbl);

        fn.startBlock(chkPlusLbl);
        String isPl = fn.nextTemp("ispl");
        fn.emit(isPl + " = icmp eq i8 " + c0 + ", 43");
        fn.emitTerminator("br i1 " + isPl + ", label %" + setPlusLbl + ", label %" + signDoneLbl);

        fn.startBlock(setPlusLbl);
        fn.emit("store i64 1, ptr " + idxAddr);
        fn.emitTerminator("br label %" + signDoneLbl);

        // Check NaN / Infinity
        fn.startBlock(signDoneLbl);
        String sIdx = fn.nextTemp("sidx");
        String remPtr = fn.nextTemp("remp");
        String remLen = fn.nextTemp("reml");
        fn.emit(sIdx + " = load i64, ptr " + idxAddr);
        fn.emit(remPtr + " = getelementptr i8, ptr " + ptr + ", i64 " + sIdx);
        fn.emit(remLen + " = sub i64 " + len + ", " + sIdx);
        String remSlice = packSlice(fn, remPtr, remLen, "rems");
        fn.emitTerminator("br label %" + chkNanLbl);

        fn.startBlock(chkNanLbl);
        LlvmValue nanV = buildConstantStringValue(nanStr, fn);
        String isNanStr = fn.nextTemp("isns");
        fn.emit(isNanStr + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + remSlice + ", " + nanV.typed() + ")");
        fn.emitTerminator("br i1 " + isNanStr + ", label %" + retNanLbl + ", label %" + chkInfLbl);

        fn.startBlock(retNanLbl);
        String nanExpP = fn.nextTemp("nanep");
        String fbm1 = fn.nextTemp("fbm1");
        String qbit = fn.nextTemp("qbit");
        String nanBits = fn.nextTemp("nanb");
        fn.emit(nanExpP + " = shl i128 " + infExp128 + ", " + fracBits128);
        fn.emit(fbm1 + " = sub i128 " + fracBits128 + ", 1");
        fn.emit(qbit + " = shl i128 1, " + fbm1);
        fn.emit(nanBits + " = or i128 " + nanExpP + ", " + qbit);
        fn.emitTerminator("ret i128 " + nanBits);

        fn.startBlock(chkInfLbl);
        LlvmValue infV = buildConstantStringValue(infStr, fn);
        String isInfStr = fn.nextTemp("isis");
        fn.emit(isInfStr + " = call i1 @" + STR_EQ_FN + "(" + LlvmTypeMapper.SLICE_LLVM_TYPE + " " + remSlice + ", " + infV.typed() + ")");
        fn.emitTerminator("br i1 " + isInfStr + ", label %" + retInfLbl + ", label %" + parseInitLbl);

        // Parse mantissa digits
        fn.startBlock(parseInitLbl);
        for (int idx = 0; idx < 7; idx++) {
            String lp = fn.nextTemp("lp");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit("store i64 0, ptr " + lp);
        }
        fn.emit("store i32 0, ptr " + sigDigAddr);
        fn.emit("store i32 0, ptr " + totDigAddr);
        fn.emit("store i1 false, ptr " + inFracAddr);
        fn.emit("store i32 0, ptr " + e10Addr);
        fn.emit("store i1 false, ptr " + stickyAddr);

        String mLoop = fn.nextLabel("pf.mloop");
        String mBody = fn.nextLabel("pf.mbody");
        String mDig = fn.nextLabel("pf.mdig");
        String mLeadZ = fn.nextLabel("pf.mlz");
        String mAccum = fn.nextLabel("pf.macc");
        String mMulLoop = fn.nextLabel("pf.mmul");
        String mMulBody = fn.nextLabel("pf.mmulb");
        String mMulDone = fn.nextLabel("pf.mmuld");
        String mExcess = fn.nextLabel("pf.mexc");
        String mStep = fn.nextLabel("pf.mstep");
        String mChkDot = fn.nextLabel("pf.mdot");
        String mAfter = fn.nextLabel("pf.mafter");
        fn.emitTerminator("br label %" + mLoop);

        fn.startBlock(mLoop);
        String mi = fn.nextTemp("mi");
        String mMore = fn.nextTemp("mmore");
        fn.emit(mi + " = load i64, ptr " + idxAddr);
        fn.emit(mMore + " = icmp ult i64 " + mi + ", " + len);
        fn.emitTerminator("br i1 " + mMore + ", label %" + mBody + ", label %" + mAfter);

        fn.startBlock(mBody);
        String mcp = fn.nextTemp("mcp");
        String mch = fn.nextTemp("mch");
        String mge0 = fn.nextTemp("mge0");
        String mle9 = fn.nextTemp("mle9");
        String misd = fn.nextTemp("misd");
        fn.emit(mcp + " = getelementptr i8, ptr " + ptr + ", i64 " + mi);
        fn.emit(mch + " = load i8, ptr " + mcp);
        fn.emit(mge0 + " = icmp uge i8 " + mch + ", 48");
        fn.emit(mle9 + " = icmp ule i8 " + mch + ", 57");
        fn.emit(misd + " = and i1 " + mge0 + ", " + mle9);
        fn.emitTerminator("br i1 " + misd + ", label %" + mDig + ", label %" + mChkDot);

        fn.startBlock(mDig);
        String md8 = fn.nextTemp("md8");
        String md128 = fn.nextTemp("md128");
        String td0 = fn.nextTemp("td0");
        String td1 = fn.nextTemp("td1");
        String sd0 = fn.nextTemp("sd0");
        String sdZero = fn.nextTemp("sdz");
        String dZero = fn.nextTemp("dz");
        String isLeadZero = fn.nextTemp("ilz");
        String chkLim = fn.nextLabel("pf.chklim");
        fn.emit(md8 + " = sub i8 " + mch + ", 48");
        fn.emit(md128 + " = zext i8 " + md8 + " to i128");
        fn.emit(td0 + " = load i32, ptr " + totDigAddr);
        fn.emit(td1 + " = add i32 " + td0 + ", 1");
        fn.emit("store i32 " + td1 + ", ptr " + totDigAddr);
        fn.emit(sd0 + " = load i32, ptr " + sigDigAddr);
        fn.emit(sdZero + " = icmp eq i32 " + sd0 + ", 0");
        fn.emit(dZero + " = icmp eq i8 " + md8 + ", 0");
        fn.emit(isLeadZero + " = and i1 " + sdZero + ", " + dZero);
        fn.emitTerminator("br i1 " + isLeadZero + ", label %" + mLeadZ + ", label %" + chkLim);

        fn.startBlock(mLeadZ);
        String inf0 = fn.nextTemp("inf0");
        String e0 = fn.nextTemp("e0");
        String em1v = fn.nextTemp("em1v");
        String e0n = fn.nextTemp("e0n");
        fn.emit(inf0 + " = load i1, ptr " + inFracAddr);
        fn.emit(e0 + " = load i32, ptr " + e10Addr);
        fn.emit(em1v + " = sub i32 " + e0 + ", 1");
        fn.emit(e0n + " = select i1 " + inf0 + ", i32 " + em1v + ", i32 " + e0);
        fn.emit("store i32 " + e0n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(chkLim);
        String lt130 = fn.nextTemp("lt130");
        fn.emit(lt130 + " = icmp slt i32 " + sd0 + ", 130");
        fn.emitTerminator("br i1 " + lt130 + ", label %" + mAccum + ", label %" + mExcess);

        fn.startBlock(mAccum);
        fn.emit("store i128 " + md128 + ", ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + kAddr);
        fn.emitTerminator("br label %" + mMulLoop);

        fn.startBlock(mMulLoop);
        String mk = fn.nextTemp("mk");
        String mkLt = fn.nextTemp("mklt");
        fn.emit(mk + " = load i64, ptr " + kAddr);
        fn.emit(mkLt + " = icmp ult i64 " + mk + ", 7");
        fn.emitTerminator("br i1 " + mkLt + ", label %" + mMulBody + ", label %" + mMulDone);

        fn.startBlock(mMulBody);
        String mlp = fn.nextTemp("mlp");
        String mlv = fn.nextTemp("mlv");
        String ml128 = fn.nextTemp("ml128");
        String ml10 = fn.nextTemp("ml10");
        String mcr = fn.nextTemp("mcr");
        String msum = fn.nextTemp("msum");
        String mlo = fn.nextTemp("mlo");
        String mhi = fn.nextTemp("mhi");
        String nmk = fn.nextTemp("nmk");
        fn.emit(mlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + mk);
        fn.emit(mlv + " = load i64, ptr " + mlp);
        fn.emit(ml128 + " = zext i64 " + mlv + " to i128");
        fn.emit(ml10 + " = mul i128 " + ml128 + ", 10");
        fn.emit(mcr + " = load i128, ptr " + carryAddr);
        fn.emit(msum + " = add i128 " + ml10 + ", " + mcr);
        fn.emit(mlo + " = trunc i128 " + msum + " to i64");
        fn.emit(mhi + " = lshr i128 " + msum + ", 64");
        fn.emit("store i64 " + mlo + ", ptr " + mlp);
        fn.emit("store i128 " + mhi + ", ptr " + carryAddr);
        fn.emit(nmk + " = add i64 " + mk + ", 1");
        fn.emit("store i64 " + nmk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + mMulLoop);

        fn.startBlock(mMulDone);
        String sd1 = fn.nextTemp("sd1");
        String inf1 = fn.nextTemp("inf1");
        String e1 = fn.nextTemp("e1");
        String e1m = fn.nextTemp("e1m");
        String e1n = fn.nextTemp("e1n");
        fn.emit(sd1 + " = add i32 " + sd0 + ", 1");
        fn.emit("store i32 " + sd1 + ", ptr " + sigDigAddr);
        fn.emit(inf1 + " = load i1, ptr " + inFracAddr);
        fn.emit(e1 + " = load i32, ptr " + e10Addr);
        fn.emit(e1m + " = sub i32 " + e1 + ", 1");
        fn.emit(e1n + " = select i1 " + inf1 + ", i32 " + e1m + ", i32 " + e1);
        fn.emit("store i32 " + e1n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mExcess);
        String dNz = fn.nextTemp("dnz");
        String ost = fn.nextTemp("ost");
        String nst = fn.nextTemp("nst");
        String inf2 = fn.nextTemp("inf2");
        String e2v0 = fn.nextTemp("e2v0");
        String e2p = fn.nextTemp("e2p");
        String e2n = fn.nextTemp("e2n");
        fn.emit(dNz + " = icmp ne i8 " + md8 + ", 0");
        fn.emit(ost + " = load i1, ptr " + stickyAddr);
        fn.emit(nst + " = or i1 " + ost + ", " + dNz);
        fn.emit("store i1 " + nst + ", ptr " + stickyAddr);
        fn.emit(inf2 + " = load i1, ptr " + inFracAddr);
        fn.emit(e2v0 + " = load i32, ptr " + e10Addr);
        fn.emit(e2p + " = add i32 " + e2v0 + ", 1");
        fn.emit(e2n + " = select i1 " + inf2 + ", i32 " + e2v0 + ", i32 " + e2p);
        fn.emit("store i32 " + e2n + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mChkDot);
        String isDot = fn.nextTemp("isdot");
        String alreadyF = fn.nextTemp("alrf");
        String notF = fn.nextTemp("notf");
        String takeDot = fn.nextTemp("tkdot");
        String setDotLbl = fn.nextLabel("pf.setdot");
        fn.emit(isDot + " = icmp eq i8 " + mch + ", 46");
        fn.emit(alreadyF + " = load i1, ptr " + inFracAddr);
        fn.emit(notF + " = xor i1 " + alreadyF + ", true");
        fn.emit(takeDot + " = and i1 " + isDot + ", " + notF);
        fn.emitTerminator("br i1 " + takeDot + ", label %" + setDotLbl + ", label %" + mAfter);

        fn.startBlock(setDotLbl);
        fn.emit("store i1 true, ptr " + inFracAddr);
        fn.emitTerminator("br label %" + mStep);

        fn.startBlock(mStep);
        String nmi = fn.nextTemp("nmi");
        fn.emit(nmi + " = add i64 " + mi + ", 1");
        fn.emit("store i64 " + nmi + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + mLoop);

        // After mantissa: require totDigits > 0, parse optional exponent
        fn.startBlock(mAfter);
        String finTd = fn.nextTemp("fintd");
        String hasAnyDig = fn.nextTemp("hadig");
        String chkExpLbl = fn.nextLabel("pf.chkexp");
        String expStartLbl = fn.nextLabel("pf.expst");
        String expDoneLbl = fn.nextLabel("pf.expdn");
        fn.emit(finTd + " = load i32, ptr " + totDigAddr);
        fn.emit(hasAnyDig + " = icmp sgt i32 " + finTd + ", 0");
        fn.emitTerminator("br i1 " + hasAnyDig + ", label %" + chkExpLbl + ", label %" + failLbl);

        fn.startBlock(chkExpLbl);
        String ei0 = fn.nextTemp("ei0");
        String hasRem = fn.nextTemp("hrem");
        String chkEChar = fn.nextLabel("pf.chke");
        fn.emit(ei0 + " = load i64, ptr " + idxAddr);
        fn.emit(hasRem + " = icmp ult i64 " + ei0 + ", " + len);
        fn.emitTerminator("br i1 " + hasRem + ", label %" + chkEChar + ", label %" + expDoneLbl);

        fn.startBlock(chkEChar);
        String ecp = fn.nextTemp("ecp");
        String ech = fn.nextTemp("ech");
        String isLoE = fn.nextTemp("isloe");
        String isHiE = fn.nextTemp("ishie");
        String isE = fn.nextTemp("ise");
        fn.emit(ecp + " = getelementptr i8, ptr " + ptr + ", i64 " + ei0);
        fn.emit(ech + " = load i8, ptr " + ecp);
        fn.emit(isLoE + " = icmp eq i8 " + ech + ", 101");
        fn.emit(isHiE + " = icmp eq i8 " + ech + ", 69");
        fn.emit(isE + " = or i1 " + isLoE + ", " + isHiE);
        fn.emitTerminator("br i1 " + isE + ", label %" + expStartLbl + ", label %" + failLbl);

        fn.startBlock(expStartLbl);
        String ei1 = fn.nextTemp("ei1");
        String expHasMore = fn.nextTemp("ehm");
        String expSignChk = fn.nextLabel("pf.esgn");
        String expLoop = fn.nextLabel("pf.eloop");
        String expBody = fn.nextLabel("pf.ebody");
        String expApply = fn.nextLabel("pf.eapp");
        fn.emit(ei1 + " = add i64 " + ei0 + ", 1");
        fn.emit("store i64 " + ei1 + ", ptr " + idxAddr);
        fn.emit("store i1 false, ptr " + expNegAddr);
        fn.emit("store i32 0, ptr " + expValAddr);
        fn.emit("store i32 0, ptr " + expDigAddr);
        fn.emit(expHasMore + " = icmp ult i64 " + ei1 + ", " + len);
        fn.emitTerminator("br i1 " + expHasMore + ", label %" + expSignChk + ", label %" + failLbl);

        fn.startBlock(expSignChk);
        String escp = fn.nextTemp("escp");
        String esch = fn.nextTemp("esch");
        String esMin = fn.nextTemp("esmin");
        String esPl = fn.nextTemp("espl");
        String esAny = fn.nextTemp("esany");
        String ei2 = fn.nextTemp("ei2");
        String eiNext = fn.nextTemp("ein");
        fn.emit(escp + " = getelementptr i8, ptr " + ptr + ", i64 " + ei1);
        fn.emit(esch + " = load i8, ptr " + escp);
        fn.emit(esMin + " = icmp eq i8 " + esch + ", 45");
        fn.emit(esPl + " = icmp eq i8 " + esch + ", 43");
        fn.emit(esAny + " = or i1 " + esMin + ", " + esPl);
        fn.emit("store i1 " + esMin + ", ptr " + expNegAddr);
        fn.emit(ei2 + " = add i64 " + ei1 + ", 1");
        fn.emit(eiNext + " = select i1 " + esAny + ", i64 " + ei2 + ", i64 " + ei1);
        fn.emit("store i64 " + eiNext + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + expLoop);

        fn.startBlock(expLoop);
        String eli = fn.nextTemp("eli");
        String elMore = fn.nextTemp("elmore");
        fn.emit(eli + " = load i64, ptr " + idxAddr);
        fn.emit(elMore + " = icmp ult i64 " + eli + ", " + len);
        fn.emitTerminator("br i1 " + elMore + ", label %" + expBody + ", label %" + expApply);

        fn.startBlock(expBody);
        String edcp = fn.nextTemp("edcp");
        String edch = fn.nextTemp("edch");
        String edge0 = fn.nextTemp("edge0");
        String edle9 = fn.nextTemp("edle9");
        String edisd = fn.nextTemp("edisd");
        String expDigOk = fn.nextLabel("pf.edok");
        fn.emit(edcp + " = getelementptr i8, ptr " + ptr + ", i64 " + eli);
        fn.emit(edch + " = load i8, ptr " + edcp);
        fn.emit(edge0 + " = icmp uge i8 " + edch + ", 48");
        fn.emit(edle9 + " = icmp ule i8 " + edch + ", 57");
        fn.emit(edisd + " = and i1 " + edge0 + ", " + edle9);
        fn.emitTerminator("br i1 " + edisd + ", label %" + expDigOk + ", label %" + failLbl);

        fn.startBlock(expDigOk);
        String edg0 = fn.nextTemp("edg0");
        String edg1 = fn.nextTemp("edg1");
        String ev0 = fn.nextTemp("ev0");
        String evLt = fn.nextTemp("evlt");
        String ed8 = fn.nextTemp("ed8");
        String ed32 = fn.nextTemp("ed32");
        String ev10 = fn.nextTemp("ev10");
        String evAdd = fn.nextTemp("evadd");
        String ev1 = fn.nextTemp("ev1");
        String neli = fn.nextTemp("neli");
        fn.emit(edg0 + " = load i32, ptr " + expDigAddr);
        fn.emit(edg1 + " = add i32 " + edg0 + ", 1");
        fn.emit("store i32 " + edg1 + ", ptr " + expDigAddr);
        fn.emit(ev0 + " = load i32, ptr " + expValAddr);
        fn.emit(evLt + " = icmp slt i32 " + ev0 + ", 1000000");
        fn.emit(ed8 + " = sub i8 " + edch + ", 48");
        fn.emit(ed32 + " = zext i8 " + ed8 + " to i32");
        fn.emit(ev10 + " = mul i32 " + ev0 + ", 10");
        fn.emit(evAdd + " = add i32 " + ev10 + ", " + ed32);
        fn.emit(ev1 + " = select i1 " + evLt + ", i32 " + evAdd + ", i32 " + ev0);
        fn.emit("store i32 " + ev1 + ", ptr " + expValAddr);
        fn.emit(neli + " = add i64 " + eli + ", 1");
        fn.emit("store i64 " + neli + ", ptr " + idxAddr);
        fn.emitTerminator("br label %" + expLoop);

        fn.startBlock(expApply);
        String finEd = fn.nextTemp("fined");
        String hasEd = fn.nextTemp("hased");
        String expApplyOk = fn.nextLabel("pf.eappok");
        fn.emit(finEd + " = load i32, ptr " + expDigAddr);
        fn.emit(hasEd + " = icmp sgt i32 " + finEd + ", 0");
        fn.emitTerminator("br i1 " + hasEd + ", label %" + expApplyOk + ", label %" + failLbl);

        fn.startBlock(expApplyOk);
        String fev = fn.nextTemp("fev");
        String fen = fn.nextTemp("fen");
        String feNeg = fn.nextTemp("feneg");
        String feSigned = fn.nextTemp("fesig");
        String curE10 = fn.nextTemp("ce10");
        String totE10 = fn.nextTemp("te10");
        fn.emit(fev + " = load i32, ptr " + expValAddr);
        fn.emit(fen + " = load i1, ptr " + expNegAddr);
        fn.emit(feNeg + " = sub i32 0, " + fev);
        fn.emit(feSigned + " = select i1 " + fen + ", i32 " + feNeg + ", i32 " + fev);
        fn.emit(curE10 + " = load i32, ptr " + e10Addr);
        fn.emit(totE10 + " = add i32 " + curE10 + ", " + feSigned);
        fn.emit("store i32 " + totE10 + ", ptr " + e10Addr);
        fn.emitTerminator("br label %" + expDoneLbl);

        // Syntax valid! Check zero & quick range bounds
        fn.startBlock(expDoneLbl);
        String finIdx = fn.nextTemp("finidx");
        String atEnd = fn.nextTemp("atend");
        String chkZeroLbl = fn.nextLabel("pf.chkz");
        fn.emit(finIdx + " = load i64, ptr " + idxAddr);
        fn.emit(atEnd + " = icmp eq i64 " + finIdx + ", " + len);
        fn.emitTerminator("br i1 " + atEnd + ", label %" + chkZeroLbl + ", label %" + failLbl);

        fn.startBlock(chkZeroLbl);
        String finSd = fn.nextTemp("finsd");
        String sdIsZero = fn.nextTemp("sdiz");
        String rngChkLbl = fn.nextLabel("pf.rng");
        fn.emit(finSd + " = load i32, ptr " + sigDigAddr);
        fn.emit(sdIsZero + " = icmp eq i32 " + finSd + ", 0");
        fn.emitTerminator("br i1 " + sdIsZero + ", label %" + retZeroLbl + ", label %" + rngChkLbl);

        fn.startBlock(rngChkLbl);
        String e10Fin = fn.nextTemp("e10f");
        String e10PlusSd = fn.nextTemp("e10ps");
        String e10Mul = fn.nextTemp("e10m");
        String approxE2 = fn.nextTemp("ae2");
        String maxLim = fn.nextTemp("maxl");
        String minLim0 = fn.nextTemp("minl0");
        String minLim = fn.nextTemp("minl");
        String fastOvf = fn.nextTemp("fovf");
        String chkFastUnd = fn.nextLabel("pf.fund");
        String scaleDecLbl = fn.nextLabel("pf.sdec");
        fn.emit(e10Fin + " = load i32, ptr " + e10Addr);
        fn.emit(e10PlusSd + " = add i32 " + e10Fin + ", " + finSd);
        fn.emit(e10Mul + " = mul i32 " + e10PlusSd + ", 3322");
        fn.emit(approxE2 + " = sdiv i32 " + e10Mul + ", 1000");
        fn.emit(maxLim + " = add i32 " + bias + ", 16");
        fn.emit(fastOvf + " = icmp sgt i32 " + approxE2 + ", " + maxLim);
        fn.emitTerminator("br i1 " + fastOvf + ", label %" + retInfLbl + ", label %" + chkFastUnd);

        fn.startBlock(chkFastUnd);
        String fastUnd = fn.nextTemp("fund");
        fn.emit(minLim0 + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minLim + " = sub i32 " + minLim0 + ", 16");
        fn.emit(fastUnd + " = icmp slt i32 " + approxE2 + ", " + minLim);
        fn.emitTerminator("br i1 " + fastUnd + ", label %" + retZeroLbl + ", label %" + scaleDecLbl);

        // Scale limbs by 5^e10
        fn.startBlock(scaleDecLbl);
        fn.emit("store i32 " + e10Fin + ", ptr " + e2Addr);
        String e10Pos = fn.nextTemp("e10pos");
        String posInit = fn.nextLabel("pf.posinit");
        String chkNeg5 = fn.nextLabel("pf.chkneg5");
        String negInit = fn.nextLabel("pf.neginit");
        String finalNormLbl = fn.nextLabel("pf.fnorm");
        fn.emit(e10Pos + " = icmp sgt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Pos + ", label %" + posInit + ", label %" + chkNeg5);

        // Positive e10: multiply limbs by 5^step
        fn.startBlock(posInit);
        fn.emit("store i32 " + e10Fin + ", ptr " + rem5Addr);
        String p5Cond = fn.nextLabel("pf.p5c");
        String p5Body = fn.nextLabel("pf.p5b");
        String p5MulC = fn.nextLabel("pf.p5mc");
        String p5MulB = fn.nextLabel("pf.p5mb");
        String p5CrChk = fn.nextLabel("pf.p5cr");
        String p5Shift = fn.nextLabel("pf.p5sh");
        String p5Step = fn.nextLabel("pf.p5st");
        fn.emitTerminator("br label %" + p5Cond);

        fn.startBlock(p5Cond);
        String pr5 = fn.nextTemp("pr5");
        String pr5Gt = fn.nextTemp("pr5gt");
        fn.emit(pr5 + " = load i32, ptr " + rem5Addr);
        fn.emit(pr5Gt + " = icmp sgt i32 " + pr5 + ", 0");
        fn.emitTerminator("br i1 " + pr5Gt + ", label %" + p5Body + ", label %" + finalNormLbl);

        fn.startBlock(p5Body);
        String pGt13 = fn.nextTemp("pgt13");
        String pStep = fn.nextTemp("pstep");
        String pStep64 = fn.nextTemp("pst64");
        String pFacPtr = fn.nextTemp("pfp");
        String pFac64 = fn.nextTemp("pf64");
        String pFac128 = fn.nextTemp("pf128");
        fn.emit(pGt13 + " = icmp sgt i32 " + pr5 + ", 13");
        fn.emit(pStep + " = select i1 " + pGt13 + ", i32 13, i32 " + pr5);
        fn.emit(pStep64 + " = zext i32 " + pStep + " to i64");
        fn.emit(pFacPtr + " = getelementptr [14 x i64], ptr @__mar_pow5_tbl, i64 0, i64 " + pStep64);
        fn.emit(pFac64 + " = load i64, ptr " + pFacPtr);
        fn.emit(pFac128 + " = zext i64 " + pFac64 + " to i128");
        fn.emit("store i128 0, ptr " + carryAddr);
        fn.emit("store i64 0, ptr " + kAddr);
        fn.emitTerminator("br label %" + p5MulC);

        fn.startBlock(p5MulC);
        String pk = fn.nextTemp("pk");
        String pkLt = fn.nextTemp("pklt");
        fn.emit(pk + " = load i64, ptr " + kAddr);
        fn.emit(pkLt + " = icmp ult i64 " + pk + ", 7");
        fn.emitTerminator("br i1 " + pkLt + ", label %" + p5MulB + ", label %" + p5CrChk);

        fn.startBlock(p5MulB);
        String plp = fn.nextTemp("plp");
        String plv = fn.nextTemp("plv");
        String pl128 = fn.nextTemp("pl128");
        String pmul = fn.nextTemp("pmul");
        String pcr = fn.nextTemp("pcr");
        String psum = fn.nextTemp("psum");
        String plo = fn.nextTemp("plo");
        String phi = fn.nextTemp("phi");
        String npk = fn.nextTemp("npk");
        fn.emit(plp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + pk);
        fn.emit(plv + " = load i64, ptr " + plp);
        fn.emit(pl128 + " = zext i64 " + plv + " to i128");
        fn.emit(pmul + " = mul i128 " + pl128 + ", " + pFac128);
        fn.emit(pcr + " = load i128, ptr " + carryAddr);
        fn.emit(psum + " = add i128 " + pmul + ", " + pcr);
        fn.emit(plo + " = trunc i128 " + psum + " to i64");
        fn.emit(phi + " = lshr i128 " + psum + ", 64");
        fn.emit("store i64 " + plo + ", ptr " + plp);
        fn.emit("store i128 " + phi + ", ptr " + carryAddr);
        fn.emit(npk + " = add i64 " + pk + ", 1");
        fn.emit("store i64 " + npk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + p5MulC);

        fn.startBlock(p5CrChk);
        String pFinCr128 = fn.nextTemp("pfcr128");
        String pFinCr = fn.nextTemp("pfcr");
        String pHasCr = fn.nextTemp("phascr");
        fn.emit(pFinCr128 + " = load i128, ptr " + carryAddr);
        fn.emit(pFinCr + " = trunc i128 " + pFinCr128 + " to i64");
        fn.emit(pHasCr + " = icmp ne i64 " + pFinCr + ", 0");
        fn.emitTerminator("br i1 " + pHasCr + ", label %" + p5Shift + ", label %" + p5Step);

        fn.startBlock(p5Shift);
        String crLz = fn.nextTemp("crlz");
        String sh64 = fn.nextTemp("sh64");
        String invSh = fn.nextTemp("invsh");
        String shMask0 = fn.nextTemp("shm0");
        String shMask = fn.nextTemp("shm");
        String l0Cur = fn.nextTemp("l0c");
        String lost = fn.nextTemp("lost");
        String lostNz = fn.nextTemp("lostnz");
        String pst0 = fn.nextTemp("pst0");
        String pst1 = fn.nextTemp("pst1");
        fn.emit(crLz + " = call i64 @llvm.ctlz.i64(i64 " + pFinCr + ", i1 true)");
        fn.emit(sh64 + " = sub i64 64, " + crLz);
        fn.emit(invSh + " = sub i64 64, " + sh64);
        fn.emit(shMask0 + " = shl i64 1, " + sh64);
        fn.emit(shMask + " = sub i64 " + shMask0 + ", 1");
        fn.emit(l0Cur + " = load i64, ptr " + limbsArr);
        fn.emit(lost + " = and i64 " + l0Cur + ", " + shMask);
        fn.emit(lostNz + " = icmp ne i64 " + lost + ", 0");
        fn.emit(pst0 + " = load i1, ptr " + stickyAddr);
        fn.emit(pst1 + " = or i1 " + pst0 + ", " + lostNz);
        fn.emit("store i1 " + pst1 + ", ptr " + stickyAddr);
        for (int idx = 0; idx < 6; idx++) {
            String cp = fn.nextTemp("cp");
            String np = fn.nextTemp("np");
            String cv = fn.nextTemp("cv");
            String nv = fn.nextTemp("nv");
            String sr = fn.nextTemp("sr");
            String sl = fn.nextTemp("sl");
            String comb = fn.nextTemp("cb");
            fn.emit(cp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(np + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx + 1));
            fn.emit(cv + " = load i64, ptr " + cp);
            fn.emit(nv + " = load i64, ptr " + np);
            fn.emit(sr + " = lshr i64 " + cv + ", " + sh64);
            fn.emit(sl + " = shl i64 " + nv + ", " + invSh);
            fn.emit(comb + " = or i64 " + sr + ", " + sl);
            fn.emit("store i64 " + comb + ", ptr " + cp);
        }
        String l6p = fn.nextTemp("l6p");
        String l6v = fn.nextTemp("l6v");
        String l6sr = fn.nextTemp("l6sr");
        String crSl = fn.nextTemp("crsl");
        String l6New = fn.nextTemp("l6n");
        String pe2o = fn.nextTemp("pe2o");
        String sh32 = fn.nextTemp("sh32");
        String pe2n = fn.nextTemp("pe2n");
        fn.emit(l6p + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(l6v + " = load i64, ptr " + l6p);
        fn.emit(l6sr + " = lshr i64 " + l6v + ", " + sh64);
        fn.emit(crSl + " = shl i64 " + pFinCr + ", " + invSh);
        fn.emit(l6New + " = or i64 " + l6sr + ", " + crSl);
        fn.emit("store i64 " + l6New + ", ptr " + l6p);
        fn.emit(pe2o + " = load i32, ptr " + e2Addr);
        fn.emit(sh32 + " = trunc i64 " + sh64 + " to i32");
        fn.emit(pe2n + " = add i32 " + pe2o + ", " + sh32);
        fn.emit("store i32 " + pe2n + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + p5Step);

        fn.startBlock(p5Step);
        String npr5 = fn.nextTemp("npr5");
        fn.emit(npr5 + " = sub i32 " + pr5 + ", " + pStep);
        fn.emit("store i32 " + npr5 + ", ptr " + rem5Addr);
        fn.emitTerminator("br label %" + p5Cond);

        // Negative e10: normalize left then divide by 5^step
        fn.startBlock(chkNeg5);
        String e10Neg = fn.nextTemp("e10neg");
        fn.emit(e10Neg + " = icmp slt i32 " + e10Fin + ", 0");
        fn.emitTerminator("br i1 " + e10Neg + ", label %" + negInit + ", label %" + finalNormLbl);

        fn.startBlock(negInit);
        String negR5 = fn.nextTemp("negr5");
        fn.emit(negR5 + " = sub i32 0, " + e10Fin);
        fn.emit("store i32 " + negR5 + ", ptr " + rem5Addr);
        String n5Cond = fn.nextLabel("pf.n5c");
        String n5Body = fn.nextLabel("pf.n5b");
        String n5DivC = fn.nextLabel("pf.n5dc");
        String n5DivB = fn.nextLabel("pf.n5db");
        String n5Step = fn.nextLabel("pf.n5st");
        fn.emitTerminator("br label %" + n5Cond);

        fn.startBlock(n5Cond);
        String nr5 = fn.nextTemp("nr5");
        String nr5Gt = fn.nextTemp("nr5gt");
        fn.emit(nr5 + " = load i32, ptr " + rem5Addr);
        fn.emit(nr5Gt + " = icmp sgt i32 " + nr5 + ", 0");
        fn.emitTerminator("br i1 " + nr5Gt + ", label %" + n5Body + ", label %" + finalNormLbl);

        fn.startBlock(n5Body);
        emitNormalizeLimbs7Left(fn, limbsArr, e2Addr);
        String nGt13 = fn.nextTemp("ngt13");
        String nStep = fn.nextTemp("nstep");
        String nStep64 = fn.nextTemp("nst64");
        String nDivPtr = fn.nextTemp("ndp");
        String nDiv64 = fn.nextTemp("nd64");
        fn.emit(nGt13 + " = icmp sgt i32 " + nr5 + ", 13");
        fn.emit(nStep + " = select i1 " + nGt13 + ", i32 13, i32 " + nr5);
        fn.emit(nStep64 + " = zext i32 " + nStep + " to i64");
        fn.emit(nDivPtr + " = getelementptr [14 x i64], ptr @__mar_pow5_tbl, i64 0, i64 " + nStep64);
        fn.emit(nDiv64 + " = load i64, ptr " + nDivPtr);
        fn.emit("store i128 0, ptr " + carryAddr);
        fn.emit("store i64 6, ptr " + kAddr);
        fn.emitTerminator("br label %" + n5DivC);

        fn.startBlock(n5DivC);
        String nk = fn.nextTemp("nk");
        String nkGe = fn.nextTemp("nkge");
        fn.emit(nk + " = load i64, ptr " + kAddr);
        fn.emit(nkGe + " = icmp sge i64 " + nk + ", 0");
        fn.emitTerminator("br i1 " + nkGe + ", label %" + n5DivB + ", label %" + n5Step);

        // Split 64-bit limb into two 32-bit halves so division uses native udiv/urem i64 (no __udivti3!).
        fn.startBlock(n5DivB);
        String nlp = fn.nextTemp("nlp");
        String nlv = fn.nextTemp("nlv");
        String nrem128 = fn.nextTemp("nrem128");
        String nrem64 = fn.nextTemp("nrem64");
        String lHi32 = fn.nextTemp("lhi");
        String lLo32 = fn.nextTemp("llo");
        String rSh32 = fn.nextTemp("rsh");
        String curHi = fn.nextTemp("chi");
        String qHi = fn.nextTemp("qhi");
        String rem1 = fn.nextTemp("rem1");
        String r1Sh32 = fn.nextTemp("r1sh");
        String curLo = fn.nextTemp("clo");
        String qLo = fn.nextTemp("qlo");
        String rem2 = fn.nextTemp("rem2");
        String qHiSh = fn.nextTemp("qhish");
        String nq64 = fn.nextTemp("nq64");
        String rem2_128 = fn.nextTemp("r2_128");
        String nnk = fn.nextTemp("nnk");
        fn.emit(nlp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + nk);
        fn.emit(nlv + " = load i64, ptr " + nlp);
        fn.emit(nrem128 + " = load i128, ptr " + carryAddr);
        fn.emit(nrem64 + " = trunc i128 " + nrem128 + " to i64");
        fn.emit(lHi32 + " = lshr i64 " + nlv + ", 32");
        fn.emit(lLo32 + " = and i64 " + nlv + ", 4294967295");
        fn.emit(rSh32 + " = shl i64 " + nrem64 + ", 32");
        fn.emit(curHi + " = or i64 " + rSh32 + ", " + lHi32);
        fn.emit(qHi + " = udiv i64 " + curHi + ", " + nDiv64);
        fn.emit(rem1 + " = urem i64 " + curHi + ", " + nDiv64);
        fn.emit(r1Sh32 + " = shl i64 " + rem1 + ", 32");
        fn.emit(curLo + " = or i64 " + r1Sh32 + ", " + lLo32);
        fn.emit(qLo + " = udiv i64 " + curLo + ", " + nDiv64);
        fn.emit(rem2 + " = urem i64 " + curLo + ", " + nDiv64);
        fn.emit(qHiSh + " = shl i64 " + qHi + ", 32");
        fn.emit(nq64 + " = or i64 " + qHiSh + ", " + qLo);
        fn.emit("store i64 " + nq64 + ", ptr " + nlp);
        fn.emit(rem2_128 + " = zext i64 " + rem2 + " to i128");
        fn.emit("store i128 " + rem2_128 + ", ptr " + carryAddr);
        fn.emit(nnk + " = sub i64 " + nk + ", 1");
        fn.emit("store i64 " + nnk + ", ptr " + kAddr);
        fn.emitTerminator("br label %" + n5DivC);

        fn.startBlock(n5Step);
        String finRem = fn.nextTemp("frem");
        String remNz = fn.nextTemp("remnz");
        String nst0 = fn.nextTemp("nst0");
        String nst1 = fn.nextTemp("nst1");
        String nnr5 = fn.nextTemp("nnr5");
        fn.emit(finRem + " = load i128, ptr " + carryAddr);
        fn.emit(remNz + " = icmp ne i128 " + finRem + ", 0");
        fn.emit(nst0 + " = load i1, ptr " + stickyAddr);
        fn.emit(nst1 + " = or i1 " + nst0 + ", " + remNz);
        fn.emit("store i1 " + nst1 + ", ptr " + stickyAddr);
        fn.emit(nnr5 + " = sub i32 " + nr5 + ", " + nStep);
        fn.emit("store i32 " + nnr5 + ", ptr " + rem5Addr);
        fn.emitTerminator("br label %" + n5Cond);

        // Final normalization & IEEE 754 round-to-nearest-even packing
        fn.startBlock(finalNormLbl);
        emitNormalizeLimbs7Left(fn, limbsArr, e2Addr);
        String finE2 = fn.nextTemp("fe2");
        String unbExp = fn.nextTemp("uexp");
        String gtMax = fn.nextTemp("gtmax");
        String chkDeepUnd = fn.nextLabel("pf.dund");
        String extractLbl = fn.nextLabel("pf.extr");
        fn.emit(finE2 + " = load i32, ptr " + e2Addr);
        fn.emit(unbExp + " = add i32 " + finE2 + ", 447");
        fn.emit(gtMax + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtMax + ", label %" + retInfLbl + ", label %" + chkDeepUnd);

        fn.startBlock(chkDeepUnd);
        String minSub0 = fn.nextTemp("msub0");
        String minSubM1 = fn.nextTemp("msubm1");
        String ltMinSub = fn.nextTemp("ltms");
        fn.emit(minSub0 + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minSubM1 + " = sub i32 " + minSub0 + ", 1");
        fn.emit(ltMinSub + " = icmp slt i32 " + unbExp + ", " + minSubM1);
        fn.emitTerminator("br i1 " + ltMinSub + ", label %" + retZeroLbl + ", label %" + extractLbl);

        fn.startBlock(extractLbl);
        String isNorm = fn.nextTemp("isnorm");
        String normKeep = fn.nextTemp("nk");
        String subKeep0 = fn.nextTemp("sk0");
        String subKeep = fn.nextTemp("sk");
        String keepBits = fn.nextTemp("kbits");
        String subTgtExp = fn.nextTemp("stexp");
        String tgtExp = fn.nextTemp("texp");
        String shRight32 = fn.nextTemp("shr32");
        String sShift32 = fn.nextTemp("ssh32");
        String sShift128 = fn.nextTemp("ssh128");
        fn.emit(isNorm + " = icmp sge i32 " + unbExp + ", " + minExp);
        fn.emit(normKeep + " = add i32 %fracBits, 1");
        fn.emit(subKeep0 + " = sub i32 " + unbExp + ", " + minSub0);
        fn.emit(subKeep + " = add i32 " + subKeep0 + ", 1");
        fn.emit(keepBits + " = select i1 " + isNorm + ", i32 " + normKeep + ", i32 " + subKeep);
        fn.emit(subTgtExp + " = sub i32 " + minExp + ", 1");
        fn.emit(tgtExp + " = select i1 " + isNorm + ", i32 " + unbExp + ", i32 " + subTgtExp);
        fn.emit(shRight32 + " = sub i32 448, " + keepBits);
        fn.emit(sShift32 + " = sub i32 " + shRight32 + ", 320");
        fn.emit(sShift128 + " = zext i32 " + sShift32 + " to i128");

        // lowSticky = (limbs[0] | limbs[1] | limbs[2] | limbs[3] | limbs[4]) != 0
        String lowOr = "0";
        for (int idx = 0; idx < 5; idx++) {
            String lp = fn.nextTemp("lp");
            String lv = fn.nextTemp("lv");
            String nlo = fn.nextTemp("lor");
            fn.emit(lp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(lv + " = load i64, ptr " + lp);
            fn.emit(nlo + " = or i64 " + lowOr + ", " + lv);
            lowOr = nlo;
        }
        String lowSticky = fn.nextTemp("lstk");
        fn.emit(lowSticky + " = icmp ne i64 " + lowOr + ", 0");

        String p5 = fn.nextTemp("p5");
        String p6 = fn.nextTemp("p6");
        String v5 = fn.nextTemp("v5");
        String v6 = fn.nextTemp("v6");
        String v5_128 = fn.nextTemp("v5_128");
        String v6_128 = fn.nextTemp("v6_128");
        String v6_sh = fn.nextTemp("v6_sh");
        String top128 = fn.nextTemp("top128");
        fn.emit(p5 + " = getelementptr i64, ptr " + limbsArr + ", i64 5");
        fn.emit(p6 + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(v5 + " = load i64, ptr " + p5);
        fn.emit(v6 + " = load i64, ptr " + p6);
        fn.emit(v5_128 + " = zext i64 " + v5 + " to i128");
        fn.emit(v6_128 + " = zext i64 " + v6 + " to i128");
        fn.emit(v6_sh + " = shl i128 " + v6_128 + ", 64");
        fn.emit(top128 + " = or i128 " + v6_sh + ", " + v5_128);

        String isS128 = fn.nextTemp("iss128");
        String s128Lbl = fn.nextLabel("pf.s128");
        String sLt128Lbl = fn.nextLabel("pf.slt128");
        String roundLbl = fn.nextLabel("pf.rnd");
        fn.emit(isS128 + " = icmp eq i32 " + sShift32 + ", 128");
        fn.emitTerminator("br i1 " + isS128 + ", label %" + s128Lbl + ", label %" + sLt128Lbl);

        fn.startBlock(s128Lbl);
        String hb128a = fn.nextTemp("hb128a");
        String hb128 = fn.nextTemp("hb128");
        String mask127a = fn.nextTemp("m127a");
        String mask127 = fn.nextTemp("m127");
        String rem128 = fn.nextTemp("rem128");
        String rs128 = fn.nextTemp("rs128");
        fn.emit(hb128a + " = lshr i128 " + top128 + ", 127");
        fn.emit(hb128 + " = icmp ne i128 " + hb128a + ", 0");
        fn.emit(mask127a + " = shl i128 1, 127");
        fn.emit(mask127 + " = sub i128 " + mask127a + ", 1");
        fn.emit(rem128 + " = and i128 " + top128 + ", " + mask127);
        fn.emit(rs128 + " = icmp ne i128 " + rem128 + ", 0");
        fn.emitTerminator("br label %" + roundLbl);

        fn.startBlock(sLt128Lbl);
        String qLt = fn.nextTemp("qlt");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hbLt = fn.nextTemp("hblt");
        String rMask0 = fn.nextTemp("rm0");
        String rMask = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rsLt = fn.nextTemp("rslt");
        fn.emit(qLt + " = lshr i128 " + top128 + ", " + sShift128);
        fn.emit(sm1 + " = sub i128 " + sShift128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + top128 + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hbLt + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rMask0 + " = shl i128 1, " + sm1);
        fn.emit(rMask + " = sub i128 " + rMask0 + ", 1");
        fn.emit(rAnd + " = and i128 " + top128 + ", " + rMask);
        fn.emit(rsLt + " = icmp ne i128 " + rAnd + ", 0");
        fn.emitTerminator("br label %" + roundLbl);

        fn.startBlock(roundLbl);
        String qPhi = fn.nextTemp("qphi");
        String hbPhi = fn.nextTemp("hbphi");
        String rsPhi = fn.nextTemp("rsphi");
        String baseStk = fn.nextTemp("bstk");
        String stk1 = fn.nextTemp("stk1");
        String finStk = fn.nextTemp("fstk");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tieOrStk = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rndup");
        String qPlus1 = fn.nextTemp("qp1");
        String qRnd = fn.nextTemp("qrnd");
        fn.emit(qPhi + " = phi i128 [ 0, %" + s128Lbl + " ], [ " + qLt + ", %" + sLt128Lbl + " ]");
        fn.emit(hbPhi + " = phi i1 [ " + hb128 + ", %" + s128Lbl + " ], [ " + hbLt + ", %" + sLt128Lbl + " ]");
        fn.emit(rsPhi + " = phi i1 [ " + rs128 + ", %" + s128Lbl + " ], [ " + rsLt + ", %" + sLt128Lbl + " ]");
        fn.emit(baseStk + " = load i1, ptr " + stickyAddr);
        fn.emit(stk1 + " = or i1 " + baseStk + ", " + lowSticky);
        fn.emit(finStk + " = or i1 " + stk1 + ", " + rsPhi);
        fn.emit(qLsb + " = and i128 " + qPhi + ", 1");
        fn.emit(qOdd + " = icmp ne i128 " + qLsb + ", 0");
        fn.emit(tieOrStk + " = or i1 " + finStk + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hbPhi + ", " + tieOrStk);
        fn.emit(qPlus1 + " = add i128 " + qPhi + ", 1");
        fn.emit(qRnd + " = select i1 " + rndUp + ", i128 " + qPlus1 + ", i128 " + qPhi);

        String packSubLbl = fn.nextLabel("pf.psub");
        String packNormLbl = fn.nextLabel("pf.pnorm");
        String packDoneLbl = fn.nextLabel("pf.pdone");
        String isSubFin = fn.nextTemp("issubf");
        fn.emit(isSubFin + " = icmp slt i32 " + tgtExp + ", " + minExp);
        fn.emitTerminator("br i1 " + isSubFin + ", label %" + packSubLbl + ", label %" + packNormLbl);

        fn.startBlock(packSubLbl);
        String oneShF = fn.nextTemp("oshf");
        String subCarry = fn.nextTemp("scar");
        String subBe = fn.nextTemp("sbe");
        String subFr = fn.nextTemp("sfr");
        fn.emit(oneShF + " = shl i128 1, " + fracBits128);
        fn.emit(subCarry + " = icmp uge i128 " + qRnd + ", " + oneShF);
        fn.emit(subBe + " = select i1 " + subCarry + ", i128 1, i128 0");
        fn.emit(subFr + " = select i1 " + subCarry + ", i128 0, i128 " + qRnd);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packNormLbl);
        String fbp1 = fn.nextTemp("fbp1");
        String oneShFp1 = fn.nextTemp("oshfp1");
        String normCarry = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String tePlus1 = fn.nextTemp("tep1");
        String teFin = fn.nextTemp("tefin");
        String normOvf = fn.nextTemp("novf");
        String beNorm32 = fn.nextTemp("ben32");
        String beNorm128 = fn.nextTemp("ben128");
        String fMask0 = fn.nextTemp("fm0");
        String fMask = fn.nextTemp("fm");
        String normFr = fn.nextTemp("nfr");
        String nBe = fn.nextTemp("nbe");
        String nFr = fn.nextTemp("nfrf");
        fn.emit(fbp1 + " = add i128 " + fracBits128 + ", 1");
        fn.emit(oneShFp1 + " = shl i128 1, " + fbp1);
        fn.emit(normCarry + " = icmp uge i128 " + qRnd + ", " + oneShFp1);
        fn.emit(qHalf + " = lshr i128 " + qRnd + ", 1");
        fn.emit(qNorm + " = select i1 " + normCarry + ", i128 " + qHalf + ", i128 " + qRnd);
        fn.emit(tePlus1 + " = add i32 " + tgtExp + ", 1");
        fn.emit(teFin + " = select i1 " + normCarry + ", i32 " + tePlus1 + ", i32 " + tgtExp);
        fn.emit(normOvf + " = icmp sgt i32 " + teFin + ", " + bias);
        fn.emit(beNorm32 + " = add i32 " + teFin + ", " + bias);
        fn.emit(beNorm128 + " = zext i32 " + beNorm32 + " to i128");
        fn.emit(fMask0 + " = shl i128 1, " + fracBits128);
        fn.emit(fMask + " = sub i128 " + fMask0 + ", 1");
        fn.emit(normFr + " = and i128 " + qNorm + ", " + fMask);
        fn.emit(nBe + " = select i1 " + normOvf + ", i128 " + infExp128 + ", i128 " + beNorm128);
        fn.emit(nFr + " = select i1 " + normOvf + ", i128 0, i128 " + normFr);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packDoneLbl);
        String finBe = fn.nextTemp("fbe");
        String finFr = fn.nextTemp("ffr");
        String finSign = fn.nextTemp("fsgn");
        String sign128 = fn.nextTemp("s128");
        String signPos = fn.nextTemp("spos");
        String expPos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String resBits = fn.nextTemp("resb");
        fn.emit(finBe + " = phi i128 [ " + subBe + ", %" + packSubLbl + " ], [ " + nBe + ", %" + packNormLbl + " ]");
        fn.emit(finFr + " = phi i128 [ " + subFr + ", %" + packSubLbl + " ], [ " + nFr + ", %" + packNormLbl + " ]");
        fn.emit(finSign + " = load i1, ptr " + signAddr);
        fn.emit(sign128 + " = zext i1 " + finSign + " to i128");
        fn.emit(signPos + " = shl i128 " + sign128 + ", " + totBits128);
        fn.emit(expPos + " = shl i128 " + finBe + ", " + fracBits128);
        fn.emit(se + " = or i128 " + signPos + ", " + expPos);
        fn.emit(resBits + " = or i128 " + se + ", " + finFr);
        fn.emitTerminator("ret i128 " + resBits);

        fn.startBlock(retInfLbl);
        String isgn = fn.nextTemp("isgn");
        String is128 = fn.nextTemp("is128");
        String ispos = fn.nextTemp("ispos");
        String iepos = fn.nextTemp("iepos");
        String ires = fn.nextTemp("ires");
        fn.emit(isgn + " = load i1, ptr " + signAddr);
        fn.emit(is128 + " = zext i1 " + isgn + " to i128");
        fn.emit(ispos + " = shl i128 " + is128 + ", " + totBits128);
        fn.emit(iepos + " = shl i128 " + infExp128 + ", " + fracBits128);
        fn.emit(ires + " = or i128 " + ispos + ", " + iepos);
        fn.emitTerminator("ret i128 " + ires);

        fn.startBlock(retZeroLbl);
        String zsgn = fn.nextTemp("zsgn");
        String zs128 = fn.nextTemp("zs128");
        String zres = fn.nextTemp("zres");
        fn.emit(zsgn + " = load i1, ptr " + signAddr);
        fn.emit(zs128 + " = zext i1 " + zsgn + " to i128");
        fn.emit(zres + " = shl i128 " + zs128 + ", " + totBits128);
        fn.emitTerminator("ret i128 " + zres);

        fn.startBlock(failLbl);
        runtime.emitThrowBuiltin(BuiltinTypes.ILLEGAL_ARGUMENT_EXCEPTION, "Invalid floating-point format", fn);
        module.addFunction(fn);
    }


    private void emitNormalizeLimbs7Left(FunctionBuilder fn, String limbsArr, String e2Addr) {
        String wordCond = fn.nextLabel("nl.wc");
        String wordBody = fn.nextLabel("nl.wb");
        String bitChk = fn.nextLabel("nl.bc");
        String bitBody = fn.nextLabel("nl.bb");
        String doneLbl = fn.nextLabel("nl.done");
        fn.emitTerminator("br label %" + wordCond);

        fn.startBlock(wordCond);
        String p6 = fn.nextTemp("p6");
        String v6 = fn.nextTemp("v6");
        String isZ = fn.nextTemp("isz");
        fn.emit(p6 + " = getelementptr i64, ptr " + limbsArr + ", i64 6");
        fn.emit(v6 + " = load i64, ptr " + p6);
        fn.emit(isZ + " = icmp eq i64 " + v6 + ", 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + wordBody + ", label %" + bitChk);

        fn.startBlock(wordBody);
        for (int idx = 6; idx >= 1; idx--) {
            String sp = fn.nextTemp("sp");
            String dp = fn.nextTemp("dp");
            String sv = fn.nextTemp("sv");
            fn.emit(sp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(dp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(sv + " = load i64, ptr " + sp);
            fn.emit("store i64 " + sv + ", ptr " + dp);
        }
        fn.emit("store i64 0, ptr " + limbsArr);
        String e0 = fn.nextTemp("e0");
        String e1 = fn.nextTemp("e1");
        fn.emit(e0 + " = load i32, ptr " + e2Addr);
        fn.emit(e1 + " = sub i32 " + e0 + ", 64");
        fn.emit("store i32 " + e1 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + wordCond);

        fn.startBlock(bitChk);
        String lz = fn.nextTemp("lz");
        String hasLz = fn.nextTemp("hlz");
        fn.emit(lz + " = call i64 @llvm.ctlz.i64(i64 " + v6 + ", i1 true)");
        fn.emit(hasLz + " = icmp ne i64 " + lz + ", 0");
        fn.emitTerminator("br i1 " + hasLz + ", label %" + bitBody + ", label %" + doneLbl);

        fn.startBlock(bitBody);
        String invLz = fn.nextTemp("ilz");
        fn.emit(invLz + " = sub i64 64, " + lz);
        for (int idx = 6; idx >= 1; idx--) {
            String cp = fn.nextTemp("cp");
            String pp = fn.nextTemp("pp");
            String cv = fn.nextTemp("cv");
            String pv = fn.nextTemp("pv");
            String sl = fn.nextTemp("sl");
            String sr = fn.nextTemp("sr");
            String cb = fn.nextTemp("cb");
            fn.emit(cp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + idx);
            fn.emit(pp + " = getelementptr i64, ptr " + limbsArr + ", i64 " + (idx - 1));
            fn.emit(cv + " = load i64, ptr " + cp);
            fn.emit(pv + " = load i64, ptr " + pp);
            fn.emit(sl + " = shl i64 " + cv + ", " + lz);
            fn.emit(sr + " = lshr i64 " + pv + ", " + invLz);
            fn.emit(cb + " = or i64 " + sl + ", " + sr);
            fn.emit("store i64 " + cb + ", ptr " + cp);
        }
        String l0 = fn.nextTemp("l0");
        String l0s = fn.nextTemp("l0s");
        String be0 = fn.nextTemp("be0");
        String lz32 = fn.nextTemp("lz32");
        String be1 = fn.nextTemp("be1");
        fn.emit(l0 + " = load i64, ptr " + limbsArr);
        fn.emit(l0s + " = shl i64 " + l0 + ", " + lz);
        fn.emit("store i64 " + l0s + ", ptr " + limbsArr);
        fn.emit(be0 + " = load i32, ptr " + e2Addr);
        fn.emit(lz32 + " = trunc i64 " + lz + " to i32");
        fn.emit(be1 + " = sub i32 " + be0 + ", " + lz32);
        fn.emit("store i32 " + be1 + ", ptr " + e2Addr);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
    }

}
