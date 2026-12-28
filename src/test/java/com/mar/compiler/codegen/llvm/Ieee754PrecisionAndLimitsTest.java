package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.type.IeeeFloatCodec;
import com.mar.compiler.semantic.type.PrimitiveType;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Ieee754PrecisionAndLimitsTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(source)) {
            stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("IeeeFloatCodec exact IEEE 754 rounding: ties-to-even, subnormals, subnormal->normal, overflow by rounding, binary128 limits")
    void codecIeee754EdgeCases() {
        // 1. Ties-to-even in half (1 + 2^-11 = 1.00048828125 -> 1.0 even; 1 + 3*2^-11 -> 1 + 2^-9 even)
        assertEquals("0xH3C00", IeeeFloatCodec.encode("1.00048828125", false, PrimitiveType.HALF, false).toLlvmHex());
        assertEquals("0xH3C02", IeeeFloatCodec.encode("1.00146484375", false, PrimitiveType.HALF, false).toLlvmHex());

        // 2. Smallest & largest subnormal in half (2^-24 = 0x0001; 1023*2^-24 = 0x03FF)
        assertEquals("0xH0001", IeeeFloatCodec.encode("5.9604644775390625e-8", false, PrimitiveType.HALF, false).toLlvmHex());
        assertEquals("0xH0000", IeeeFloatCodec.encode("2.98023223876953125e-8", false, PrimitiveType.HALF, false).toLlvmHex()); // exact half of min subnormal -> 0 (even)
        assertEquals("0xH03FF", IeeeFloatCodec.encode("6.0975551605224609375e-5", false, PrimitiveType.HALF, false).toLlvmHex());

        // 3. Subnormal rounding up to MIN_NORMAL in half (midpoint between 0x03FF and 0x0400 -> 0x0400 even!)
        assertEquals("0xH0400", IeeeFloatCodec.encode("6.10053539276123046875e-5", false, PrimitiveType.HALF, false).toLlvmHex());

        // 4. Overflow by rounding in half: MAX_VALUE = 65504, next midpoint = 65520 -> rounds to +Inf (not finite!)
        assertTrue(IeeeFloatCodec.fitsFinite("65519.999", false, PrimitiveType.HALF));
        assertEquals("0xH7BFF", IeeeFloatCodec.encode("65519.999", false, PrimitiveType.HALF, false).toLlvmHex());
        assertFalse(IeeeFloatCodec.fitsFinite("65520", false, PrimitiveType.HALF));
        assertEquals("0xH7C00", IeeeFloatCodec.encode("65520", false, PrimitiveType.HALF, false).toLlvmHex());

        // 5. Double ties-to-even, subnormal->normal, overflow by rounding
        String dTieEven = BigInteger.ONE.shiftLeft(53).add(BigInteger.ONE).multiply(BigInteger.valueOf(5).pow(53)) + "e-53";
        String dTieOdd  = BigInteger.ONE.shiftLeft(53).add(BigInteger.valueOf(3)).multiply(BigInteger.valueOf(5).pow(53)) + "e-53";
        assertEquals("0x3FF0000000000000", IeeeFloatCodec.encode(dTieEven, false, PrimitiveType.DOUBLE, false).toLlvmHex());
        assertEquals("0x3FF0000000000002", IeeeFloatCodec.encode(dTieOdd, false, PrimitiveType.DOUBLE, false).toLlvmHex());
        assertEquals("0x0000000000000001", IeeeFloatCodec.encode("4.9406564584124654e-324", false, PrimitiveType.DOUBLE, false).toLlvmHex());
        assertEquals("0x000FFFFFFFFFFFFF", IeeeFloatCodec.encode("2.2250738585072011e-308", false, PrimitiveType.DOUBLE, false).toLlvmHex());
        assertEquals("0x0010000000000000", IeeeFloatCodec.encode("2.2250738585072012e-308", false, PrimitiveType.DOUBLE, false).toLlvmHex());
        assertFalse(IeeeFloatCodec.fitsFinite("1.7976931348623159e308", false, PrimitiveType.DOUBLE));

        // 6. binary128 (decimal) limits & ties-to-even
        assertEquals("0xL00000000000000010000000000000000",
                IeeeFloatCodec.encode("6.4751751194380251109244389582276465524996e-4966", false, PrimitiveType.DECIMAL, false).toLlvmHex());
        assertEquals("0xL00000000000000000001000000000000",
                IeeeFloatCodec.encode("3.3621031431120935062626778173217526025981e-4932", false, PrimitiveType.DECIMAL, false).toLlvmHex());
        assertEquals("0xLFFFFFFFFFFFFFFFF7FFEFFFFFFFFFFFF",
                IeeeFloatCodec.encode("1.18973149535723176508575932662800701619646905264169e4932", false, PrimitiveType.DECIMAL, false).toLlvmHex());
        assertFalse(IeeeFloatCodec.fitsFinite("1.1897314953572317650857593266280071e4932", false, PrimitiveType.DECIMAL));
        String qTieEven = BigInteger.ONE.shiftLeft(113).add(BigInteger.ONE).multiply(BigInteger.valueOf(5).pow(113)) + "e-113";
        String qTieOdd  = BigInteger.ONE.shiftLeft(113).add(BigInteger.valueOf(3)).multiply(BigInteger.valueOf(5).pow(113)) + "e-113";
        assertEquals("0xL00000000000000003FFF000000000000", IeeeFloatCodec.encode(qTieEven, false, PrimitiveType.DECIMAL, false).toLlvmHex());
        assertEquals("0xL00000000000000023FFF000000000000", IeeeFloatCodec.encode(qTieOdd, false, PrimitiveType.DECIMAL, false).toLlvmHex());
    }

    @Test
    @DisplayName("E2E IEEE 754: Java-style MIN_VALUE (smallest positive subnormal), exact decimal.parse (>17 digits, 1e400, binary128 limits), ties-to-even, subnormal->normal, overflow by rounding")
    void ieee754RuntimeParseAndConstantsE2E(@TempDir Path tempDir) throws Exception {
        String fTrap = BigInteger.ONE.shiftLeft(60).add(BigInteger.ONE.shiftLeft(36)).add(BigInteger.ONE)
                .multiply(BigInteger.valueOf(5).pow(60)) + "e-60";
        String qTieEven = BigInteger.ONE.shiftLeft(113).add(BigInteger.ONE).multiply(BigInteger.valueOf(5).pow(113)) + "e-113";
        String qTieOdd  = BigInteger.ONE.shiftLeft(113).add(BigInteger.valueOf(3)).multiply(BigInteger.valueOf(5).pow(113)) + "e-113";

        String src = """
                extern int printf(byte* fmt, object... args);

                int main() {
                    // 1. MIN_VALUE is smallest positive nonzero subnormal (Java convention)
                    int minPosChecks = (half.MIN_VALUE > 0.0h && half.MIN_VALUE < half.MIN_NORMAL ? 1 : 0)
                            + (float.MIN_VALUE > 0.0f && float.MIN_VALUE < float.MIN_NORMAL ? 2 : 0)
                            + (double.MIN_VALUE > 0.0 && double.MIN_VALUE < double.MIN_NORMAL ? 4 : 0)
                            + (decimal.MIN_VALUE > 0.0m && decimal.MIN_VALUE < decimal.MIN_NORMAL ? 8 : 0);

                    // 2. decimal.parse with 34+ significant digits (NOT truncated through double!)
                    decimal piParsed = decimal.parse("3.141592653589793238462643383279502884197");
                    decimal piLit = 3.141592653589793238462643383279502884197m;
                    int piExact = piParsed == piLit ? 1 : 0;

                    // 3. decimal.parse with exponent beyond double range (1e400, 1e-400)
                    decimal big1 = decimal.parse("1e400");
                    decimal big2 = decimal.parse("1e-400");
                    int rangeOk = (decimal.isFinite(big1) && big1 == 1e400m ? 1 : 0)
                            + (decimal.isFinite(big2) && big2 > 0.0m && big2 == 1e-400m ? 2 : 0);

                    // 4. binary128 min subnormal, min normal, max value, overflow by rounding
                    decimal qMinSub = decimal.parse("6.4751751194380251109244389582276465524996e-4966");
                    decimal qHalfMinSub = decimal.parse("3.2375875597190125554622194791138232762497e-4966");
                    decimal qMax = decimal.parse("1.18973149535723176508575932662800701619646905264169e4932");
                    decimal qOvf = decimal.parse("1.1897314953572317650857593266280071e4932");
                    int qLimits = (qMinSub == decimal.MIN_VALUE ? 1 : 0)
                            + (qHalfMinSub == 0.0m ? 2 : 0)
                            + (qMax == decimal.MAX_VALUE ? 4 : 0)
                            + (decimal.isInfinite(qOvf) ? 8 : 0);

                    // 5. Exact ties-to-even in binary128 parse (114-digit decimal midpoints!)
                    decimal qtEven = decimal.parse("%s");
                    decimal qtOdd  = decimal.parse("%s");
                    int qTies = (qtEven == 1.0m ? 1 : 0) + (qtOdd > 1.0m ? 2 : 0);

                    // 6. Double-rounding trap in float.parse (beats strtod -> fptrunc!)
                    float fNoDblRnd = float.parse("%s");
                    int fTrapOk = fNoDblRnd > 1.0f ? 1 : 0;

                    // 7. Half subnormal -> normal rounding & overflow by rounding via half.parse
                    half hSub = half.parse("6.0975551605224609375e-5");
                    half hToNorm = half.parse("6.10053539276123046875e-5");
                    half hMax = half.parse("65519.999");
                    half hOvf = half.parse("65520");
                    int hChecks = (hSub < half.MIN_NORMAL && hSub > 0.0h ? 1 : 0)
                            + (hToNorm == half.MIN_NORMAL ? 2 : 0)
                            + (hMax == half.MAX_VALUE ? 4 : 0)
                            + (half.isInfinite(hOvf) ? 8 : 0);

                    // 8. Special string parses: NaN, Infinity, -Infinity
                    int spChecks = (decimal.isNaN(decimal.parse("NaN")) ? 1 : 0)
                            + (decimal.parse("Infinity") == decimal.POS_INF ? 2 : 0)
                            + (decimal.parse("-Infinity") == decimal.NEG_INF ? 4 : 0);

                    string piStr = piParsed.toString();
                    printf(c"minPos=%%d|pi=%%d|%%s|rng=%%d|qlim=%%d|qties=%%d|ftrap=%%d|h=%%d|sp=%%d\\n",
                            minPosChecks, piExact, piStr.cString(), rangeOk, qLimits, qTies, fTrapOk, hChecks, spChecks);
                    return 0;
                }
                """.formatted(qTieEven, qTieOdd, fTrap);

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "ieee754_exact");
        assertEquals(0, run.exitCode());
        assertEquals(
                "minPos=15|pi=1|3.141592653589793238462643383279503|rng=3|qlim=15|qties=3|ftrap=1|h=15|sp=7\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("E2E: Pure-LLVM-IR decimal (fp128) soft-float arithmetic (+, -, *, /, %, ++, --) with no external libcalls")
    void decimalSoftFloatArithmeticE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                decimal decAbs(decimal x) {
                    return x > 0.0m ? x : -x;
                }

                int main() {
                    decimal a = 10.5m;
                    decimal b = 3.25m;
                    decimal s = a + b;
                    decimal d = a - b;
                    decimal p = a * b;
                    decimal q = 1.0m / 3.0m;
                    decimal r = 10.5m % 3.0m;
                    decimal c = 2.5m;
                    c++;
                    c--;
                    decimal tinyDiff = decAbs(1.000000000000000000000000000000005m - 1.000000000000000000000000000000002m);
                    int ok = (s == 13.75m ? 1 : 0)
                            + (d == 7.25m ? 2 : 0)
                            + (p == 34.125m ? 4 : 0)
                            + (r == 1.5m ? 8 : 0)
                            + (c == 2.5m ? 16 : 0)
                            + (tinyDiff > 0.0m && tinyDiff < 1e-30m ? 32 : 0);
                    string qs = q.toString();
                    printf(c"ok=%d|q=%s\\n", ok, qs.cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "fp128_arith");
        assertEquals(0, run.exitCode(), () -> "Run failed: " + run.output());
        assertEquals(
                "ok=63|q=0.3333333333333333333333333333333333\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("E2E: POS_INF, NEG_INF, NAN work on all 4 floating-point types and inside <T extends FloatingPoint> generics")
    void shortFloatSpecialConstantsAndGenericAccessE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                <T extends FloatingPoint> int checkFloatType(T finiteVal) {
                    T pInf = T.POS_INF;
                    T nInf = T.NEG_INF;
                    T nanVal = T.NAN;
                    return (T.isInfinite(pInf) && pInf > finiteVal ? 1 : 0)
                            + (T.isInfinite(nInf) && nInf < finiteVal ? 2 : 0)
                            + (T.isNaN(nanVal) && !(nanVal == nanVal) ? 4 : 0)
                            + (T.isFinite(finiteVal) && !T.isFinite(pInf) && !T.isFinite(nInf) && !T.isFinite(nanVal) ? 8 : 0)
                            + (T.MAX_VALUE > T.MIN_NORMAL && T.MIN_NORMAL > T.MIN_VALUE && T.MIN_VALUE > 0 ? 16 : 0);
                }

                int main() {
                    int h = checkFloatType(1.5h);
                    int f = checkFloatType(1.5f);
                    int d = checkFloatType(1.5);
                    int m = checkFloatType(1.5m);
                    int direct = (half.isNaN(half.NAN) && half.isInfinite(half.POS_INF) && half.isInfinite(half.NEG_INF) ? 1 : 0)
                            + (float.isNaN(float.NAN) && float.isInfinite(float.POS_INF) && float.isInfinite(float.NEG_INF) ? 2 : 0)
                            + (double.isNaN(double.NAN) && double.isInfinite(double.POS_INF) && double.isInfinite(double.NEG_INF) ? 4 : 0)
                            + (decimal.isNaN(decimal.NAN) && decimal.isInfinite(decimal.POS_INF) && decimal.isInfinite(decimal.NEG_INF) ? 8 : 0);
                    printf(c"h=%d|f=%d|d=%d|m=%d|direct=%d\n", h, f, d, m, direct);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "short_float_consts");
        assertEquals(0, run.exitCode(), () -> "Run failed: " + run.output());
        assertEquals("h=31|f=31|d=31|m=31|direct=15\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Semantic: legacy long float constant names (NaN, INFINITY, POSITIVE_INFINITY, NEGATIVE_INFINITY) are rejected with E3066")
    void legacyFloatSpecialConstantNamesRejected() throws Exception {
        for (String legacy : List.of("double.NaN", "double.INFINITY", "double.POSITIVE_INFINITY", "double.NEGATIVE_INFINITY")) {
            String src = "double f() { return " + legacy + "; }";
            List<Statement> stmts;
            try (Lexer lexer = new Lexer(src)) {
                stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
            }
            SemanticModel model = new SemanticChecker().analyze(stmts);
            assertTrue(model.hasErrors(), "Expected E3066 for legacy constant: " + legacy);
            assertTrue(
                    model.diagnostics().errors().stream().anyMatch(d -> "E3066".equals(d.code())),
                    () -> "Expected E3066 for " + legacy + ", got: " + model.diagnostics().errors()
            );
        }
    }

    @Test
    @DisplayName("E2E: Pure-IR half<->double/float casts and 128-bit signed/unsigned div & rem link cleanly without compiler-rt")
    void halfCastsAndI128DivRemE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                int main() {
                    double d = 3.25;
                    half h = (half) d;
                    float f = (float) h;
                    double back = (double) h;
                    half sub = (half) 6.0975551605224609375e-5;
                    half ovf = (half) 65520.0;
                    int hOk = (back == 3.25 ? 1 : 0)
                            + (f == 3.25f ? 2 : 0)
                            + (sub > 0.0h && sub < half.MIN_NORMAL ? 4 : 0)
                            + (half.isInfinite(ovf) ? 8 : 0);

                    ucent bigU = (1u128 << 100u128) + 12345u128;
                    ucent divU = 97u128;
                    ucent qU = bigU / divU;
                    ucent rU = bigU % divU;
                    int uOk = (qU * divU + rU == bigU && rU < divU ? 1 : 0);

                    cent bigS = -((1c << 90c) + 777c);
                    cent divS = 131c;
                    cent qS = bigS / divS;
                    cent rS = bigS % divS;
                    int sOk = (qS * divS + rS == bigS && rS <= 0c ? 1 : 0);

                    printf(c"h=%d|u=%d|s=%d\\n", hOk, uOk, sOk);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "half_i128_rt");
        assertEquals(0, run.exitCode(), () -> "Run failed: " + run.output());
        assertEquals("h=15|u=1|s=1\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("IR & Semantic: @Inline(InlineMode) emits inlinehint/alwaysinline/noinline and frees 'inline' as an identifier")
    void inlineAnnotationModesAndFreeIdentifier() throws Exception {
        String src = """
                @Inline
                int hintFn(int inline) { return inline + 1; }

                @Inline(InlineMode.ALWAYS)
                int alwaysFn(int x) { return x * 2; }

                @Inline(InlineMode.NEVER)
                int neverFn(int x) { return x - 1; }

                int main() {
                    return hintFn(1) + alwaysFn(2) + neverFn(3);
                }
                """;
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(src)) {
            stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected errors: " + model.diagnostics().errors());
        String ir = new LlvmCodeGenerator(model).generate(stmts);
        assertTrue(ir.contains("hintFn") && ir.contains(") inlinehint"), () -> "Expected inlinehint in IR:\n" + ir);
        assertTrue(ir.contains("alwaysFn") && ir.contains(") alwaysinline"), () -> "Expected alwaysinline in IR:\n" + ir);
        assertTrue(ir.contains("neverFn") && ir.contains(") noinline"), () -> "Expected noinline in IR:\n" + ir);
    }
}
