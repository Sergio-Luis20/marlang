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

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NumericLiteralsAndPrecisionTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts = parse(source);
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
    @DisplayName("IeeeFloatCodec produces bit-exact IEEE 754 constants for fp128, half, float, double, and exponent-less hex floats")
    void ieeeFloatCodecBitExact() {
        // Quad-precision pi: hi=4000921FB54442D1, lo=8469898CC51701B8 -> LLVM 0xL<lo><hi>
        assertEquals(
                "0xL8469898CC51701B84000921FB54442D1",
                IeeeFloatCodec.encode("3.1415926535897932384626433832795028", false, PrimitiveType.DECIMAL, false).toLlvmHex()
        );
        // Hex float without exponent: 0x1.a == 1 + 10/16 == 1.625
        assertEquals(
                1.625,
                IeeeFloatCodec.encode("0x1.a", true, PrimitiveType.DOUBLE, false).toApproxDouble(),
                0.0
        );
        // half finite boundary: 65504 fits, 65520 overflows
        assertTrue(IeeeFloatCodec.fitsFinite("65504.0", false, PrimitiveType.HALF));
        assertFalse(IeeeFloatCodec.fitsFinite("65520.0", false, PrimitiveType.HALF));
        // float finite boundary: 3.4e38 fits, 1e39 overflows
        assertTrue(IeeeFloatCodec.fitsFinite("3.4e38", false, PrimitiveType.FLOAT));
        assertFalse(IeeeFloatCodec.fitsFinite("1e39", false, PrimitiveType.FLOAT));
        // decimal fits beyond double range
        assertFalse(IeeeFloatCodec.fitsFinite("1e400", false, PrimitiveType.DOUBLE));
        assertTrue(IeeeFloatCodec.fitsFinite("1e400", false, PrimitiveType.DECIMAL));
    }

    @Test
    @DisplayName("Semantic validation: untyped float range checks, suffixed overflow errors, and overload ambiguity (E3071)")
    void semanticFloatAdaptationAndOverloadResolution() throws Exception {
        // Out-of-range untyped float -> half / float
        SemanticModel mHalfOvf = analyze("void f() { half h = 70000.0; }");
        assertTrue(mHalfOvf.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));

        SemanticModel mFloatOvf = analyze("void f() { float x = 1e40; }");
        assertTrue(mFloatOvf.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));

        // Suffixed float overflow
        SemanticModel mSufOvf = analyze("void f() { half h = 70000.0h; }");
        assertTrue(mSufOvf.diagnostics().errors().stream().anyMatch(d -> "E3004".equals(d.code())));

        // Ambiguous int literal adaptation: overloads only for byte and short -> E3071
        SemanticModel mIntAmb = analyze("""
                void g(byte x) {}
                void g(short x) {}
                void f() { g(5); }
                """);
        assertTrue(mIntAmb.diagnostics().errors().stream().anyMatch(d -> "E3071".equals(d.code())));

        // Ambiguous float literal adaptation: overloads only for half and float -> E3071
        SemanticModel mFloatAmb = analyze("""
                void g(half x) {}
                void g(float x) {}
                void f() { g(0.5); }
                """);
        assertTrue(mFloatAmb.diagnostics().errors().stream().anyMatch(d -> "E3071".equals(d.code())));

        // Exact default type (int / double) wins over literal adaptation
        SemanticModel mExactWins = analyze("""
                int pick(byte x) { return 1; }
                int pick(int x) { return 2; }
                int pickF(float x) { return 10; }
                int pickF(double x) { return 20; }
                void f() {
                    int a = pick(5);
                    int b = pickF(0.5);
                }
                """);
        assertFalse(mExactWins.hasErrors(), () -> "Unexpected errors: " + mExactWins.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: Hex float without exponent (0x1.a), untyped float/half/decimal, overload priority, and 34-digit fp128 toString()")
    void numericLiteralsAndFp128PrecisionE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                int pickInt(byte x) { return 1; }
                int pickInt(int x) { return 2; }
                int pickFloat(float x) { return 10; }
                int pickFloat(double x) { return 20; }
                int onlyFloat(float x) { return (int)(x * 4.0); }

                int main() {
                    // Hex floats without exponent 'p'
                    double hx1 = 0x1.a;        // 1.625
                    float hx2 = 0x0.8;         // 0.5 (untyped hex float adapted to float)
                    double hx3 = 0x1.4p2;      // 5.0

                    // Untyped float literals adapted to half / float / decimal
                    half h = 1.5;
                    half h2 = -2.25;
                    float fl = 0.25;
                    fl += 0.5;

                    // Full 34-digit decimal (fp128) precision without suffix and with suffix
                    decimal pi = 3.1415926535897932384626433832795028;
                    decimal negPi = -3.1415926535897932384626433832795028;
                    decimal huge = 1e400;
                    decimal tiny = 1e-400;
                    decimal exactSum = 1.000000000000000000000000000000001m + 2.000000000000000000000000000000002;
                    decimal zeroD = 0.0;

                    int ov = pickInt(5) + pickFloat(0.5) + onlyFloat(0.75); // 2 + 20 + 3 = 25

                    string out = "hx=\\{hx1}|\\{hx2}|\\{hx3}\\n"
                            + "hb=\\{h}|\\{h2}|\\{fl}|ov=\\{ov}\\n"
                            + "pi=\\{pi}\\n"
                            + "npi=\\{negPi}\\n"
                            + "sum=\\{exactSum}\\n"
                            + "ext=\\{huge}|\\{tiny}|\\{zeroD}";

                    printf(c"%s\\n", out.cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "num_lit_fp128");
        assertEquals(0, run.exitCode());
        assertEquals(
                "hx=1.625|0.5|5\n"
                        + "hb=1.5|-2.25|0.75|ov=25\n"
                        + "pi=3.141592653589793238462643383279503\n"
                        + "npi=-3.141592653589793238462643383279503\n"
                        + "sum=3.000000000000000000000000000000003\n"
                        + "ext=1e+400|1e-400|0\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("Semantic + E2E: Untyped integer literals adapt losslessly to half/float/double/decimal (scalars, T[] initializers, arithmetic, overloads) and reject precision loss")
    void exactIntegerLiteralsAdaptToFloatingPointTypes(@TempDir Path tempDir) throws Exception {
        // 1. Semantic rejections when an untyped int literal loses precision or overflows target float,
        //    or when the literal has an explicit integer suffix or comes from an int variable.
        assertTrue(analyze("void f() { half h = 2049; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { half h = 65536; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { float x = 16777217; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { double d = 9007199254740993; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { float x = 2L; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { int n = 2; float x = n; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));
        assertTrue(analyze("void f() { float[] buf = { 1, 16777217 }; }").diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())));

        // 2. E2E runtime verification of exact adaptation
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        String src = """
                const float G_FLOAT = 2;
                const half G_HALF = 2048;
                const double G_DOUBLE = 9007199254740992;

                float takeFloat(float x) { return x + 3; }
                half takeHalf(half x) { return x + 1; }
                int pickOverload(float x) { return 1; }
                int pickOverload(double x) { return 2; }

                int main() {
                    float x = 2;
                    float neg = -16777216;
                    float[] buffer = { 1, 2, 3, 4, 5, 6 };
                    half[3] hbuf = { 0, 2048, 65504 };
                    double d = 9007199254740992;
                    decimal dec = 9007199254740993;

                    if (x != 2.0f || G_FLOAT != 2.0f) return 1;
                    if (neg != -16777216.0f) return 2;
                    if (buffer.length != 6ul) return 3;
                    float sum = 0;
                    for (ulong i = 0ul; i < buffer.length; i++) {
                        sum += buffer[i];
                    }
                    if (sum != 21.0f) return 4;

                    // Compound assignment & arithmetic stay in float without widening to double
                    x += 5;
                    float y = x * 2;
                    if (y != 14.0f) return 5;
                    if (takeFloat(4) != 7.0f) return 6;

                    // half exact boundaries (2048 and 65504)
                    if (G_HALF != 2048.0h || hbuf[1] != 2048.0h || hbuf[2] != 65504.0h) return 7;
                    if (takeHalf(9) != 10.0h) return 8;

                    // double (2^53) and decimal (2^53 + 1)
                    if (d != G_DOUBLE) return 9;
                    if (dec != 9007199254740993.0m) return 10;

                    // Overload priority: lossless widening to double beats int-literal-to-float adaptation
                    if (pickOverload(5) != 2) return 11;

                    return 0;
                }
                """;
        List<Statement> stmts = parse(src);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve("exact_int_to_float" + objExt);
        Path exe = tempDir.resolve("exact_int_to_float");
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);
        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output());
        ClangDriver.ProcessResult run = clang.runExecutable(exe);
        assertEquals(0, run.exitCode(), () -> "Unexpected exit code " + run.exitCode() + ":\n" + run.output());
    }

}
