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
     * Bit-exact pure-LLVM-IR IEEE 754 binary128 -> binary64/32/16 conversion (returns raw bits in i64)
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
     * Exact pure-LLVM-IR i128/u128 -> IEEE 754 binary64/32/16 conversion (returns raw bits in i64)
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


    private String emitPackSignedZero(FunctionBuilder fn, String signI1) {
        String s128 = fn.nextTemp("sz.s128");
        String sPos = fn.nextTemp("sz.pos");
        String z = fn.nextTemp("sz.fp");
        fn.emit(s128 + " = zext i1 " + signI1 + " to i128");
        fn.emit(sPos + " = shl i128 " + s128 + ", 127");
        fn.emit(z + " = bitcast i128 " + sPos + " to fp128");
        return z;
    }

    private String emitPackSignedInf(FunctionBuilder fn, String signI1) {
        String s128 = fn.nextTemp("si.s128");
        String sPos = fn.nextTemp("si.pos");
        String bits = fn.nextTemp("si.bits");
        String inf = fn.nextTemp("si.fp");
        fn.emit(s128 + " = zext i1 " + signI1 + " to i128");
        fn.emit(sPos + " = shl i128 " + s128 + ", 127");
        fn.emit(bits + " = or i128 " + sPos + ", 170135991163610696904058773219554885632");
        fn.emit(inf + " = bitcast i128 " + bits + " to fp128");
        return inf;
    }

    private String emitPackF128Fields(FunctionBuilder fn, String signI1, String biasedExp128, String frac128) {
        String s128 = fn.nextTemp("pk.s128");
        String sPos = fn.nextTemp("pk.spos");
        String ePos = fn.nextTemp("pk.epos");
        String se = fn.nextTemp("pk.se");
        String bits = fn.nextTemp("pk.bits");
        String res = fn.nextTemp("pk.fp");
        fn.emit(s128 + " = zext i1 " + signI1 + " to i128");
        fn.emit(sPos + " = shl i128 " + s128 + ", 127");
        fn.emit(ePos + " = shl i128 " + biasedExp128 + ", 112");
        fn.emit(se + " = or i128 " + sPos + ", " + ePos);
        fn.emit(bits + " = or i128 " + se + ", " + frac128);
        fn.emit(res + " = bitcast i128 " + bits + " to fp128");
        return res;
    }

    /**
     * Normalizes and rounds a 116-bit significand (113 significand bits + 3 GRS bits, value =
     * {@code (-1)^sign * sig * 2^(exp - 115)}) to an exact IEEE 754 binary128 {@code fp128}
     * using round-to-nearest-even, handling subnormals and overflow.
     */
    void emitF128PackRoundHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_PACK_ROUND_FN + "(i1 %sign, i32 %exp, i128 %sig)"
        );
        String fracMask = "5192296858534827628530496329220095";
        String impOne   = "5192296858534827628530496329220096";
        String carryBit = "10384593717069655257060992658440192";

        String isZero = fn.nextTemp("pr.isz");
        String zeroLbl = fn.nextLabel("pr.zero");
        String nzLbl = fn.nextLabel("pr.nz");
        String rshLbl = fn.nextLabel("pr.rsh");
        String chkLshLbl = fn.nextLabel("pr.chklsh");
        String lshLbl = fn.nextLabel("pr.lsh");
        String normDoneLbl = fn.nextLabel("pr.ndone");
        String subLbl = fn.nextLabel("pr.sub");
        String subShLbl = fn.nextLabel("pr.subsh");
        String normRndLbl = fn.nextLabel("pr.nrnd");

        fn.emit(isZero + " = icmp eq i128 %sig, 0");
        fn.emitTerminator("br i1 " + isZero + ", label %" + zeroLbl + ", label %" + nzLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret fp128 " + emitPackSignedZero(fn, "%sign"));

        fn.startBlock(nzLbl);
        String lz = emitCtlz128Via64(fn, "%sig");
        String lt12 = fn.nextTemp("pr.lt12");
        fn.emit(lt12 + " = icmp slt i32 " + lz + ", 12");
        fn.emitTerminator("br i1 " + lt12 + ", label %" + rshLbl + ", label %" + chkLshLbl);

        fn.startBlock(rshLbl);
        String rsh32 = fn.nextTemp("pr.rsh32");
        String rsh128 = fn.nextTemp("pr.rsh128");
        String qRsh = fn.nextTemp("pr.qrsh");
        String rm0 = fn.nextTemp("pr.rm0");
        String rMask = fn.nextTemp("pr.rmask");
        String rLost = fn.nextTemp("pr.rlost");
        String rHasSt = fn.nextTemp("pr.rhst");
        String rSt128 = fn.nextTemp("pr.rst");
        String sigRsh = fn.nextTemp("pr.sigr");
        String expRsh = fn.nextTemp("pr.expr");
        fn.emit(rsh32 + " = sub i32 12, " + lz);
        fn.emit(rsh128 + " = zext i32 " + rsh32 + " to i128");
        fn.emit(qRsh + " = lshr i128 %sig, " + rsh128);
        fn.emit(rm0 + " = shl i128 1, " + rsh128);
        fn.emit(rMask + " = sub i128 " + rm0 + ", 1");
        fn.emit(rLost + " = and i128 %sig, " + rMask);
        fn.emit(rHasSt + " = icmp ne i128 " + rLost + ", 0");
        fn.emit(rSt128 + " = zext i1 " + rHasSt + " to i128");
        fn.emit(sigRsh + " = or i128 " + qRsh + ", " + rSt128);
        fn.emit(expRsh + " = add i32 %exp, " + rsh32);
        fn.emitTerminator("br label %" + normDoneLbl);

        fn.startBlock(chkLshLbl);
        String gt12 = fn.nextTemp("pr.gt12");
        fn.emit(gt12 + " = icmp sgt i32 " + lz + ", 12");
        fn.emitTerminator("br i1 " + gt12 + ", label %" + lshLbl + ", label %" + normDoneLbl);

        fn.startBlock(lshLbl);
        String lsh32 = fn.nextTemp("pr.lsh32");
        String lsh128 = fn.nextTemp("pr.lsh128");
        String sigLsh = fn.nextTemp("pr.sigl");
        String expLsh = fn.nextTemp("pr.expl");
        fn.emit(lsh32 + " = sub i32 " + lz + ", 12");
        fn.emit(lsh128 + " = zext i32 " + lsh32 + " to i128");
        fn.emit(sigLsh + " = shl i128 %sig, " + lsh128);
        fn.emit(expLsh + " = sub i32 %exp, " + lsh32);
        fn.emitTerminator("br label %" + normDoneLbl);

        fn.startBlock(normDoneLbl);
        String sigN = fn.nextTemp("pr.sign");
        String expN = fn.nextTemp("pr.expn");
        String isSub = fn.nextTemp("pr.issub");
        fn.emit(sigN + " = phi i128 [ " + sigRsh + ", %" + rshLbl + " ], [ %sig, %" + chkLshLbl + " ], [ " + sigLsh + ", %" + lshLbl + " ]");
        fn.emit(expN + " = phi i32 [ " + expRsh + ", %" + rshLbl + " ], [ %exp, %" + chkLshLbl + " ], [ " + expLsh + ", %" + lshLbl + " ]");
        fn.emit(isSub + " = icmp slt i32 " + expN + ", -16382");
        fn.emitTerminator("br i1 " + isSub + ", label %" + subLbl + ", label %" + normRndLbl);

        fn.startBlock(subLbl);
        String subSh32 = fn.nextTemp("pr.subsh32");
        String tooTiny = fn.nextTemp("pr.tiny");
        fn.emit(subSh32 + " = sub i32 -16382, " + expN);
        fn.emit(tooTiny + " = icmp sge i32 " + subSh32 + ", 117");
        fn.emitTerminator("br i1 " + tooTiny + ", label %" + zeroLbl + ", label %" + subShLbl);

        fn.startBlock(subShLbl);
        String subSh128 = fn.nextTemp("pr.subsh128");
        String sq = fn.nextTemp("pr.sq");
        String sm0 = fn.nextTemp("pr.sm0");
        String sMask = fn.nextTemp("pr.smask");
        String sLost = fn.nextTemp("pr.slost");
        String sHasSt = fn.nextTemp("pr.shst");
        String sSt128 = fn.nextTemp("pr.sst");
        String sigSub = fn.nextTemp("pr.sigsub");
        String sGrs = fn.nextTemp("pr.sgrs");
        String sQuot = fn.nextTemp("pr.squot");
        String sGt4 = fn.nextTemp("pr.sgt4");
        String sEq4 = fn.nextTemp("pr.seq4");
        String sLsb = fn.nextTemp("pr.slsb");
        String sOdd = fn.nextTemp("pr.sodd");
        String sTie = fn.nextTemp("pr.stie");
        String sUp = fn.nextTemp("pr.sup");
        String sInc = fn.nextTemp("pr.sinc");
        String sFin = fn.nextTemp("pr.sfin");
        String sCar = fn.nextTemp("pr.scar");
        String sBe = fn.nextTemp("pr.sbe");
        String sFr = fn.nextTemp("pr.sfr");
        fn.emit(subSh128 + " = zext i32 " + subSh32 + " to i128");
        fn.emit(sq + " = lshr i128 " + sigN + ", " + subSh128);
        fn.emit(sm0 + " = shl i128 1, " + subSh128);
        fn.emit(sMask + " = sub i128 " + sm0 + ", 1");
        fn.emit(sLost + " = and i128 " + sigN + ", " + sMask);
        fn.emit(sHasSt + " = icmp ne i128 " + sLost + ", 0");
        fn.emit(sSt128 + " = zext i1 " + sHasSt + " to i128");
        fn.emit(sigSub + " = or i128 " + sq + ", " + sSt128);
        fn.emit(sGrs + " = and i128 " + sigSub + ", 7");
        fn.emit(sQuot + " = lshr i128 " + sigSub + ", 3");
        fn.emit(sGt4 + " = icmp ugt i128 " + sGrs + ", 4");
        fn.emit(sEq4 + " = icmp eq i128 " + sGrs + ", 4");
        fn.emit(sLsb + " = and i128 " + sQuot + ", 1");
        fn.emit(sOdd + " = icmp ne i128 " + sLsb + ", 0");
        fn.emit(sTie + " = and i1 " + sEq4 + ", " + sOdd);
        fn.emit(sUp + " = or i1 " + sGt4 + ", " + sTie);
        fn.emit(sInc + " = add i128 " + sQuot + ", 1");
        fn.emit(sFin + " = select i1 " + sUp + ", i128 " + sInc + ", i128 " + sQuot);
        fn.emit(sCar + " = icmp uge i128 " + sFin + ", " + impOne);
        fn.emit(sBe + " = select i1 " + sCar + ", i128 1, i128 0");
        fn.emit(sFr + " = select i1 " + sCar + ", i128 0, i128 " + sFin);
        fn.emitTerminator("ret fp128 " + emitPackF128Fields(fn, "%sign", sBe, sFr));

        fn.startBlock(normRndLbl);
        String nGrs = fn.nextTemp("pr.ngrs");
        String nQuot = fn.nextTemp("pr.nquot");
        String nGt4 = fn.nextTemp("pr.ngt4");
        String nEq4 = fn.nextTemp("pr.neq4");
        String nLsb = fn.nextTemp("pr.nlsb");
        String nOdd = fn.nextTemp("pr.nodd");
        String nTie = fn.nextTemp("pr.ntie");
        String nUp = fn.nextTemp("pr.nup");
        String nInc = fn.nextTemp("pr.ninc");
        String nFin = fn.nextTemp("pr.nfin");
        String nCar = fn.nextTemp("pr.ncar");
        String nHalf = fn.nextTemp("pr.nhalf");
        String nSigOut = fn.nextTemp("pr.nsout");
        String expInc = fn.nextTemp("pr.einc");
        String expFin = fn.nextTemp("pr.efin");
        String ovf = fn.nextTemp("pr.ovf");
        String be32 = fn.nextTemp("pr.be32");
        String be128 = fn.nextTemp("pr.be128");
        String nBe = fn.nextTemp("pr.nbe");
        String nFrRaw = fn.nextTemp("pr.nfrr");
        String nFr = fn.nextTemp("pr.nfr");
        fn.emit(nGrs + " = and i128 " + sigN + ", 7");
        fn.emit(nQuot + " = lshr i128 " + sigN + ", 3");
        fn.emit(nGt4 + " = icmp ugt i128 " + nGrs + ", 4");
        fn.emit(nEq4 + " = icmp eq i128 " + nGrs + ", 4");
        fn.emit(nLsb + " = and i128 " + nQuot + ", 1");
        fn.emit(nOdd + " = icmp ne i128 " + nLsb + ", 0");
        fn.emit(nTie + " = and i1 " + nEq4 + ", " + nOdd);
        fn.emit(nUp + " = or i1 " + nGt4 + ", " + nTie);
        fn.emit(nInc + " = add i128 " + nQuot + ", 1");
        fn.emit(nFin + " = select i1 " + nUp + ", i128 " + nInc + ", i128 " + nQuot);
        fn.emit(nCar + " = icmp uge i128 " + nFin + ", " + carryBit);
        fn.emit(nHalf + " = lshr i128 " + nFin + ", 1");
        fn.emit(nSigOut + " = select i1 " + nCar + ", i128 " + nHalf + ", i128 " + nFin);
        fn.emit(expInc + " = add i32 " + expN + ", 1");
        fn.emit(expFin + " = select i1 " + nCar + ", i32 " + expInc + ", i32 " + expN);
        fn.emit(ovf + " = icmp sgt i32 " + expFin + ", 16383");
        fn.emit(be32 + " = add i32 " + expFin + ", 16383");
        fn.emit(be128 + " = zext i32 " + be32 + " to i128");
        fn.emit(nBe + " = select i1 " + ovf + ", i128 32767, i128 " + be128);
        fn.emit(nFrRaw + " = and i128 " + nSigOut + ", " + fracMask);
        fn.emit(nFr + " = select i1 " + ovf + ", i128 0, i128 " + nFrRaw);
        fn.emitTerminator("ret fp128 " + emitPackF128Fields(fn, "%sign", nBe, nFr));
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary128 addition without {@code __addtf3}.
     */
    void emitF128AddHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_ADD_FN + "(fp128 %a, fp128 %b)"
        );
        String absMask  = "170141183460469231731687303715884105727";
        String infBits  = "170135991163610696904058773219554885632";
        String fracMask = "5192296858534827628530496329220095";
        String impOne   = "5192296858534827628530496329220096";
        String qNanHex  = "0xL00000000000000007FFF800000000000";

        String ab = fn.nextTemp("ab");
        String bb = fn.nextTemp("bb");
        String aAbs = fn.nextTemp("aabs");
        String bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan");
        String bNan = fn.nextTemp("bnan");
        String anyNan = fn.nextTemp("anynan");

        String nanLbl = fn.nextLabel("fadd.nan");
        String chkInfLbl = fn.nextLabel("fadd.chkinf");
        String aInfLbl = fn.nextLabel("fadd.ainf");
        String chkBInfLbl = fn.nextLabel("fadd.chkbinf");
        String bInfLbl = fn.nextLabel("fadd.binf");
        String chkZeroLbl = fn.nextLabel("fadd.chkz");
        String aZeroLbl = fn.nextLabel("fadd.az");
        String chkBZeroLbl = fn.nextLabel("fadd.chkbz");
        String bZeroLbl = fn.nextLabel("fadd.bz");
        String finLbl = fn.nextLabel("fadd.fin");
        String bigDiffLbl = fn.nextLabel("fadd.bigd");
        String smallDiffLbl = fn.nextLabel("fadd.smalld");
        String alignDoneLbl = fn.nextLabel("fadd.adone");
        String sameSignLbl = fn.nextLabel("fadd.same");
        String diffSignLbl = fn.nextLabel("fadd.diff");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(aAbs + " = and i128 " + ab + ", " + absMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + absMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(anyNan + " = or i1 " + aNan + ", " + bNan);
        fn.emitTerminator("br i1 " + anyNan + ", label %" + nanLbl + ", label %" + chkInfLbl);

        fn.startBlock(nanLbl);
        fn.emitTerminator("ret fp128 " + qNanHex);

        fn.startBlock(chkInfLbl);
        String sa = fn.nextTemp("sa");
        String sb = fn.nextTemp("sb");
        String aIsInf = fn.nextTemp("aisinf");
        String bIsInf = fn.nextTemp("bisinf");
        fn.emit(sa + " = icmp slt i128 " + ab + ", 0");
        fn.emit(sb + " = icmp slt i128 " + bb + ", 0");
        fn.emit(aIsInf + " = icmp eq i128 " + aAbs + ", " + infBits);
        fn.emit(bIsInf + " = icmp eq i128 " + bAbs + ", " + infBits);
        fn.emitTerminator("br i1 " + aIsInf + ", label %" + aInfLbl + ", label %" + chkBInfLbl);

        fn.startBlock(aInfLbl);
        String oppSigns = fn.nextTemp("opps");
        String infCancel = fn.nextTemp("infc");
        String infARes = fn.nextTemp("infar");
        fn.emit(oppSigns + " = xor i1 " + sa + ", " + sb);
        fn.emit(infCancel + " = and i1 " + bIsInf + ", " + oppSigns);
        fn.emit(infARes + " = select i1 " + infCancel + ", fp128 " + qNanHex + ", fp128 %a");
        fn.emitTerminator("ret fp128 " + infARes);

        fn.startBlock(chkBInfLbl);
        fn.emitTerminator("br i1 " + bIsInf + ", label %" + bInfLbl + ", label %" + chkZeroLbl);

        fn.startBlock(bInfLbl);
        fn.emitTerminator("ret fp128 %b");

        fn.startBlock(chkZeroLbl);
        String aIsZero = fn.nextTemp("aiz");
        String bIsZero = fn.nextTemp("biz");
        fn.emit(aIsZero + " = icmp eq i128 " + aAbs + ", 0");
        fn.emit(bIsZero + " = icmp eq i128 " + bAbs + ", 0");
        fn.emitTerminator("br i1 " + aIsZero + ", label %" + aZeroLbl + ", label %" + chkBZeroLbl);

        fn.startBlock(aZeroLbl);
        String bothNeg = fn.nextTemp("bneg");
        fn.emit(bothNeg + " = and i1 " + sa + ", " + sb);
        String zPack = emitPackSignedZero(fn, bothNeg);
        String azRes = fn.nextTemp("azres");
        fn.emit(azRes + " = select i1 " + bIsZero + ", fp128 " + zPack + ", fp128 %b");
        fn.emitTerminator("ret fp128 " + azRes);

        fn.startBlock(chkBZeroLbl);
        fn.emitTerminator("br i1 " + bIsZero + ", label %" + bZeroLbl + ", label %" + finLbl);

        fn.startBlock(bZeroLbl);
        fn.emitTerminator("ret fp128 %a");

        fn.startBlock(finLbl);
        String swap = fn.nextTemp("swp");
        String hiBits = fn.nextTemp("hib");
        String loBits = fn.nextTemp("lob");
        String sHi = fn.nextTemp("shi");
        String sLo = fn.nextTemp("slo");
        String eHiSh = fn.nextTemp("ehish");
        String eHiAnd = fn.nextTemp("ehia");
        String eHi = fn.nextTemp("ehi");
        String fHi = fn.nextTemp("fhi");
        String eLoSh = fn.nextTemp("elosh");
        String eLoAnd = fn.nextTemp("eloa");
        String eLo = fn.nextTemp("elo");
        String fLo = fn.nextTemp("flo");
        String hiSub = fn.nextTemp("hisub");
        String uHiNorm = fn.nextTemp("uhin");
        String uHi = fn.nextTemp("uhi");
        String mHiNorm = fn.nextTemp("mhin");
        String mHiRaw = fn.nextTemp("mhir");
        String mHi = fn.nextTemp("mhi");
        String loSub = fn.nextTemp("losub");
        String uLoNorm = fn.nextTemp("ulon");
        String uLo = fn.nextTemp("ulo");
        String mLoNorm = fn.nextTemp("mlon");
        String mLoRaw = fn.nextTemp("mlor");
        String mLo = fn.nextTemp("mlo");
        String diff = fn.nextTemp("diff");
        String bigDiff = fn.nextTemp("bigd");

        fn.emit(swap + " = icmp ult i128 " + aAbs + ", " + bAbs);
        fn.emit(hiBits + " = select i1 " + swap + ", i128 " + bb + ", i128 " + ab);
        fn.emit(loBits + " = select i1 " + swap + ", i128 " + ab + ", i128 " + bb);
        fn.emit(sHi + " = icmp slt i128 " + hiBits + ", 0");
        fn.emit(sLo + " = icmp slt i128 " + loBits + ", 0");
        fn.emit(eHiSh + " = lshr i128 " + hiBits + ", 112");
        fn.emit(eHiAnd + " = and i128 " + eHiSh + ", 32767");
        fn.emit(eHi + " = trunc i128 " + eHiAnd + " to i32");
        fn.emit(fHi + " = and i128 " + hiBits + ", " + fracMask);
        fn.emit(eLoSh + " = lshr i128 " + loBits + ", 112");
        fn.emit(eLoAnd + " = and i128 " + eLoSh + ", 32767");
        fn.emit(eLo + " = trunc i128 " + eLoAnd + " to i32");
        fn.emit(fLo + " = and i128 " + loBits + ", " + fracMask);

        fn.emit(hiSub + " = icmp eq i32 " + eHi + ", 0");
        fn.emit(uHiNorm + " = sub i32 " + eHi + ", 16383");
        fn.emit(uHi + " = select i1 " + hiSub + ", i32 -16382, i32 " + uHiNorm);
        fn.emit(mHiNorm + " = or i128 " + fHi + ", " + impOne);
        fn.emit(mHiRaw + " = select i1 " + hiSub + ", i128 " + fHi + ", i128 " + mHiNorm);
        fn.emit(mHi + " = shl i128 " + mHiRaw + ", 3");

        fn.emit(loSub + " = icmp eq i32 " + eLo + ", 0");
        fn.emit(uLoNorm + " = sub i32 " + eLo + ", 16383");
        fn.emit(uLo + " = select i1 " + loSub + ", i32 -16382, i32 " + uLoNorm);
        fn.emit(mLoNorm + " = or i128 " + fLo + ", " + impOne);
        fn.emit(mLoRaw + " = select i1 " + loSub + ", i128 " + fLo + ", i128 " + mLoNorm);
        fn.emit(mLo + " = shl i128 " + mLoRaw + ", 3");

        fn.emit(diff + " = sub i32 " + uHi + ", " + uLo);
        fn.emit(bigDiff + " = icmp sge i32 " + diff + ", 117");
        fn.emitTerminator("br i1 " + bigDiff + ", label %" + bigDiffLbl + ", label %" + smallDiffLbl);

        fn.startBlock(bigDiffLbl);
        fn.emitTerminator("br label %" + alignDoneLbl);

        fn.startBlock(smallDiffLbl);
        String diffGt0 = fn.nextTemp("dgt0");
        String d128 = fn.nextTemp("d128");
        String qSh = fn.nextTemp("qsh");
        String dm0 = fn.nextTemp("dm0");
        String dMask = fn.nextTemp("dmask");
        String dLost = fn.nextTemp("dlost");
        String dHasSt = fn.nextTemp("dhst");
        String dSt = fn.nextTemp("dst");
        String mLoSh = fn.nextTemp("mlosh");
        String mLoSmall = fn.nextTemp("mlosm");
        fn.emit(diffGt0 + " = icmp sgt i32 " + diff + ", 0");
        fn.emit(d128 + " = zext i32 " + diff + " to i128");
        fn.emit(qSh + " = lshr i128 " + mLo + ", " + d128);
        fn.emit(dm0 + " = shl i128 1, " + d128);
        fn.emit(dMask + " = sub i128 " + dm0 + ", 1");
        fn.emit(dLost + " = and i128 " + mLo + ", " + dMask);
        fn.emit(dHasSt + " = icmp ne i128 " + dLost + ", 0");
        fn.emit(dSt + " = zext i1 " + dHasSt + " to i128");
        fn.emit(mLoSh + " = or i128 " + qSh + ", " + dSt);
        fn.emit(mLoSmall + " = select i1 " + diffGt0 + ", i128 " + mLoSh + ", i128 " + mLo);
        fn.emitTerminator("br label %" + alignDoneLbl);

        fn.startBlock(alignDoneLbl);
        String mLoAl = fn.nextTemp("mloal");
        String isSameSign = fn.nextTemp("sames");
        fn.emit(mLoAl + " = phi i128 [ 1, %" + bigDiffLbl + " ], [ " + mLoSmall + ", %" + smallDiffLbl + " ]");
        fn.emit(isSameSign + " = icmp eq i1 " + sHi + ", " + sLo);
        fn.emitTerminator("br i1 " + isSameSign + ", label %" + sameSignLbl + ", label %" + diffSignLbl);

        fn.startBlock(sameSignLbl);
        String sumSig = fn.nextTemp("ssig");
        String sumRes = fn.nextTemp("sres");
        fn.emit(sumSig + " = add i128 " + mHi + ", " + mLoAl);
        fn.emit(sumRes + " = call fp128 @" + F128_PACK_ROUND_FN + "(i1 " + sHi + ", i32 " + uHi + ", i128 " + sumSig + ")");
        fn.emitTerminator("ret fp128 " + sumRes);

        fn.startBlock(diffSignLbl);
        String diffSig = fn.nextTemp("dsig");
        String isCancel = fn.nextTemp("canc");
        String finSign = fn.nextTemp("fsgn");
        String diffRes = fn.nextTemp("dres");
        fn.emit(diffSig + " = sub i128 " + mHi + ", " + mLoAl);
        fn.emit(isCancel + " = icmp eq i128 " + diffSig + ", 0");
        fn.emit(finSign + " = select i1 " + isCancel + ", i1 false, i1 " + sHi);
        fn.emit(diffRes + " = call fp128 @" + F128_PACK_ROUND_FN + "(i1 " + finSign + ", i32 " + uHi + ", i128 " + diffSig + ")");
        fn.emitTerminator("ret fp128 " + diffRes);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary128 subtraction without {@code __subtf3}.
     */
    void emitF128SubHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_SUB_FN + "(fp128 %a, fp128 %b) inlinehint"
        );
        String negB = fn.nextTemp("negb");
        String res = fn.nextTemp("res");
        fn.emit(negB + " = fneg fp128 %b");
        fn.emit(res + " = call fp128 @" + F128_ADD_FN + "(fp128 %a, fp128 " + negB + ")");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }

    private void emitNormalizeF128Operand(
            FunctionBuilder fn,
            String exp32,
            String frac128,
            String prefix,
            String[] outSig,
            String[] outUnbExp
    ) {
        String impOne = "5192296858534827628530496329220096";
        String isSub = fn.nextTemp(prefix + ".sub");
        String subLbl = fn.nextLabel(prefix + ".subb");
        String normLbl = fn.nextLabel(prefix + ".normb");
        String doneLbl = fn.nextLabel(prefix + ".done");

        fn.emit(isSub + " = icmp eq i32 " + exp32 + ", 0");
        fn.emitTerminator("br i1 " + isSub + ", label %" + subLbl + ", label %" + normLbl);

        fn.startBlock(subLbl);
        String lz = emitCtlz128Via64(fn, frac128);
        String sh32 = fn.nextTemp(prefix + ".sh32");
        String sh128 = fn.nextTemp(prefix + ".sh128");
        String mSub = fn.nextTemp(prefix + ".msub");
        String uSub = fn.nextTemp(prefix + ".usub");
        fn.emit(sh32 + " = sub i32 " + lz + ", 15");
        fn.emit(sh128 + " = zext i32 " + sh32 + " to i128");
        fn.emit(mSub + " = shl i128 " + frac128 + ", " + sh128);
        fn.emit(uSub + " = sub i32 -16382, " + sh32);
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(normLbl);
        String mNorm = fn.nextTemp(prefix + ".mnorm");
        String uNorm = fn.nextTemp(prefix + ".unorm");
        fn.emit(mNorm + " = or i128 " + frac128 + ", " + impOne);
        fn.emit(uNorm + " = sub i32 " + exp32 + ", 16383");
        fn.emitTerminator("br label %" + doneLbl);

        fn.startBlock(doneLbl);
        outSig[0] = fn.nextTemp(prefix + ".m");
        outUnbExp[0] = fn.nextTemp(prefix + ".u");
        fn.emit(outSig[0] + " = phi i128 [ " + mSub + ", %" + subLbl + " ], [ " + mNorm + ", %" + normLbl + " ]");
        fn.emit(outUnbExp[0] + " = phi i32 [ " + uSub + ", %" + subLbl + " ], [ " + uNorm + ", %" + normLbl + " ]");
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary128 multiplication without {@code __multf3}.
     */
    void emitF128MulHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_MUL_FN + "(fp128 %a, fp128 %b)"
        );
        String absMask  = "170141183460469231731687303715884105727";
        String infBits  = "170135991163610696904058773219554885632";
        String fracMask = "5192296858534827628530496329220095";
        String mask64   = "18446744073709551615";
        String mask109  = "649037107316853453566312041152511";
        String qNanHex  = "0xL00000000000000007FFF800000000000";

        String ab = fn.nextTemp("ab");
        String bb = fn.nextTemp("bb");
        String sa = fn.nextTemp("sa");
        String sb = fn.nextTemp("sb");
        String sign = fn.nextTemp("sgn");
        String aAbs = fn.nextTemp("aabs");
        String bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan");
        String bNan = fn.nextTemp("bnan");
        String anyNan = fn.nextTemp("anynan");

        String nanLbl = fn.nextLabel("fmul.nan");
        String chkInfLbl = fn.nextLabel("fmul.chkinf");
        String infLbl = fn.nextLabel("fmul.inf");
        String chkZeroLbl = fn.nextLabel("fmul.chkz");
        String zeroLbl = fn.nextLabel("fmul.zero");
        String finLbl = fn.nextLabel("fmul.fin");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(sa + " = icmp slt i128 " + ab + ", 0");
        fn.emit(sb + " = icmp slt i128 " + bb + ", 0");
        fn.emit(sign + " = xor i1 " + sa + ", " + sb);
        fn.emit(aAbs + " = and i128 " + ab + ", " + absMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + absMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(anyNan + " = or i1 " + aNan + ", " + bNan);
        fn.emitTerminator("br i1 " + anyNan + ", label %" + nanLbl + ", label %" + chkInfLbl);

        fn.startBlock(nanLbl);
        fn.emitTerminator("ret fp128 " + qNanHex);

        fn.startBlock(chkInfLbl);
        String aInf = fn.nextTemp("ainf");
        String bInf = fn.nextTemp("binf");
        String anyInf = fn.nextTemp("anyinf");
        String aZ = fn.nextTemp("az");
        String bZ = fn.nextTemp("bz");
        String anyZ = fn.nextTemp("anyz");
        fn.emit(aInf + " = icmp eq i128 " + aAbs + ", " + infBits);
        fn.emit(bInf + " = icmp eq i128 " + bAbs + ", " + infBits);
        fn.emit(anyInf + " = or i1 " + aInf + ", " + bInf);
        fn.emit(aZ + " = icmp eq i128 " + aAbs + ", 0");
        fn.emit(bZ + " = icmp eq i128 " + bAbs + ", 0");
        fn.emit(anyZ + " = or i1 " + aZ + ", " + bZ);
        fn.emitTerminator("br i1 " + anyInf + ", label %" + infLbl + ", label %" + chkZeroLbl);

        fn.startBlock(infLbl);
        String infPack = emitPackSignedInf(fn, sign);
        String infRes = fn.nextTemp("infres");
        fn.emit(infRes + " = select i1 " + anyZ + ", fp128 " + qNanHex + ", fp128 " + infPack);
        fn.emitTerminator("ret fp128 " + infRes);

        fn.startBlock(chkZeroLbl);
        fn.emitTerminator("br i1 " + anyZ + ", label %" + zeroLbl + ", label %" + finLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret fp128 " + emitPackSignedZero(fn, sign));

        fn.startBlock(finLbl);
        String eaSh = fn.nextTemp("eash"), eaAnd = fn.nextTemp("eaand"), ea = fn.nextTemp("ea"), fa = fn.nextTemp("fa");
        String ebSh = fn.nextTemp("ebsh"), ebAnd = fn.nextTemp("eband"), eb = fn.nextTemp("eb"), fb = fn.nextTemp("fb");
        fn.emit(eaSh + " = lshr i128 " + ab + ", 112");
        fn.emit(eaAnd + " = and i128 " + eaSh + ", 32767");
        fn.emit(ea + " = trunc i128 " + eaAnd + " to i32");
        fn.emit(fa + " = and i128 " + ab + ", " + fracMask);
        fn.emit(ebSh + " = lshr i128 " + bb + ", 112");
        fn.emit(ebAnd + " = and i128 " + ebSh + ", 32767");
        fn.emit(eb + " = trunc i128 " + ebAnd + " to i32");
        fn.emit(fb + " = and i128 " + bb + ", " + fracMask);

        String[] ma = new String[1], ua = new String[1];
        String[] mb = new String[1], ub = new String[1];
        emitNormalizeF128Operand(fn, ea, fa, "ma", ma, ua);
        emitNormalizeF128Operand(fn, eb, fb, "mb", mb, ub);

        String aLo = fn.nextTemp("alo"), aHi = fn.nextTemp("ahi");
        String bLo = fn.nextTemp("blo"), bHi = fn.nextTemp("bhi");
        String p0 = fn.nextTemp("p0"), p1 = fn.nextTemp("p1"), p2 = fn.nextTemp("p2"), p3 = fn.nextTemp("p3");
        String p0Hi = fn.nextTemp("p0hi"), p1Lo = fn.nextTemp("p1lo"), p2Lo = fn.nextTemp("p2lo");
        String mid1 = fn.nextTemp("mid1"), mid = fn.nextTemp("mid");
        String p0Lo = fn.nextTemp("p0lo"), midLo = fn.nextTemp("midlo"), midLoSh = fn.nextTemp("midlosh"), lo128 = fn.nextTemp("lo128");
        String p1Hi = fn.nextTemp("p1hi"), p2Hi = fn.nextTemp("p2hi"), midHi = fn.nextTemp("midhi");
        String h1 = fn.nextTemp("h1"), h2 = fn.nextTemp("h2"), hi128 = fn.nextTemp("hi128");
        String hiSh = fn.nextTemp("hish"), loSh = fn.nextTemp("losh"), sigRaw = fn.nextTemp("sigr");
        String loRem = fn.nextTemp("lorem"), hasSt = fn.nextTemp("hst"), st128 = fn.nextTemp("st128"), sig = fn.nextTemp("sig");
        String exp = fn.nextTemp("exp"), res = fn.nextTemp("res");

        fn.emit(aLo + " = and i128 " + ma[0] + ", " + mask64);
        fn.emit(aHi + " = lshr i128 " + ma[0] + ", 64");
        fn.emit(bLo + " = and i128 " + mb[0] + ", " + mask64);
        fn.emit(bHi + " = lshr i128 " + mb[0] + ", 64");
        fn.emit(p0 + " = mul i128 " + aLo + ", " + bLo);
        fn.emit(p1 + " = mul i128 " + aLo + ", " + bHi);
        fn.emit(p2 + " = mul i128 " + aHi + ", " + bLo);
        fn.emit(p3 + " = mul i128 " + aHi + ", " + bHi);

        fn.emit(p0Hi + " = lshr i128 " + p0 + ", 64");
        fn.emit(p1Lo + " = and i128 " + p1 + ", " + mask64);
        fn.emit(p2Lo + " = and i128 " + p2 + ", " + mask64);
        fn.emit(mid1 + " = add i128 " + p0Hi + ", " + p1Lo);
        fn.emit(mid + " = add i128 " + mid1 + ", " + p2Lo);

        fn.emit(p0Lo + " = and i128 " + p0 + ", " + mask64);
        fn.emit(midLo + " = and i128 " + mid + ", " + mask64);
        fn.emit(midLoSh + " = shl i128 " + midLo + ", 64");
        fn.emit(lo128 + " = or i128 " + p0Lo + ", " + midLoSh);

        fn.emit(p1Hi + " = lshr i128 " + p1 + ", 64");
        fn.emit(p2Hi + " = lshr i128 " + p2 + ", 64");
        fn.emit(midHi + " = lshr i128 " + mid + ", 64");
        fn.emit(h1 + " = add i128 " + p3 + ", " + p1Hi);
        fn.emit(h2 + " = add i128 " + h1 + ", " + p2Hi);
        fn.emit(hi128 + " = add i128 " + h2 + ", " + midHi);

        fn.emit(hiSh + " = shl i128 " + hi128 + ", 19");
        fn.emit(loSh + " = lshr i128 " + lo128 + ", 109");
        fn.emit(sigRaw + " = or i128 " + hiSh + ", " + loSh);
        fn.emit(loRem + " = and i128 " + lo128 + ", " + mask109);
        fn.emit(hasSt + " = icmp ne i128 " + loRem + ", 0");
        fn.emit(st128 + " = zext i1 " + hasSt + " to i128");
        fn.emit(sig + " = or i128 " + sigRaw + ", " + st128);
        fn.emit(exp + " = add i32 " + ua[0] + ", " + ub[0]);
        fn.emit(res + " = call fp128 @" + F128_PACK_ROUND_FN + "(i1 " + sign + ", i32 " + exp + ", i128 " + sig + ")");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary128 division without {@code __divtf3}.
     */
    void emitF128DivHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_DIV_FN + "(fp128 %a, fp128 %b)"
        );
        String absMask  = "170141183460469231731687303715884105727";
        String infBits  = "170135991163610696904058773219554885632";
        String fracMask = "5192296858534827628530496329220095";
        String qNanHex  = "0xL00000000000000007FFF800000000000";

        String ab = fn.nextTemp("ab"), bb = fn.nextTemp("bb");
        String sa = fn.nextTemp("sa"), sb = fn.nextTemp("sb"), sign = fn.nextTemp("sgn");
        String aAbs = fn.nextTemp("aabs"), bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan"), bNan = fn.nextTemp("bnan"), anyNan = fn.nextTemp("anynan");

        String nanLbl = fn.nextLabel("fdiv.nan");
        String chkAInfLbl = fn.nextLabel("fdiv.chkainf");
        String aInfLbl = fn.nextLabel("fdiv.ainf");
        String chkBInfLbl = fn.nextLabel("fdiv.chkbinf");
        String chkBZLbl = fn.nextLabel("fdiv.chkbz");
        String bZLbl = fn.nextLabel("fdiv.bz");
        String chkAZLbl = fn.nextLabel("fdiv.chkaz");
        String zeroLbl = fn.nextLabel("fdiv.zero");
        String finLbl = fn.nextLabel("fdiv.fin");
        String loopLbl = fn.nextLabel("fdiv.loop");
        String doneLbl = fn.nextLabel("fdiv.done");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(sa + " = icmp slt i128 " + ab + ", 0");
        fn.emit(sb + " = icmp slt i128 " + bb + ", 0");
        fn.emit(sign + " = xor i1 " + sa + ", " + sb);
        fn.emit(aAbs + " = and i128 " + ab + ", " + absMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + absMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(anyNan + " = or i1 " + aNan + ", " + bNan);
        fn.emitTerminator("br i1 " + anyNan + ", label %" + nanLbl + ", label %" + chkAInfLbl);

        fn.startBlock(nanLbl);
        fn.emitTerminator("ret fp128 " + qNanHex);

        fn.startBlock(chkAInfLbl);
        String aInf = fn.nextTemp("ainf"), bInf = fn.nextTemp("binf");
        fn.emit(aInf + " = icmp eq i128 " + aAbs + ", " + infBits);
        fn.emit(bInf + " = icmp eq i128 " + bAbs + ", " + infBits);
        fn.emitTerminator("br i1 " + aInf + ", label %" + aInfLbl + ", label %" + chkBInfLbl);

        fn.startBlock(aInfLbl);
        String infA = emitPackSignedInf(fn, sign);
        String aInfRes = fn.nextTemp("ainfres");
        fn.emit(aInfRes + " = select i1 " + bInf + ", fp128 " + qNanHex + ", fp128 " + infA);
        fn.emitTerminator("ret fp128 " + aInfRes);

        fn.startBlock(chkBInfLbl);
        fn.emitTerminator("br i1 " + bInf + ", label %" + zeroLbl + ", label %" + chkBZLbl);

        fn.startBlock(chkBZLbl);
        String aZ = fn.nextTemp("az"), bZ = fn.nextTemp("bz");
        fn.emit(aZ + " = icmp eq i128 " + aAbs + ", 0");
        fn.emit(bZ + " = icmp eq i128 " + bAbs + ", 0");
        fn.emitTerminator("br i1 " + bZ + ", label %" + bZLbl + ", label %" + chkAZLbl);

        fn.startBlock(bZLbl);
        String infBZ = emitPackSignedInf(fn, sign);
        String bZRes = fn.nextTemp("bzres");
        fn.emit(bZRes + " = select i1 " + aZ + ", fp128 " + qNanHex + ", fp128 " + infBZ);
        fn.emitTerminator("ret fp128 " + bZRes);

        fn.startBlock(chkAZLbl);
        fn.emitTerminator("br i1 " + aZ + ", label %" + zeroLbl + ", label %" + finLbl);

        fn.startBlock(zeroLbl);
        fn.emitTerminator("ret fp128 " + emitPackSignedZero(fn, sign));

        fn.startBlock(finLbl);
        String eaSh = fn.nextTemp("eash"), eaAnd = fn.nextTemp("eaand"), ea = fn.nextTemp("ea"), fa = fn.nextTemp("fa");
        String ebSh = fn.nextTemp("ebsh"), ebAnd = fn.nextTemp("eband"), eb = fn.nextTemp("eb"), fb = fn.nextTemp("fb");
        fn.emit(eaSh + " = lshr i128 " + ab + ", 112");
        fn.emit(eaAnd + " = and i128 " + eaSh + ", 32767");
        fn.emit(ea + " = trunc i128 " + eaAnd + " to i32");
        fn.emit(fa + " = and i128 " + ab + ", " + fracMask);
        fn.emit(ebSh + " = lshr i128 " + bb + ", 112");
        fn.emit(ebAnd + " = and i128 " + ebSh + ", 32767");
        fn.emit(eb + " = trunc i128 " + ebAnd + " to i32");
        fn.emit(fb + " = and i128 " + bb + ", " + fracMask);

        String[] ma = new String[1], ua = new String[1];
        String[] mb = new String[1], ub = new String[1];
        emitNormalizeF128Operand(fn, ea, fa, "da", ma, ua);
        emitNormalizeF128Operand(fn, eb, fb, "db", mb, ub);
        String preLoopBlock = fn.currentBlock();

        String rawExp = fn.nextTemp("rexp");
        String lt = fn.nextTemp("lt");
        String maSh = fn.nextTemp("mash");
        String initRem = fn.nextTemp("irem");
        String expM1 = fn.nextTemp("expm1");
        String initExp = fn.nextTemp("iexp");
        fn.emit(rawExp + " = sub i32 " + ua[0] + ", " + ub[0]);
        fn.emit(lt + " = icmp ult i128 " + ma[0] + ", " + mb[0]);
        fn.emit(maSh + " = shl i128 " + ma[0] + ", 1");
        fn.emit(initRem + " = select i1 " + lt + ", i128 " + maSh + ", i128 " + ma[0]);
        fn.emit(expM1 + " = sub i32 " + rawExp + ", 1");
        fn.emit(initExp + " = select i1 " + lt + ", i32 " + expM1 + ", i32 " + rawExp);
        fn.emitTerminator("br label %" + loopLbl);

        fn.startBlock(loopLbl);
        String idx = fn.nextTemp("i");
        String rem = fn.nextTemp("rem");
        String quot = fn.nextTemp("quot");
        String qSh = fn.nextTemp("qsh");
        String ge = fn.nextTemp("ge");
        String remSub = fn.nextTemp("rsub");
        String remCur = fn.nextTemp("rcur");
        String qBit = fn.nextTemp("qbit");
        String qNext = fn.nextTemp("qnxt");
        String remNext = fn.nextTemp("rnxt");
        String idxNext = fn.nextTemp("inxt");
        String more = fn.nextTemp("more");
        fn.emit(idx + " = phi i32 [ 0, %" + preLoopBlock + " ], [ " + idxNext + ", %" + loopLbl + " ]");
        fn.emit(rem + " = phi i128 [ " + initRem + ", %" + preLoopBlock + " ], [ " + remNext + ", %" + loopLbl + " ]");
        fn.emit(quot + " = phi i128 [ 0, %" + preLoopBlock + " ], [ " + qNext + ", %" + loopLbl + " ]");
        fn.emit(qSh + " = shl i128 " + quot + ", 1");
        fn.emit(ge + " = icmp uge i128 " + rem + ", " + mb[0]);
        fn.emit(remSub + " = sub i128 " + rem + ", " + mb[0]);
        fn.emit(remCur + " = select i1 " + ge + ", i128 " + remSub + ", i128 " + rem);
        fn.emit(qBit + " = zext i1 " + ge + " to i128");
        fn.emit(qNext + " = or i128 " + qSh + ", " + qBit);
        fn.emit(remNext + " = shl i128 " + remCur + ", 1");
        fn.emit(idxNext + " = add i32 " + idx + ", 1");
        fn.emit(more + " = icmp slt i32 " + idxNext + ", 115");
        fn.emitTerminator("br i1 " + more + ", label %" + loopLbl + ", label %" + doneLbl);

        fn.startBlock(doneLbl);
        String qShift1 = fn.nextTemp("qsh1");
        String hasRem = fn.nextTemp("hrem");
        String st = fn.nextTemp("st");
        String sig116 = fn.nextTemp("sig116");
        String res = fn.nextTemp("res");
        fn.emit(qShift1 + " = shl i128 " + qNext + ", 1");
        fn.emit(hasRem + " = icmp ne i128 " + remNext + ", 0");
        fn.emit(st + " = zext i1 " + hasRem + " to i128");
        fn.emit(sig116 + " = or i128 " + qShift1 + ", " + st);
        fn.emit(res + " = call fp128 @" + F128_PACK_ROUND_FN + "(i1 " + sign + ", i32 " + initExp + ", i128 " + sig116 + ")");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }

    /**
     * Exact pure-LLVM-IR IEEE 754 binary128 remainder ({@code fmodl} / {@code frem}) without external libcalls.
     */
    void emitF128RemHelper() {
        FunctionBuilder fn = new FunctionBuilder(
                "define internal fp128 @" + F128_REM_FN + "(fp128 %a, fp128 %b)"
        );
        String absMask  = "170141183460469231731687303715884105727";
        String infBits  = "170135991163610696904058773219554885632";
        String fracMask = "5192296858534827628530496329220095";
        String qNanHex  = "0xL00000000000000007FFF800000000000";

        String ab = fn.nextTemp("ab"), bb = fn.nextTemp("bb");
        String sa = fn.nextTemp("sa");
        String aAbs = fn.nextTemp("aabs"), bAbs = fn.nextTemp("babs");
        String aNan = fn.nextTemp("anan"), bNan = fn.nextTemp("bnan");
        String aInf = fn.nextTemp("ainf"), bZ = fn.nextTemp("bz");
        String bad1 = fn.nextTemp("bad1"), bad2 = fn.nextTemp("bad2"), isBad = fn.nextTemp("isbad");

        String nanLbl = fn.nextLabel("frem.nan");
        String chkPassLbl = fn.nextLabel("frem.chkpass");
        String retALbl = fn.nextLabel("frem.reta");
        String chkEqLbl = fn.nextLabel("frem.chkeq");
        String retZeroLbl = fn.nextLabel("frem.retz");
        String finLbl = fn.nextLabel("frem.fin");
        String loopLbl = fn.nextLabel("frem.loop");
        String afterLoopLbl = fn.nextLabel("frem.after");

        fn.emit(ab + " = bitcast fp128 %a to i128");
        fn.emit(bb + " = bitcast fp128 %b to i128");
        fn.emit(sa + " = icmp slt i128 " + ab + ", 0");
        fn.emit(aAbs + " = and i128 " + ab + ", " + absMask);
        fn.emit(bAbs + " = and i128 " + bb + ", " + absMask);
        fn.emit(aNan + " = icmp ugt i128 " + aAbs + ", " + infBits);
        fn.emit(bNan + " = icmp ugt i128 " + bAbs + ", " + infBits);
        fn.emit(aInf + " = icmp eq i128 " + aAbs + ", " + infBits);
        fn.emit(bZ + " = icmp eq i128 " + bAbs + ", 0");
        fn.emit(bad1 + " = or i1 " + aNan + ", " + bNan);
        fn.emit(bad2 + " = or i1 " + aInf + ", " + bZ);
        fn.emit(isBad + " = or i1 " + bad1 + ", " + bad2);
        fn.emitTerminator("br i1 " + isBad + ", label %" + nanLbl + ", label %" + chkPassLbl);

        fn.startBlock(nanLbl);
        fn.emitTerminator("ret fp128 " + qNanHex);

        fn.startBlock(chkPassLbl);
        String bInf = fn.nextTemp("binf"), aZ = fn.nextTemp("az"), aLtB = fn.nextTemp("altb");
        String p1 = fn.nextTemp("p1"), passA = fn.nextTemp("passa");
        fn.emit(bInf + " = icmp eq i128 " + bAbs + ", " + infBits);
        fn.emit(aZ + " = icmp eq i128 " + aAbs + ", 0");
        fn.emit(aLtB + " = icmp ult i128 " + aAbs + ", " + bAbs);
        fn.emit(p1 + " = or i1 " + bInf + ", " + aZ);
        fn.emit(passA + " = or i1 " + p1 + ", " + aLtB);
        fn.emitTerminator("br i1 " + passA + ", label %" + retALbl + ", label %" + chkEqLbl);

        fn.startBlock(retALbl);
        fn.emitTerminator("ret fp128 %a");

        fn.startBlock(chkEqLbl);
        String aEqB = fn.nextTemp("aeqb");
        fn.emit(aEqB + " = icmp eq i128 " + aAbs + ", " + bAbs);
        fn.emitTerminator("br i1 " + aEqB + ", label %" + retZeroLbl + ", label %" + finLbl);

        fn.startBlock(retZeroLbl);
        fn.emitTerminator("ret fp128 " + emitPackSignedZero(fn, sa));

        fn.startBlock(finLbl);
        String eaSh = fn.nextTemp("eash"), eaAnd = fn.nextTemp("eaand"), ea = fn.nextTemp("ea"), fa = fn.nextTemp("fa");
        String ebSh = fn.nextTemp("ebsh"), ebAnd = fn.nextTemp("eband"), eb = fn.nextTemp("eb"), fb = fn.nextTemp("fb");
        fn.emit(eaSh + " = lshr i128 " + ab + ", 112");
        fn.emit(eaAnd + " = and i128 " + eaSh + ", 32767");
        fn.emit(ea + " = trunc i128 " + eaAnd + " to i32");
        fn.emit(fa + " = and i128 " + ab + ", " + fracMask);
        fn.emit(ebSh + " = lshr i128 " + bb + ", 112");
        fn.emit(ebAnd + " = and i128 " + ebSh + ", 32767");
        fn.emit(eb + " = trunc i128 " + ebAnd + " to i32");
        fn.emit(fb + " = and i128 " + bb + ", " + fracMask);

        String[] ma = new String[1], ua = new String[1];
        String[] mb = new String[1], ub = new String[1];
        emitNormalizeF128Operand(fn, ea, fa, "ra", ma, ua);
        emitNormalizeF128Operand(fn, eb, fb, "rb", mb, ub);
        String preLoopBlock = fn.currentBlock();

        String diff0 = fn.nextTemp("d0");
        String needLoop = fn.nextTemp("nloop");
        fn.emit(diff0 + " = sub i32 " + ua[0] + ", " + ub[0]);
        fn.emit(needLoop + " = icmp sgt i32 " + diff0 + ", 0");
        fn.emitTerminator("br i1 " + needLoop + ", label %" + loopLbl + ", label %" + afterLoopLbl);

        fn.startBlock(loopLbl);
        String rem = fn.nextTemp("rem");
        String d = fn.nextTemp("d");
        String ge = fn.nextTemp("ge");
        String rSub = fn.nextTemp("rsub");
        String rCur = fn.nextTemp("rcur");
        String rSh = fn.nextTemp("rsh");
        String dNext = fn.nextTemp("dnxt");
        String cont = fn.nextTemp("cont");
        fn.emit(rem + " = phi i128 [ " + ma[0] + ", %" + preLoopBlock + " ], [ " + rSh + ", %" + loopLbl + " ]");
        fn.emit(d + " = phi i32 [ " + diff0 + ", %" + preLoopBlock + " ], [ " + dNext + ", %" + loopLbl + " ]");
        fn.emit(ge + " = icmp uge i128 " + rem + ", " + mb[0]);
        fn.emit(rSub + " = sub i128 " + rem + ", " + mb[0]);
        fn.emit(rCur + " = select i1 " + ge + ", i128 " + rSub + ", i128 " + rem);
        fn.emit(rSh + " = shl i128 " + rCur + ", 1");
        fn.emit(dNext + " = sub i32 " + d + ", 1");
        fn.emit(cont + " = icmp sgt i32 " + dNext + ", 0");
        fn.emitTerminator("br i1 " + cont + ", label %" + loopLbl + ", label %" + afterLoopLbl);

        fn.startBlock(afterLoopLbl);
        String remPhi = fn.nextTemp("rphi");
        String geF = fn.nextTemp("gef");
        String rSubF = fn.nextTemp("rsubf");
        String remFin = fn.nextTemp("rfin");
        String sig3 = fn.nextTemp("sig3");
        String res = fn.nextTemp("res");
        fn.emit(remPhi + " = phi i128 [ " + ma[0] + ", %" + preLoopBlock + " ], [ " + rSh + ", %" + loopLbl + " ]");
        fn.emit(geF + " = icmp uge i128 " + remPhi + ", " + mb[0]);
        fn.emit(rSubF + " = sub i128 " + remPhi + ", " + mb[0]);
        fn.emit(remFin + " = select i1 " + geF + ", i128 " + rSubF + ", i128 " + remPhi);
        fn.emit(sig3 + " = shl i128 " + remFin + ", 3");
        fn.emit(res + " = call fp128 @" + F128_PACK_ROUND_FN + "(i1 " + sa + ", i32 " + ub[0] + ", i128 " + sig3 + ")");
        fn.emitTerminator("ret fp128 " + res);
        module.addFunction(fn);
    }


    /**
     * Pure-LLVM-IR IEEE 754 binary64 ({@code double}) -> binary16 ({@code half}) conversion
     * with exact round-to-nearest-even (eliminates external {@code __truncdfhf2}/{@code __truncsfhf2} libcalls).
     */
    void emitF64ToF16Helper() {
        FunctionBuilder fn = new FunctionBuilder("define internal half @" + F64_TO_F16_FN + "(double %x)");
        fn.emit("%bits = bitcast double %x to i64");
        fn.emit("%sign64 = lshr i64 %bits, 48");
        fn.emit("%sign = and i64 %sign64, 32768");
        fn.emit("%expSh = lshr i64 %bits, 52");
        fn.emit("%exp = and i64 %expSh, 2047");
        fn.emit("%frac = and i64 %bits, 4503599627370495");

        fn.emit("%isSpec = icmp eq i64 %exp, 2047");
        fn.emitTerminator("br i1 %isSpec, label %spec, label %not_spec");

        fn.startBlock("spec");
        fn.emit("%isInf = icmp eq i64 %frac, 0");
        fn.emit("%nanPay = lshr i64 %frac, 42");
        fn.emit("%nanPayM = and i64 %nanPay, 1023");
        fn.emit("%nanBits = or i64 %nanPayM, 32256");
        fn.emit("%specBody = select i1 %isInf, i64 31744, i64 %nanBits");
        fn.emit("%specAll = or i64 %sign, %specBody");
        fn.emit("%spec16 = trunc i64 %specAll to i16");
        fn.emit("%specH = bitcast i16 %spec16 to half");
        fn.emitTerminator("ret half %specH");

        fn.startBlock("not_spec");
        fn.emit("%uexp = sub nsw i64 %exp, 1023");
        fn.emit("%isOvf = icmp sgt i64 %uexp, 15");
        fn.emitTerminator("br i1 %isOvf, label %ret_inf, label %check_norm");

        fn.startBlock("ret_inf");
        fn.emit("%infAll = or i64 %sign, 31744");
        fn.emit("%inf16 = trunc i64 %infAll to i16");
        fn.emit("%infH = bitcast i16 %inf16 to half");
        fn.emitTerminator("ret half %infH");

        fn.startBlock("check_norm");
        fn.emit("%isNorm = icmp sge i64 %uexp, -14");
        fn.emitTerminator("br i1 %isNorm, label %norm, label %check_sub");

        fn.startBlock("norm");
        fn.emit("%hexp = add i64 %uexp, 15");
        fn.emit("%hexpSh = shl i64 %hexp, 10");
        fn.emit("%mant = lshr i64 %frac, 42");
        fn.emit("%rem = and i64 %frac, 4398046511103");
        fn.emit("%gtHalf = icmp ugt i64 %rem, 2199023255552");
        fn.emit("%eqHalf = icmp eq i64 %rem, 2199023255552");
        fn.emit("%lsb = and i64 %mant, 1");
        fn.emit("%isOdd = icmp ne i64 %lsb, 0");
        fn.emit("%tieUp = and i1 %eqHalf, %isOdd");
        fn.emit("%rndUp = or i1 %gtHalf, %tieUp");
        fn.emit("%rnd = zext i1 %rndUp to i64");
        fn.emit("%raw0 = add i64 %hexpSh, %mant");
        fn.emit("%raw1 = add i64 %raw0, %rnd");
        fn.emit("%normAll = or i64 %sign, %raw1");
        fn.emit("%norm16 = trunc i64 %normAll to i16");
        fn.emit("%normH = bitcast i16 %norm16 to half");
        fn.emitTerminator("ret half %normH");

        fn.startBlock("check_sub");
        fn.emit("%isSub = icmp sge i64 %uexp, -25");
        fn.emitTerminator("br i1 %isSub, label %sub, label %ret_zero");

        fn.startBlock("sub");
        fn.emit("%sig = or i64 %frac, 4503599627370496");
        fn.emit("%sh = sub i64 28, %uexp");
        fn.emit("%smant = lshr i64 %sig, %sh");
        fn.emit("%shm1 = sub i64 %sh, 1");
        fn.emit("%halfBit = shl i64 1, %shm1");
        fn.emit("%oneSh = shl i64 1, %sh");
        fn.emit("%sMask = sub i64 %oneSh, 1");
        fn.emit("%sRem = and i64 %sig, %sMask");
        fn.emit("%sGt = icmp ugt i64 %sRem, %halfBit");
        fn.emit("%sEq = icmp eq i64 %sRem, %halfBit");
        fn.emit("%sLsb = and i64 %smant, 1");
        fn.emit("%sOdd = icmp ne i64 %sLsb, 0");
        fn.emit("%sTie = and i1 %sEq, %sOdd");
        fn.emit("%sUp = or i1 %sGt, %sTie");
        fn.emit("%sRnd = zext i1 %sUp to i64");
        fn.emit("%sRaw = add i64 %smant, %sRnd");
        fn.emit("%subAll = or i64 %sign, %sRaw");
        fn.emit("%sub16 = trunc i64 %subAll to i16");
        fn.emit("%subH = bitcast i16 %sub16 to half");
        fn.emitTerminator("ret half %subH");

        fn.startBlock("ret_zero");
        fn.emit("%z16 = trunc i64 %sign to i16");
        fn.emit("%zH = bitcast i16 %z16 to half");
        fn.emitTerminator("ret half %zH");

        module.addFunction(fn);
    }

    /**
     * Pure-LLVM-IR IEEE 754 binary16 ({@code half}) -> binary32 ({@code float}) conversion
     * (eliminates external {@code __extendhfsf2} libcalls on platforms without F16C).
     */
    void emitF16ToF32Helper() {
        FunctionBuilder fn = new FunctionBuilder("define internal float @" + F16_TO_F32_FN + "(half %x)");
        fn.emit("%b16 = bitcast half %x to i16");
        fn.emit("%b = zext i16 %b16 to i32");
        fn.emit("%sign0 = and i32 %b, 32768");
        fn.emit("%sign = shl i32 %sign0, 16");
        fn.emit("%exp0 = lshr i32 %b, 10");
        fn.emit("%exp = and i32 %exp0, 31");
        fn.emit("%frac = and i32 %b, 1023");

        fn.emit("%isZeroExp = icmp eq i32 %exp, 0");
        fn.emitTerminator("br i1 %isZeroExp, label %zero_or_sub, label %check_spec");

        fn.startBlock("zero_or_sub");
        fn.emit("%isZero = icmp eq i32 %frac, 0");
        fn.emitTerminator("br i1 %isZero, label %ret_zero, label %sub_loop");

        fn.startBlock("ret_zero");
        fn.emit("%zf = bitcast i32 %sign to float");
        fn.emitTerminator("ret float %zf");

        fn.startBlock("sub_loop");
        fn.emit("%fcur = phi i32 [ %frac, %zero_or_sub ], [ %fnext, %sub_step ]");
        fn.emit("%ecur = phi i32 [ 113, %zero_or_sub ], [ %enext, %sub_step ]");
        fn.emit("%hasLead = and i32 %fcur, 1024");
        fn.emit("%done = icmp ne i32 %hasLead, 0");
        fn.emitTerminator("br i1 %done, label %sub_done, label %sub_step");

        fn.startBlock("sub_step");
        fn.emit("%fnext = shl i32 %fcur, 1");
        fn.emit("%enext = sub i32 %ecur, 1");
        fn.emitTerminator("br label %sub_loop");

        fn.startBlock("sub_done");
        fn.emit("%ftrim = and i32 %fcur, 1023");
        fn.emit("%esub = shl i32 %ecur, 23");
        fn.emit("%fsub = shl i32 %ftrim, 13");
        fn.emit("%sub0 = or i32 %sign, %esub");
        fn.emit("%subAll = or i32 %sub0, %fsub");
        fn.emit("%subF = bitcast i32 %subAll to float");
        fn.emitTerminator("ret float %subF");

        fn.startBlock("check_spec");
        fn.emit("%isSpec = icmp eq i32 %exp, 31");
        fn.emitTerminator("br i1 %isSpec, label %spec, label %norm");

        fn.startBlock("spec");
        fn.emit("%isInf = icmp eq i32 %frac, 0");
        fn.emit("%fpay = shl i32 %frac, 13");
        fn.emit("%nanVal = or i32 %fpay, 2143289344");
        fn.emit("%specBody = select i1 %isInf, i32 2139095040, i32 %nanVal");
        fn.emit("%specAll = or i32 %sign, %specBody");
        fn.emit("%specF = bitcast i32 %specAll to float");
        fn.emitTerminator("ret float %specF");

        fn.startBlock("norm");
        fn.emit("%enorm0 = add i32 %exp, 112");
        fn.emit("%enorm = shl i32 %enorm0, 23");
        fn.emit("%fnorm = shl i32 %frac, 13");
        fn.emit("%norm0 = or i32 %sign, %enorm");
        fn.emit("%normAll = or i32 %norm0, %fnorm");
        fn.emit("%normF = bitcast i32 %normAll to float");
        fn.emitTerminator("ret float %normF");

        module.addFunction(fn);
    }

    /**
     * Pure-LLVM-IR 128-bit unsigned division / remainder with 64-bit native fast path
     * (eliminates external {@code __udivti3}/{@code __umodti3} compiler-rt libcalls on Windows/MSVC).
     */
    void emitI128UdivRemHelper(String fnName, boolean returnRemainder) {
        FunctionBuilder fn = new FunctionBuilder("define internal i128 @" + fnName + "(i128 %n, i128 %d)");
        fn.emit("%isZero = icmp eq i128 %d, 0");
        fn.emitTerminator("br i1 %isZero, label %ret_zero, label %check_fast64");

        fn.startBlock("ret_zero");
        fn.emitTerminator("ret i128 0");

        fn.startBlock("check_fast64");
        fn.emit("%orAll = or i128 %n, %d");
        fn.emit("%hi = lshr i128 %orAll, 64");
        fn.emit("%fits64 = icmp eq i128 %hi, 0");
        fn.emitTerminator("br i1 %fits64, label %fast64, label %check_lt");

        fn.startBlock("fast64");
        fn.emit("%n64 = trunc i128 %n to i64");
        fn.emit("%d64 = trunc i128 %d to i64");
        fn.emit("%r64 = " + (returnRemainder ? "urem" : "udiv") + " i64 %n64, %d64");
        fn.emit("%r128 = zext i64 %r64 to i128");
        fn.emitTerminator("ret i128 %r128");

        fn.startBlock("check_lt");
        fn.emit("%nLtD = icmp ult i128 %n, %d");
        fn.emitTerminator("br i1 %nLtD, label %ret_lt, label %slow_init");

        fn.startBlock("ret_lt");
        fn.emitTerminator("ret i128 " + (returnRemainder ? "%n" : "0"));

        fn.startBlock("slow_init");
        fn.emit("%lzN = call i128 @llvm.ctlz.i128(i128 %n, i1 false)");
        fn.emit("%lzD = call i128 @llvm.ctlz.i128(i128 %d, i1 false)");
        fn.emit("%shift = sub i128 %lzD, %lzN");
        fn.emit("%dSh = shl i128 %d, %shift");
        fn.emit("%iters = add i128 %shift, 1");
        fn.emitTerminator("br label %loop");

        fn.startBlock("loop");
        fn.emit("%rem = phi i128 [ %n, %slow_init ], [ %remNext, %loop_body ]");
        fn.emit("%quo = phi i128 [ 0, %slow_init ], [ %quoNext, %loop_body ]");
        fn.emit("%div = phi i128 [ %dSh, %slow_init ], [ %divNext, %loop_body ]");
        fn.emit("%cnt = phi i128 [ %iters, %slow_init ], [ %cntNext, %loop_body ]");
        fn.emit("%more = icmp ne i128 %cnt, 0");
        fn.emitTerminator("br i1 %more, label %loop_body, label %done");

        fn.startBlock("loop_body");
        fn.emit("%ge = icmp uge i128 %rem, %div");
        fn.emit("%remSub = sub i128 %rem, %div");
        fn.emit("%remNext = select i1 %ge, i128 %remSub, i128 %rem");
        fn.emit("%quoSh = shl i128 %quo, 1");
        fn.emit("%quoBit = zext i1 %ge to i128");
        fn.emit("%quoNext = or i128 %quoSh, %quoBit");
        fn.emit("%divNext = lshr i128 %div, 1");
        fn.emit("%cntNext = sub i128 %cnt, 1");
        fn.emitTerminator("br label %loop");

        fn.startBlock("done");
        fn.emitTerminator("ret i128 " + (returnRemainder ? "%rem" : "%quo"));

        module.declareExtern("llvm.ctlz.i128", "declare i128 @llvm.ctlz.i128(i128, i1 immarg)");
        module.addFunction(fn);
    }

    /** Pure-LLVM-IR 128-bit signed division (eliminates external {@code __divti3}). */
    void emitI128SdivHelper() {
        FunctionBuilder fn = new FunctionBuilder("define internal i128 @" + I128_SDIV_FN + "(i128 %n, i128 %d)");
        fn.emit("%nNeg = icmp slt i128 %n, 0");
        fn.emit("%dNeg = icmp slt i128 %d, 0");
        fn.emit("%nAbs0 = sub i128 0, %n");
        fn.emit("%dAbs0 = sub i128 0, %d");
        fn.emit("%nAbs = select i1 %nNeg, i128 %nAbs0, i128 %n");
        fn.emit("%dAbs = select i1 %dNeg, i128 %dAbs0, i128 %d");
        fn.emit("%qAbs = call i128 @" + I128_UDIV_FN + "(i128 %nAbs, i128 %dAbs)");
        fn.emit("%negRes = xor i1 %nNeg, %dNeg");
        fn.emit("%qNeg = sub i128 0, %qAbs");
        fn.emit("%res = select i1 %negRes, i128 %qNeg, i128 %qAbs");
        fn.emitTerminator("ret i128 %res");
        module.addFunction(fn);
    }

    /** Pure-LLVM-IR 128-bit signed remainder (eliminates external {@code __modti3}). */
    void emitI128SremHelper() {
        FunctionBuilder fn = new FunctionBuilder("define internal i128 @" + I128_SREM_FN + "(i128 %n, i128 %d)");
        fn.emit("%nNeg = icmp slt i128 %n, 0");
        fn.emit("%dNeg = icmp slt i128 %d, 0");
        fn.emit("%nAbs0 = sub i128 0, %n");
        fn.emit("%dAbs0 = sub i128 0, %d");
        fn.emit("%nAbs = select i1 %nNeg, i128 %nAbs0, i128 %n");
        fn.emit("%dAbs = select i1 %dNeg, i128 %dAbs0, i128 %d");
        fn.emit("%rAbs = call i128 @" + I128_UREM_FN + "(i128 %nAbs, i128 %dAbs)");
        fn.emit("%rNeg = sub i128 0, %rAbs");
        fn.emit("%res = select i1 %nNeg, i128 %rNeg, i128 %rAbs");
        fn.emitTerminator("ret i128 %res");
        module.addFunction(fn);
    }
}
