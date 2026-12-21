package com.mar.compiler.codegen.llvm;

import com.mar.compiler.codegen.llvm.IrModuleBuilder.FunctionBuilder;
import static com.mar.compiler.codegen.llvm.LlvmRuntimeEmitter.*;

/**
 * Emits pure-LLVM-IR IEEE 754 binary128 ({@code fp128}) / {@code i128} comparison and conversion helpers.
 */
final class LlvmIeeeConvRuntimeEmitter {

    private final IrModuleBuilder module;
    private final LlvmRuntimeEmitter runtime;

    LlvmIeeeConvRuntimeEmitter(IrModuleBuilder module, LlvmRuntimeEmitter runtime) {
        this.module = module;
        this.runtime = runtime;
    }

    /**
     * Portable, pure-LLVM-IR IEEE 754 binary128 ({@code fp128}) formatter preserving up to 34
     * significant decimal digits across the entire quad-precision exponent range
     * ({@code 1e-4951 .. 1.1897e+4932}) without relying on platform {@code long double} ABI or libquadmath.
     * Pure-LLVM-IR IEEE 754 binary128 comparison without external soft-float builtins
     * ({@code __eqtf2}/{@code __gttf2}/{@code __unordtf2}), returning:
     * {@code -1} ({@code a < b}), {@code 0} ({@code a == b}, including {@code +0 == -0}),
     * {@code 1} ({@code a > b}), or {@code 2} (unordered / NaN).
     */
    void emitF128CmpHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i32 @" + F128_CMP_FN + "(fp128 %a, fp128 %b) inlinehint"
        );
        // SIGN_MASK = 2^127 - 1 = 170141183460469231731687303715884105727
        // INF_BITS  = 0x7FFF << 112 = 170135991163610696904058773219554885632
        String signMask = "170141183460469231731687303715884105727";
        String infBits = "170135991163610696904058773219554885632";

        String ab = fn.nextTemp("ab");
        String bb = fn.nextTemp("bb");
        String aAbs = fn.nextTemp("aabs");
        String bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan");
        String bNan = fn.nextTemp("bnan");
        String unord = fn.nextTemp("unord");
        String aNeg = fn.nextTemp("aneg");
        String bNeg = fn.nextTemp("bneg");
        String aNegK = fn.nextTemp("anegk");
        String bNegK = fn.nextTemp("bnegk");
        String aKey = fn.nextTemp("akey");
        String bKey = fn.nextTemp("bkey");
        String isLt = fn.nextTemp("lt");
        String isGt = fn.nextTemp("gt");
        String r1 = fn.nextTemp("r1");
        String r2 = fn.nextTemp("r2");
        String res = fn.nextTemp("res");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(aAbs + " = and i128 " + ab + ", " + signMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + signMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(unord + " = or i1 " + aNan + ", " + bNan);
        fn.emit(aNeg + " = icmp slt i128 " + ab + ", 0");
        fn.emit(bNeg + " = icmp slt i128 " + bb + ", 0");
        fn.emit(aNegK + " = sub i128 0, " + aAbs);
        fn.emit(bNegK + " = sub i128 0, " + bAbs);
        fn.emit(aKey + " = select i1 " + aNeg + ", i128 " + aNegK + ", i128 " + aAbs);
        fn.emit(bKey + " = select i1 " + bNeg + ", i128 " + bNegK + ", i128 " + bAbs);
        fn.emit(isLt + " = icmp slt i128 " + aKey + ", " + bKey);
        fn.emit(isGt + " = icmp sgt i128 " + aKey + ", " + bKey);
        fn.emit(r1 + " = select i1 " + isGt + ", i32 1, i32 0");
        fn.emit(r2 + " = select i1 " + isLt + ", i32 -1, i32 " + r1);
        fn.emit(res + " = select i1 " + unord + ", i32 2, i32 " + r2);
        fn.emitTerminator("ret i32 " + res);
        module.addFunction(fn);
    }

    private String emitCtlz128Via64(FunctionBuilder fn, String val128) {
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        String hi128 = fn.nextTemp("cz.hi128");
        String hi = fn.nextTemp("cz.hi");
        String lo = fn.nextTemp("cz.lo");
        String hiZero = fn.nextTemp("cz.hiz");
        String lzh = fn.nextTemp("cz.lzh");
        String lzl = fn.nextTemp("cz.lzl");
        String lzlP64 = fn.nextTemp("cz.lzl64");
        String lz64 = fn.nextTemp("cz.lz64");
        String lz32 = fn.nextTemp("cz.lz32");
        fn.emit(hi128 + " = lshr i128 " + val128 + ", 64");
        fn.emit(hi + " = trunc i128 " + hi128 + " to i64");
        fn.emit(lo + " = trunc i128 " + val128 + " to i64");
        fn.emit(hiZero + " = icmp eq i64 " + hi + ", 0");
        fn.emit(lzh + " = call i64 @llvm.ctlz.i64(i64 " + hi + ", i1 false)");
        fn.emit(lzl + " = call i64 @llvm.ctlz.i64(i64 " + lo + ", i1 false)");
        fn.emit(lzlP64 + " = add i64 " + lzl + ", 64");
        fn.emit(lz64 + " = select i1 " + hiZero + ", i64 " + lzlP64 + ", i64 " + lzh);
        fn.emit(lz32 + " = trunc i64 " + lz64 + " to i32");
        return lz32;
    }

    /**
     * Bit-exact pure-LLVM-IR IEEE 754 binary128 -> binary64/32/16/bfloat16 conversion (returns raw bits in i64)
     * without external {@code __trunctf*} builtins.
     */
    void emitF128ToIeeeBitsHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + F128_TO_IEEE_BITS_FN + "(fp128 %x, i32 %expBits, i32 %fracBits)"
        );
        // FRAC128_MASK = (1 << 112) - 1 = 5192296858534827628530496329220095
        // IMPLICIT_1   = 1 << 112       = 5192296858534827628530496329220096
        String fracMask = "5192296858534827628530496329220095";
        String impOne = "5192296858534827628530496329220096";

        String bits = fn.nextTemp("b");
        String signSh = fn.nextTemp("ssh");
        String sign64 = fn.nextTemp("s64");
        String expSh = fn.nextTemp("esh");
        String expAnd = fn.nextTemp("eand");
        String exp128 = fn.nextTemp("e128");
        String frac128 = fn.nextTemp("f128");
        String em1 = fn.nextTemp("em1");
        String biasSh = fn.nextTemp("bsh");
        String bias = fn.nextTemp("bias");
        String minExp = fn.nextTemp("minexp");
        String infSh = fn.nextTemp("ish");
        String infExp32 = fn.nextTemp("ie32");
        String infExp64 = fn.nextTemp("ie64");
        String tot32 = fn.nextTemp("t32");
        String tot64 = fn.nextTemp("t64");
        String frac64 = fn.nextTemp("f64");
        String signPos = fn.nextTemp("spos");

        fn.emit(bits + " = bitcast fp128 %x to i128");
        fn.emit(signSh + " = lshr i128 " + bits + ", 127");
        fn.emit(sign64 + " = trunc i128 " + signSh + " to i64");
        fn.emit(expSh + " = lshr i128 " + bits + ", 112");
        fn.emit(expAnd + " = and i128 " + expSh + ", 32767");
        fn.emit(exp128 + " = trunc i128 " + expAnd + " to i32");
        fn.emit(frac128 + " = and i128 " + bits + ", " + fracMask);
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(biasSh + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + biasSh + ", 1");
        fn.emit(minExp + " = sub i32 1, " + bias);
        fn.emit(infSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infSh + ", 1");
        fn.emit(infExp64 + " = zext i32 " + infExp32 + " to i64");
        fn.emit(tot32 + " = add i32 %expBits, %fracBits");
        fn.emit(tot64 + " = zext i32 " + tot32 + " to i64");
        fn.emit(frac64 + " = zext i32 %fracBits to i64");
        fn.emit(signPos + " = shl i64 " + sign64 + ", " + tot64);

        String specLbl = fn.nextLabel("ft.spec");
        String retInfLbl = fn.nextLabel("ft.inf");
        String retNanLbl = fn.nextLabel("ft.nan");
        String finLbl = fn.nextLabel("ft.fin");
        String retZeroLbl = fn.nextLabel("ft.zero");
        String rangeLbl = fn.nextLabel("ft.rng");
        String undChkLbl = fn.nextLabel("ft.und");
        String convLbl = fn.nextLabel("ft.conv");
        String shGe113Lbl = fn.nextLabel("ft.s113");
        String shLt113Lbl = fn.nextLabel("ft.slt");
        String rndLbl = fn.nextLabel("ft.rnd");
        String packSubLbl = fn.nextLabel("ft.psub");
        String packNormLbl = fn.nextLabel("ft.pnorm");
        String packDoneLbl = fn.nextLabel("ft.pdone");

        String isMax = fn.nextTemp("ismax");
        fn.emit(isMax + " = icmp eq i32 " + exp128 + ", 32767");
        fn.emitTerminator("br i1 " + isMax + ", label %" + specLbl + ", label %" + finLbl);

        fn.startBlock(specLbl);
        String fz = fn.nextTemp("fz");
        fn.emit(fz + " = icmp eq i128 " + frac128 + ", 0");
        fn.emitTerminator("br i1 " + fz + ", label %" + retInfLbl + ", label %" + retNanLbl);

        fn.startBlock(retInfLbl);
        String infPos = fn.nextTemp("ipos");
        String infRes = fn.nextTemp("ires");
        fn.emit(infPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(infRes + " = or i64 " + signPos + ", " + infPos);
        fn.emitTerminator("ret i64 " + infRes);

        fn.startBlock(retNanLbl);
        String nanPos = fn.nextTemp("npos");
        String fm1 = fn.nextTemp("fm1");
        String qbit = fn.nextTemp("qbit");
        String n1 = fn.nextTemp("n1");
        String n2 = fn.nextTemp("n2");
        fn.emit(nanPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(fm1 + " = sub i64 " + frac64 + ", 1");
        fn.emit(qbit + " = shl i64 1, " + fm1);
        fn.emit(n1 + " = or i64 " + signPos + ", " + nanPos);
        fn.emit(n2 + " = or i64 " + n1 + ", " + qbit);
        fn.emitTerminator("ret i64 " + n2);

        fn.startBlock(finLbl);
        String isZeroExp = fn.nextTemp("iz");
        fn.emit(isZeroExp + " = icmp eq i32 " + exp128 + ", 0");
        fn.emitTerminator("br i1 " + isZeroExp + ", label %" + retZeroLbl + ", label %" + rangeLbl);

        fn.startBlock(retZeroLbl);
        fn.emitTerminator("ret i64 " + signPos);

        fn.startBlock(rangeLbl);
        String unbExp = fn.nextTemp("uexp");
        String gtBias = fn.nextTemp("gtb");
        fn.emit(unbExp + " = sub i32 " + exp128 + ", 16383");
        fn.emit(gtBias + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtBias + ", label %" + retInfLbl + ", label %" + undChkLbl);

        fn.startBlock(undChkLbl);
        String minSub = fn.nextTemp("msub");
        String minSubM1 = fn.nextTemp("msubm1");
        String ltUnd = fn.nextTemp("ltund");
        fn.emit(minSub + " = sub i32 " + minExp + ", %fracBits");
        fn.emit(minSubM1 + " = sub i32 " + minSub + ", 1");
        fn.emit(ltUnd + " = icmp slt i32 " + unbExp + ", " + minSubM1);
        fn.emitTerminator("br i1 " + ltUnd + ", label %" + retZeroLbl + ", label %" + convLbl);

        fn.startBlock(convLbl);
        String sig = fn.nextTemp("sig");
        String isNorm = fn.nextTemp("isnorm");
        String nShift = fn.nextTemp("nsh");
        String sDiff = fn.nextTemp("sdiff");
        String sShift = fn.nextTemp("ssh");
        String shift32 = fn.nextTemp("sh32");
        String stExp = fn.nextTemp("stexp");
        String tgtExp = fn.nextTemp("texp");
        String ge113 = fn.nextTemp("ge113");
        fn.emit(sig + " = or i128 " + frac128 + ", " + impOne);
        fn.emit(isNorm + " = icmp sge i32 " + unbExp + ", " + minExp);
        fn.emit(nShift + " = sub i32 112, %fracBits");
        fn.emit(sDiff + " = sub i32 " + unbExp + ", " + minSub);
        fn.emit(sShift + " = sub i32 112, " + sDiff);
        fn.emit(shift32 + " = select i1 " + isNorm + ", i32 " + nShift + ", i32 " + sShift);
        fn.emit(stExp + " = sub i32 " + minExp + ", 1");
        fn.emit(tgtExp + " = select i1 " + isNorm + ", i32 " + unbExp + ", i32 " + stExp);
        fn.emit(ge113 + " = icmp sge i32 " + shift32 + ", 113");
        fn.emitTerminator("br i1 " + ge113 + ", label %" + shGe113Lbl + ", label %" + shLt113Lbl);

        fn.startBlock(shGe113Lbl);
        String rs113 = fn.nextTemp("rs113");
        fn.emit(rs113 + " = icmp ne i128 " + frac128 + ", 0");
        fn.emitTerminator("br label %" + rndLbl);

        fn.startBlock(shLt113Lbl);
        String sh128 = fn.nextTemp("sh128");
        String q128 = fn.nextTemp("q128");
        String qLt = fn.nextTemp("qlt");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hbLt = fn.nextTemp("hblt");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rsLt = fn.nextTemp("rslt");
        fn.emit(sh128 + " = zext i32 " + shift32 + " to i128");
        fn.emit(q128 + " = lshr i128 " + sig + ", " + sh128);
        fn.emit(qLt + " = trunc i128 " + q128 + " to i64");
        fn.emit(sm1 + " = sub i128 " + sh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + sig + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hbLt + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + sig + ", " + rm);
        fn.emit(rsLt + " = icmp ne i128 " + rAnd + ", 0");
        fn.emitTerminator("br label %" + rndLbl);

        fn.startBlock(rndLbl);
        String qPhi = fn.nextTemp("qphi");
        String hbPhi = fn.nextTemp("hbphi");
        String rsPhi = fn.nextTemp("rsphi");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qRnd = fn.nextTemp("qrnd");
        String isSubF = fn.nextTemp("issubf");
        fn.emit(qPhi + " = phi i64 [ 0, %" + shGe113Lbl + " ], [ " + qLt + ", %" + shLt113Lbl + " ]");
        fn.emit(hbPhi + " = phi i1 [ true, %" + shGe113Lbl + " ], [ " + hbLt + ", %" + shLt113Lbl + " ]");
        fn.emit(rsPhi + " = phi i1 [ " + rs113 + ", %" + shGe113Lbl + " ], [ " + rsLt + ", %" + shLt113Lbl + " ]");
        fn.emit(qLsb + " = and i64 " + qPhi + ", 1");
        fn.emit(qOdd + " = icmp ne i64 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rsPhi + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hbPhi + ", " + tos);
        fn.emit(qp1 + " = add i64 " + qPhi + ", 1");
        fn.emit(qRnd + " = select i1 " + rndUp + ", i64 " + qp1 + ", i64 " + qPhi);
        fn.emit(isSubF + " = icmp slt i32 " + tgtExp + ", " + minExp);
        fn.emitTerminator("br i1 " + isSubF + ", label %" + packSubLbl + ", label %" + packNormLbl);

        fn.startBlock(packSubLbl);
        String oshf = fn.nextTemp("oshf");
        String sCar = fn.nextTemp("scar");
        String sBe = fn.nextTemp("sbe");
        String sFr = fn.nextTemp("sfr");
        fn.emit(oshf + " = shl i64 1, " + frac64);
        fn.emit(sCar + " = icmp uge i64 " + qRnd + ", " + oshf);
        fn.emit(sBe + " = select i1 " + sCar + ", i64 1, i64 0");
        fn.emit(sFr + " = select i1 " + sCar + ", i64 0, i64 " + qRnd);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packNormLbl);
        String fp1 = fn.nextTemp("fp1");
        String oshfp1 = fn.nextTemp("oshfp1");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String teP1 = fn.nextTemp("tep1");
        String teFin = fn.nextTemp("tefin");
        String nOvf = fn.nextTemp("novf");
        String be32 = fn.nextTemp("be32");
        String be64 = fn.nextTemp("be64");
        String fm0 = fn.nextTemp("fm0");
        String fm = fn.nextTemp("fm");
        String nFrRaw = fn.nextTemp("nfrr");
        String nBe = fn.nextTemp("nbe");
        String nFr = fn.nextTemp("nfr");
        fn.emit(fp1 + " = add i64 " + frac64 + ", 1");
        fn.emit(oshfp1 + " = shl i64 1, " + fp1);
        fn.emit(nCar + " = icmp uge i64 " + qRnd + ", " + oshfp1);
        fn.emit(qHalf + " = lshr i64 " + qRnd + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i64 " + qHalf + ", i64 " + qRnd);
        fn.emit(teP1 + " = add i32 " + tgtExp + ", 1");
        fn.emit(teFin + " = select i1 " + nCar + ", i32 " + teP1 + ", i32 " + tgtExp);
        fn.emit(nOvf + " = icmp sgt i32 " + teFin + ", " + bias);
        fn.emit(be32 + " = add i32 " + teFin + ", " + bias);
        fn.emit(be64 + " = zext i32 " + be32 + " to i64");
        fn.emit(fm0 + " = shl i64 1, " + frac64);
        fn.emit(fm + " = sub i64 " + fm0 + ", 1");
        fn.emit(nFrRaw + " = and i64 " + qNorm + ", " + fm);
        fn.emit(nBe + " = select i1 " + nOvf + ", i64 " + infExp64 + ", i64 " + be64);
        fn.emit(nFr + " = select i1 " + nOvf + ", i64 0, i64 " + nFrRaw);
        fn.emitTerminator("br label %" + packDoneLbl);

        fn.startBlock(packDoneLbl);
        String fBe = fn.nextTemp("fbe");
        String fFr = fn.nextTemp("ffr");
        String ePos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String res = fn.nextTemp("res");
        fn.emit(fBe + " = phi i64 [ " + sBe + ", %" + packSubLbl + " ], [ " + nBe + ", %" + packNormLbl + " ]");
        fn.emit(fFr + " = phi i64 [ " + sFr + ", %" + packSubLbl + " ], [ " + nFr + ", %" + packNormLbl + " ]");
        fn.emit(ePos + " = shl i64 " + fBe + ", " + frac64);
        fn.emit(se + " = or i64 " + signPos + ", " + ePos);
        fn.emit(res + " = or i64 " + se + ", " + fFr);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary64 -> binary128 widening without {@code __extenddftf2}.
     */
    void emitF64ToF128Helper() {
        module.declareExtern("llvm.ctlz.i64", "declare i64 @llvm.ctlz.i64(i64, i1)");
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F64_TO_F128_FN + "(double %x)"
        );
        String bits = fn.nextTemp("b");
        String sign = fn.nextTemp("sgn");
        String sign128 = fn.nextTemp("s128");
        String signPos = fn.nextTemp("spos");
        String expSh = fn.nextTemp("esh");
        String exp64 = fn.nextTemp("e64");
        String frac64 = fn.nextTemp("f64");
        fn.emit(bits + " = bitcast double %x to i64");
        fn.emit(sign + " = lshr i64 " + bits + ", 63");
        fn.emit(sign128 + " = zext i64 " + sign + " to i128");
        fn.emit(signPos + " = shl i128 " + sign128 + ", 127");
        fn.emit(expSh + " = lshr i64 " + bits + ", 52");
        fn.emit(exp64 + " = and i64 " + expSh + ", 2047");
        fn.emit(frac64 + " = and i64 " + bits + ", 4503599627370495");

        String specLbl = fn.nextLabel("d2q.spec");
        String finLbl = fn.nextLabel("d2q.fin");
        String subOrZLbl = fn.nextLabel("d2q.subz");
        String zeroLbl = fn.nextLabel("d2q.zero");
        String subLbl = fn.nextLabel("d2q.sub");
        String normLbl = fn.nextLabel("d2q.norm");

        String isMax = fn.nextTemp("ismax");
        fn.emit(isMax + " = icmp eq i64 " + exp64 + ", 2047");
        fn.emitTerminator("br i1 " + isMax + ", label %" + specLbl + ", label %" + finLbl);

        fn.startBlock(specLbl);
        String isInf = fn.nextTemp("isinf");
        String f128 = fn.nextTemp("f128");
        String fSh = fn.nextTemp("fsh");
        String qNan = fn.nextTemp("qnan");
        String spFr = fn.nextTemp("spfr");
        String infE = fn.nextTemp("infe");
        String sp1 = fn.nextTemp("sp1");
        String sp2 = fn.nextTemp("sp2");
        String spRes = fn.nextTemp("spres");
        fn.emit(isInf + " = icmp eq i64 " + frac64 + ", 0");
        fn.emit(f128 + " = zext i64 " + frac64 + " to i128");
        fn.emit(fSh + " = shl i128 " + f128 + ", 60");
        // 1 << 111 = 2596148429267413814265248164610048
        fn.emit(qNan + " = or i128 " + fSh + ", 2596148429267413814265248164610048");
        fn.emit(spFr + " = select i1 " + isInf + ", i128 0, i128 " + qNan);
        // 0x7FFF << 112 = 170135991163610696904058773219554885632
        fn.emit(infE + " = or i128 " + signPos + ", 170135991163610696904058773219554885632");
        fn.emit(sp1 + " = or i128 " + infE + ", " + spFr);
        fn.emit(spRes + " = bitcast i128 " + sp1 + " to fp128");
        fn.emitTerminator("ret fp128 " + spRes);

        fn.startBlock(finLbl);
        String isE0 = fn.nextTemp("ise0");
        fn.emit(isE0 + " = icmp eq i64 " + exp64 + ", 0");
        fn.emitTerminator("br i1 " + isE0 + ", label %" + subOrZLbl + ", label %" + normLbl);

        fn.startBlock(subOrZLbl);
        String isZ = fn.nextTemp("isz");
        fn.emit(isZ + " = icmp eq i64 " + frac64 + ", 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + subLbl);

        fn.startBlock(zeroLbl);
        String zRes = fn.nextTemp("zres");
        fn.emit(zRes + " = bitcast i128 " + signPos + " to fp128");
        fn.emitTerminator("ret fp128 " + zRes);

        fn.startBlock(subLbl);
        String lz = fn.nextTemp("lz");
        String sh = fn.nextTemp("sh");
        String nfSh = fn.nextTemp("nfsh");
        String nf = fn.nextTemp("nf");
        String nf128 = fn.nextTemp("nf128");
        String nfPos = fn.nextTemp("nfpos");
        String se128 = fn.nextTemp("se128");
        String se128z = fn.nextTemp("se128z");
        String sePos = fn.nextTemp("sepos");
        String s1 = fn.nextTemp("s1");
        String s2 = fn.nextTemp("s2");
        String sRes = fn.nextTemp("sres");
        fn.emit(lz + " = call i64 @llvm.ctlz.i64(i64 " + frac64 + ", i1 true)");
        fn.emit(sh + " = sub i64 " + lz + ", 11");
        fn.emit(nfSh + " = shl i64 " + frac64 + ", " + sh);
        fn.emit(nf + " = and i64 " + nfSh + ", 4503599627370495");
        fn.emit(nf128 + " = zext i64 " + nf + " to i128");
        fn.emit(nfPos + " = shl i128 " + nf128 + ", 60");
        // -1022 - sh + 16383 = 15361 - sh
        fn.emit(se128 + " = sub i64 15361, " + sh);
        fn.emit(se128z + " = zext i64 " + se128 + " to i128");
        fn.emit(sePos + " = shl i128 " + se128z + ", 112");
        fn.emit(s1 + " = or i128 " + signPos + ", " + sePos);
        fn.emit(s2 + " = or i128 " + s1 + ", " + nfPos);
        fn.emit(sRes + " = bitcast i128 " + s2 + " to fp128");
        fn.emitTerminator("ret fp128 " + sRes);

        fn.startBlock(normLbl);
        // exp128 = exp64 + 15360
        String ne64 = fn.nextTemp("ne64");
        String ne128 = fn.nextTemp("ne128");
        String nePos = fn.nextTemp("nepos");
        String nfr128 = fn.nextTemp("nfr128");
        String nfrPos = fn.nextTemp("nfrpos");
        String n1 = fn.nextTemp("n1");
        String n2 = fn.nextTemp("n2");
        String nRes = fn.nextTemp("nres");
        fn.emit(ne64 + " = add i64 " + exp64 + ", 15360");
        fn.emit(ne128 + " = zext i64 " + ne64 + " to i128");
        fn.emit(nePos + " = shl i128 " + ne128 + ", 112");
        fn.emit(nfr128 + " = zext i64 " + frac64 + " to i128");
        fn.emit(nfrPos + " = shl i128 " + nfr128 + ", 60");
        fn.emit(n1 + " = or i128 " + signPos + ", " + nePos);
        fn.emit(n2 + " = or i128 " + n1 + ", " + nfrPos);
        fn.emit(nRes + " = bitcast i128 " + n2 + " to fp128");
        fn.emitTerminator("ret fp128 " + nRes);
        module.addFunction(fn);
    }

    /**
     * Pure-LLVM-IR IEEE 754 binary128 -> i128 truncation without {@code __fixtf*} builtins.
     */
    void emitF128ToI128Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i128 @" + F128_TO_I128_FN + "(fp128 %x, i1 %signed)"
        );
        String fracMask = "5192296858534827628530496329220095";
        String impOne = "5192296858534827628530496329220096";

        String bits = fn.nextTemp("b");
        String isNeg = fn.nextTemp("neg");
        String expSh = fn.nextTemp("esh");
        String expAnd = fn.nextTemp("eand");
        String exp128 = fn.nextTemp("e128");
        String frac128 = fn.nextTemp("f128");
        String ltBias = fn.nextTemp("ltb");
        String isSpec = fn.nextTemp("issp");
        String badExp = fn.nextTemp("bad");

        String retZeroLbl = fn.nextLabel("q2i.zero");
        String okLbl = fn.nextLabel("q2i.ok");
        String shlLbl = fn.nextLabel("q2i.shl");
        String shrLbl = fn.nextLabel("q2i.shr");
        String doneLbl = fn.nextLabel("q2i.done");

        fn.emit(bits + " = bitcast fp128 %x to i128");
        fn.emit(isNeg + " = icmp slt i128 " + bits + ", 0");
        fn.emit(expSh + " = lshr i128 " + bits + ", 112");
        fn.emit(expAnd + " = and i128 " + expSh + ", 32767");
        fn.emit(exp128 + " = trunc i128 " + expAnd + " to i32");
        fn.emit(frac128 + " = and i128 " + bits + ", " + fracMask);
        fn.emit(ltBias + " = icmp slt i32 " + exp128 + ", 16383");
        fn.emit(isSpec + " = icmp sge i32 " + exp128 + ", 16511");
        fn.emit(badExp + " = or i1 " + ltBias + ", " + isSpec);
        fn.emitTerminator("br i1 " + badExp + ", label %" + retZeroLbl + ", label %" + okLbl);

        fn.startBlock(retZeroLbl);
        fn.emitTerminator("ret i128 0");

        fn.startBlock(okLbl);
        String unbExp = fn.nextTemp("uexp");
        String sig = fn.nextTemp("sig");
        String ge112 = fn.nextTemp("ge112");
        fn.emit(unbExp + " = sub i32 " + exp128 + ", 16383");
        fn.emit(sig + " = or i128 " + frac128 + ", " + impOne);
        fn.emit(ge112 + " = icmp sge i32 " + unbExp + ", 112");
        fn.emitTerminator("br i1 " + ge112 + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh128 = fn.nextTemp("lsh128");
        String magL = fn.nextTemp("magl");
        fn.emit(lsh32 + " = sub i32 " + unbExp + ", 112");
        fn.emit(lsh128 + " = zext i32 " + lsh32 + " to i128");
        fn.emit(magL + " = shl i128 " + sig + ", " + lsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String magR = fn.nextTemp("magr");
        fn.emit(rsh32 + " = sub i32 112, " + unbExp);
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(magR + " = lshr i128 " + sig + ", " + rsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String mag = fn.nextTemp("mag");
        String negMag = fn.nextTemp("nmag");
        String doNeg = fn.nextTemp("dneg");
        String res = fn.nextTemp("res");
        fn.emit(mag + " = phi i128 [ " + magL + ", %" + shlLbl + " ], [ " + magR + ", %" + shrLbl + " ]");
        fn.emit(negMag + " = sub i128 0, " + mag);
        fn.emit(doNeg + " = and i1 %signed, " + isNeg);
        fn.emit(res + " = select i1 " + doNeg + ", i128 " + negMag + ", i128 " + mag);
        fn.emitTerminator("ret i128 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR i128/u128 -> IEEE 754 binary64/32/16/bfloat16 conversion (returns raw bits in i64)
     * without {@code __floatti*} / {@code __floatunti*} builtins.
     */
    void emitI128ToIeeeBitsHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal i64 @" + I128_TO_IEEE_BITS_FN + "(i128 %v, i1 %signed, i32 %expBits, i32 %fracBits)"
        );
        String isZ = fn.nextTemp("isz");
        String zeroLbl = fn.nextLabel("i2f.zero");
        String nzLbl = fn.nextLabel("i2f.nz");
        String retInfLbl = fn.nextLabel("i2f.inf");
        String packLbl = fn.nextLabel("i2f.pack");
        String shlLbl = fn.nextLabel("i2f.shl");
        String shrLbl = fn.nextLabel("i2f.shr");
        String finishLbl = fn.nextLabel("i2f.fin");

        fn.emit(isZ + " = icmp eq i128 %v, 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret i64 0");

        fn.startBlock(nzLbl);
        String vNeg = fn.nextTemp("vneg");
        String sign = fn.nextTemp("sgn");
        String negV = fn.nextTemp("negv");
        String mag = fn.nextTemp("mag");
        fn.emit(vNeg + " = icmp slt i128 %v, 0");
        fn.emit(sign + " = and i1 %signed, " + vNeg);
        fn.emit(negV + " = sub i128 0, %v");
        fn.emit(mag + " = select i1 " + sign + ", i128 " + negV + ", i128 %v");
        String lz = emitCtlz128Via64(fn, mag);
        String unbExp = fn.nextTemp("uexp");
        String em1 = fn.nextTemp("em1");
        String biasSh = fn.nextTemp("bsh");
        String bias = fn.nextTemp("bias");
        String infSh = fn.nextTemp("ish");
        String infExp32 = fn.nextTemp("ie32");
        String infExp64 = fn.nextTemp("ie64");
        String tot32 = fn.nextTemp("t32");
        String tot64 = fn.nextTemp("t64");
        String frac64 = fn.nextTemp("f64");
        String sign64 = fn.nextTemp("s64");
        String signPos = fn.nextTemp("spos");
        String gtBias = fn.nextTemp("gtb");
        fn.emit(unbExp + " = sub i32 127, " + lz);
        fn.emit(em1 + " = sub i32 %expBits, 1");
        fn.emit(biasSh + " = shl i32 1, " + em1);
        fn.emit(bias + " = sub i32 " + biasSh + ", 1");
        fn.emit(infSh + " = shl i32 1, %expBits");
        fn.emit(infExp32 + " = sub i32 " + infSh + ", 1");
        fn.emit(infExp64 + " = zext i32 " + infExp32 + " to i64");
        fn.emit(tot32 + " = add i32 %expBits, %fracBits");
        fn.emit(tot64 + " = zext i32 " + tot32 + " to i64");
        fn.emit(frac64 + " = zext i32 %fracBits to i64");
        fn.emit(sign64 + " = zext i1 " + sign + " to i64");
        fn.emit(signPos + " = shl i64 " + sign64 + ", " + tot64);
        fn.emit(gtBias + " = icmp sgt i32 " + unbExp + ", " + bias);
        fn.emitTerminator("br i1 " + gtBias + ", label %" + retInfLbl + ", label %" + packLbl);

        fn.startBlock(retInfLbl);
        String infPos = fn.nextTemp("ipos");
        String infRes = fn.nextTemp("ires");
        fn.emit(infPos + " = shl i64 " + infExp64 + ", " + frac64);
        fn.emit(infRes + " = or i64 " + signPos + ", " + infPos);
        fn.emitTerminator("ret i64 " + infRes);

        fn.startBlock(packLbl);
        String leFrac = fn.nextTemp("lefr");
        fn.emit(leFrac + " = icmp sle i32 " + unbExp + ", %fracBits");
        fn.emitTerminator("br i1 " + leFrac + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh64 = fn.nextTemp("lsh64");
        String mag64 = fn.nextTemp("m64");
        String qL = fn.nextTemp("ql");
        fn.emit(lsh32 + " = sub i32 %fracBits, " + unbExp);
        fn.emit(lsh64 + " = zext i32 " + lsh32 + " to i64");
        fn.emit(mag64 + " = trunc i128 " + mag + " to i64");
        fn.emit(qL + " = shl i64 " + mag64 + ", " + lsh64);
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String q128 = fn.nextTemp("q128");
        String qRaw = fn.nextTemp("qraw");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hb = fn.nextTemp("hb");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rs = fn.nextTemp("rs");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qR = fn.nextTemp("qr");
        fn.emit(rsh32 + " = sub i32 " + unbExp + ", %fracBits");
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(q128 + " = lshr i128 " + mag + ", " + rsh128);
        fn.emit(qRaw + " = trunc i128 " + q128 + " to i64");
        fn.emit(sm1 + " = sub i128 " + rsh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + mag + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hb + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + mag + ", " + rm);
        fn.emit(rs + " = icmp ne i128 " + rAnd + ", 0");
        fn.emit(qLsb + " = and i64 " + qRaw + ", 1");
        fn.emit(qOdd + " = icmp ne i64 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rs + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hb + ", " + tos);
        fn.emit(qp1 + " = add i64 " + qRaw + ", 1");
        fn.emit(qR + " = select i1 " + rndUp + ", i64 " + qp1 + ", i64 " + qRaw);
        fn.emitTerminator("br label %" + finishLbl);

        fn.startBlock(finishLbl);
        String qPhi = fn.nextTemp("qphi");
        String fp1 = fn.nextTemp("fp1");
        String oshfp1 = fn.nextTemp("oshfp1");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String ueP1 = fn.nextTemp("uep1");
        String ueFin = fn.nextTemp("uefin");
        String nOvf = fn.nextTemp("novf");
        String be32 = fn.nextTemp("be32");
        String be64 = fn.nextTemp("be64");
        String fm0 = fn.nextTemp("fm0");
        String fm = fn.nextTemp("fm");
        String frRaw = fn.nextTemp("frr");
        String fBe = fn.nextTemp("fbe");
        String fFr = fn.nextTemp("ffr");
        String ePos = fn.nextTemp("epos");
        String se = fn.nextTemp("se");
        String res = fn.nextTemp("res");
        fn.emit(qPhi + " = phi i64 [ " + qL + ", %" + shlLbl + " ], [ " + qR + ", %" + shrLbl + " ]");
        fn.emit(fp1 + " = add i64 " + frac64 + ", 1");
        fn.emit(oshfp1 + " = shl i64 1, " + fp1);
        fn.emit(nCar + " = icmp uge i64 " + qPhi + ", " + oshfp1);
        fn.emit(qHalf + " = lshr i64 " + qPhi + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i64 " + qHalf + ", i64 " + qPhi);
        fn.emit(ueP1 + " = add i32 " + unbExp + ", 1");
        fn.emit(ueFin + " = select i1 " + nCar + ", i32 " + ueP1 + ", i32 " + unbExp);
        fn.emit(nOvf + " = icmp sgt i32 " + ueFin + ", " + bias);
        fn.emit(be32 + " = add i32 " + ueFin + ", " + bias);
        fn.emit(be64 + " = zext i32 " + be32 + " to i64");
        fn.emit(fm0 + " = shl i64 1, " + frac64);
        fn.emit(fm + " = sub i64 " + fm0 + ", 1");
        fn.emit(frRaw + " = and i64 " + qNorm + ", " + fm);
        fn.emit(fBe + " = select i1 " + nOvf + ", i64 " + infExp64 + ", i64 " + be64);
        fn.emit(fFr + " = select i1 " + nOvf + ", i64 0, i64 " + frRaw);
        fn.emit(ePos + " = shl i64 " + fBe + ", " + frac64);
        fn.emit(se + " = or i64 " + signPos + ", " + ePos);
        fn.emit(res + " = or i64 " + se + ", " + fFr);
        fn.emitTerminator("ret i64 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR i128/u128 -> IEEE 754 binary128 conversion without {@code __float*tf} builtins.
     */
    void emitI128ToF128Helper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + I128_TO_F128_FN + "(i128 %v, i1 %signed)"
        );
        // FRAC128_MASK = (1 << 112) - 1 = 5192296858534827628530496329220095
        // CARRY_BIT    = 1 << 113       = 10384593717069655257060992658440192
        String fracMask = "5192296858534827628530496329220095";
        String carryBit = "10384593717069655257060992658440192";

        String isZ = fn.nextTemp("isz");
        String zeroLbl = fn.nextLabel("i2q.zero");
        String nzLbl = fn.nextLabel("i2q.nz");
        String shlLbl = fn.nextLabel("i2q.shl");
        String shrLbl = fn.nextLabel("i2q.shr");
        String doneLbl = fn.nextLabel("i2q.done");

        fn.emit(isZ + " = icmp eq i128 %v, 0");
        fn.emitTerminator("br i1 " + isZ + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret fp128 0xL00000000000000000000000000000000");

        fn.startBlock(nzLbl);
        String vNeg = fn.nextTemp("vneg");
        String sign = fn.nextTemp("sgn");
        String negV = fn.nextTemp("negv");
        String mag = fn.nextTemp("mag");
        fn.emit(vNeg + " = icmp slt i128 %v, 0");
        fn.emit(sign + " = and i1 %signed, " + vNeg);
        fn.emit(negV + " = sub i128 0, %v");
        fn.emit(mag + " = select i1 " + sign + ", i128 " + negV + ", i128 %v");
        String lz = emitCtlz128Via64(fn, mag);
        String unbExp = fn.nextTemp("uexp");
        String le112 = fn.nextTemp("le112");
        fn.emit(unbExp + " = sub i32 127, " + lz);
        fn.emit(le112 + " = icmp sle i32 " + unbExp + ", 112");
        fn.emitTerminator("br i1 " + le112 + ", label %" + shlLbl + ", label %" + shrLbl);

        fn.startBlock(shlLbl);
        String lsh32 = fn.nextTemp("lsh32");
        String lsh128 = fn.nextTemp("lsh128");
        String qL = fn.nextTemp("ql");
        fn.emit(lsh32 + " = sub i32 112, " + unbExp);
        fn.emit(lsh128 + " = zext i32 " + lsh32 + " to i128");
        fn.emit(qL + " = shl i128 " + mag + ", " + lsh128);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(shrLbl);
        String rsh32 = fn.nextTemp("rsh32");
        String rsh128 = fn.nextTemp("rsh128");
        String qRaw = fn.nextTemp("qraw");
        String sm1 = fn.nextTemp("sm1");
        String hbSh = fn.nextTemp("hbsh");
        String hbAnd = fn.nextTemp("hband");
        String hb = fn.nextTemp("hb");
        String rm0 = fn.nextTemp("rm0");
        String rm = fn.nextTemp("rm");
        String rAnd = fn.nextTemp("rand");
        String rs = fn.nextTemp("rs");
        String qLsb = fn.nextTemp("qlsb");
        String qOdd = fn.nextTemp("qodd");
        String tos = fn.nextTemp("tos");
        String rndUp = fn.nextTemp("rup");
        String qp1 = fn.nextTemp("qp1");
        String qR = fn.nextTemp("qr");
        fn.emit(rsh32 + " = sub i32 " + unbExp + ", 112");
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(qRaw + " = lshr i128 " + mag + ", " + rsh128);
        fn.emit(sm1 + " = sub i128 " + rsh128 + ", 1");
        fn.emit(hbSh + " = lshr i128 " + mag + ", " + sm1);
        fn.emit(hbAnd + " = and i128 " + hbSh + ", 1");
        fn.emit(hb + " = icmp ne i128 " + hbAnd + ", 0");
        fn.emit(rm0 + " = shl i128 1, " + sm1);
        fn.emit(rm + " = sub i128 " + rm0 + ", 1");
        fn.emit(rAnd + " = and i128 " + mag + ", " + rm);
        fn.emit(rs + " = icmp ne i128 " + rAnd + ", 0");
        fn.emit(qLsb + " = and i128 " + qRaw + ", 1");
        fn.emit(qOdd + " = icmp ne i128 " + qLsb + ", 0");
        fn.emit(tos + " = or i1 " + rs + ", " + qOdd);
        fn.emit(rndUp + " = and i1 " + hb + ", " + tos);
        fn.emit(qp1 + " = add i128 " + qRaw + ", 1");
        fn.emit(qR + " = select i1 " + rndUp + ", i128 " + qp1 + ", i128 " + qRaw);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        String qPhi = fn.nextTemp("qphi");
        String nCar = fn.nextTemp("ncar");
        String qHalf = fn.nextTemp("qhalf");
        String qNorm = fn.nextTemp("qnorm");
        String ueP1 = fn.nextTemp("uep1");
        String ueFin = fn.nextTemp("uefin");
        String be32 = fn.nextTemp("be32");
        String be128 = fn.nextTemp("be128");
        String ePos = fn.nextTemp("epos");
        String fr = fn.nextTemp("fr");
        String s128 = fn.nextTemp("s128");
        String sPos = fn.nextTemp("spos");
        String se = fn.nextTemp("se");
        String bits = fn.nextTemp("bits");
        String res = fn.nextTemp("res");
        fn.emit(qPhi + " = phi i128 [ " + qL + ", %" + shlLbl + " ], [ " + qR + ", %" + shrLbl + " ]");
        fn.emit(nCar + " = icmp uge i128 " + qPhi + ", " + carryBit);
        fn.emit(qHalf + " = lshr i128 " + qPhi + ", 1");
        fn.emit(qNorm + " = select i1 " + nCar + ", i128 " + qHalf + ", i128 " + qPhi);
        fn.emit(ueP1 + " = add i32 " + unbExp + ", 1");
        fn.emit(ueFin + " = select i1 " + nCar + ", i32 " + ueP1 + ", i32 " + unbExp);
        fn.emit(be32 + " = add i32 " + ueFin + ", 16383");
        fn.emit(be128 + " = zext i32 " + be32 + " to i128");
        fn.emit(ePos + " = shl i128 " + be128 + ", 112");
        fn.emit(fr + " = and i128 " + qNorm + ", " + fracMask);
        fn.emit(s128 + " = zext i1 " + sign + " to i128");
        fn.emit(sPos + " = shl i128 " + s128 + ", 127");
        fn.emit(se + " = or i128 " + sPos + ", " + ePos);
        fn.emit(bits + " = or i128 " + se + ", " + fr);
        fn.emit(res + " = bitcast i128 " + bits + " to fp128");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }

}