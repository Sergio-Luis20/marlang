package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CharLiteralAndIntrinsicTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel check(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
    }

    private String emitIr(String source) throws Exception {
        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected semantic errors: " + model.diagnostics().errors());
        return new LlvmCodeGenerator(model).generate(stmts);
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        String ir = emitIr(source);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);
        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("Char literal promotion, char - char -> int, overload priority, const folding, and Char static helpers E2E")
    void charLiteralPromotionAndCharCompanionE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                const ubyte CONST_NL = '\\n';
                const int ALPHABET_LEN = 'Z' - 'A' + 1;

                int pick(char c) { return 1; }
                int pick(int n) { return 2; }
                ubyte echoByte(ubyte b) { return b; }

                int main() {
                    // 1. Default type of char literal stays 'char'; overload picks pick(char)
                    var ch = 'A';
                    if (pick('A') != 1) return 1;
                    if (pick(ch) != 1) return 2;
                    if (pick(65) != 2) return 3;

                    // 2. Contextual adaptation to integer types & arrays
                    ubyte bA = 'A';
                    byte bZ = 'Z';
                    ulong uZero = '0';
                    ubyte[] crlf = { '\\r', '\\n' };
                    if (bA != 65u8 || bZ != 90 || uZero != 48ul) return 4;
                    if (crlf[0] != 13u8 || crlf[1] != 10u8) return 5;
                    if (echoByte('a') != 97u8) return 6;
                    if (CONST_NL != 10u8 || ALPHABET_LEN != 26) return 7;

                    // 3. Arithmetic, bitwise, relational, equality & switch with integer + char literal
                    ubyte idx = (ubyte) ('A' + 5);
                    if (idx != 'F') return 8;
                    if (!('0' <= bA && bA >= 'A' && bA <= 'Z')) return 9;
                    ubyte lower = 'A' | 0x20u8;
                    if (lower != 'a') return 10;
                    byte neg = -1;
                    if (!(neg < 'A')) return 11;
                    if (neg == '\\uFFFF') return 12;

                    int sw = 0;
                    switch (bA) {
                        case 'A': sw = 42; break;
                        default: sw = -1; break;
                    }
                    if (sw != 42) return 13;

                    // 4. char - char (including variable char - '0') returns int
                    char digit = '7';
                    int d = digit - '0';
                    int rev = '0' - digit;
                    if (d != 7 || rev != -7) return 14;

                    // 5. const if folds 'Z' - 'A'
                    const if (ALPHABET_LEN == 26 && ('z' - 'a') == 25) {
                        int ok = 1;
                        if (ok != 1) return 15;
                    } else {
                        int dead = "broken";
                    }

                    // 6. String concatenation with char literal still produces string
                    string s = 'A' + "BC";
                    if (s != "ABC") return 16;

                    // 7. Char companion static methods + essential instance properties
                    if (!char.isDigit('5') || char.isDigit('a')) return 17;
                    if (!char.isHexDigit('F') || !char.isAscii('~') || char.isAscii('é')) return 18;
                    if (char.toLower('Z') != 'z' || char.toUpper('a') != 'A') return 19;
                    if (char.toDigit('9')! != 9 || char.toDigit('f', 16u32)! != 15) return 20;
                    if (char.toDigit('z', 16u32) != null) return 21;
                    if (!char.isValidCodePoint(0x1F600u32) || char.isValidCodePoint(0xD800u32)) return 22;
                    char emoji = char.fromCodePoint(0x1F600u32);
                    if (emoji.codePoint != 0x1F600u32 || emoji.utf8Length != 4ul || char.utf8Length(emoji) != 4ul) return 23;
                    if (char.tryFromCodePoint(0x110000u32) != null) return 24;

                    // 8. Composite literal expressions (ternary, nested ternary, yield block) propagate literal ranges
                    boolean useUpper = true;
                    boolean useLower = false;
                    int hexDigit = (useUpper ? 'A' : 'a') + 5;
                    int hexDigitLow = (useLower ? 'A' : 'a') + 5;
                    if (hexDigit != 'F' || hexDigitLow != 'f') return 25;
                    ubyte condByte = useUpper ? 'A' : 'a';
                    if (condByte != 65u8) return 26;
                    ubyte nestedByte = useLower ? '0' : (useUpper ? 'A' : 'a');
                    if (nestedByte != 65u8) return 27;
                    ubyte intTernByte = useUpper ? 1 : 2;
                    if (intTernByte != 1u8) return 28;
                    ubyte[] ternArr = { useUpper ? 'A' : 'a', useLower ? 'X' : 'y' };
                    if (ternArr[0] != 65u8 || ternArr[1] != 121u8) return 29;
                    if (pick(useUpper ? 'A' : 'a') != 1) return 30; // exact char overload still wins!
                    if (echoByte(useUpper ? 'A' : 'a') != 65u8) return 31;
                    int blockChar = ({ if (useUpper) yield 'A'; else yield 'a'; }) + 2;
                    if (blockChar != 'C') return 32;

                    // 9. Composite untyped float literal propagation (ternary & yield block -> float / half)
                    float fTern = useUpper ? 1.5 : 2.5;
                    float fBlock = { if (useLower) yield 1.5; else yield 2.5; };
                    if (fTern != 1.5f || fBlock != 2.5f) return 33;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "char_promo_e2e");
        assertEquals(0, res.exitCode(), () -> "Program exited with " + res.exitCode() + ":\n" + res.output());
    }

    @Test
    @DisplayName("Char literal rejects out-of-range integer targets and blocks variable char arithmetic other than char - char")
    void charLiteralNegativeChecks() throws Exception {
        // Out-of-range code point for ubyte/byte
        SemanticModel m1 = check("void f() { ubyte b = '€'; }");
        assertTrue(m1.hasErrors());
        SemanticModel m2 = check("void f() { byte b = '\\u0080'; }");
        assertTrue(m2.hasErrors());
        // Variable char still cannot implicitly convert to int or do c + 1
        SemanticModel m3 = check("void f(char c) { int x = c; }");
        assertTrue(m3.hasErrors());
        SemanticModel m4 = check("void f(char c) { int x = c + 1; }");
        assertTrue(m4.hasErrors());
        // Char literal does not silently convert to floating-point
        SemanticModel m5 = check("void f() { double d = 'A'; }");
        assertTrue(m5.hasErrors());
        // Composite ternary range still rejects out-of-range branches and variable char branches
        SemanticModel m6 = check("void f(boolean u) { ubyte b = u ? 'A' : '€'; }");
        assertTrue(m6.hasErrors());
        SemanticModel m7 = check("void f(boolean u) { ubyte b = u ? -1 : 2; }");
        assertTrue(m7.hasErrors());
        SemanticModel m8 = check("void f(boolean u, char c) { int x = (u ? c : 'A') + 1; }");
        assertTrue(m8.hasErrors());
    }

    @Test
    @DisplayName("@Intrinsic emits real LLVM bitwise and SIMD vector IR instructions and executes end-to-end")
    void intrinsicBitwiseAndSimdIrAndE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                struct Vec4f { public float[4] lanes; }

                @Intrinsic("llvm.ctpop")
                uint my_popcnt(uint x);

                @Intrinsic("llvm.ctlz")
                uint my_ctlz(uint x);

                @Intrinsic("llvm.bswap")
                uint my_bswap(uint x);

                @Intrinsic("simd.splat")
                Vec4f v4f_splat(float x);

                @Intrinsic("simd.add")
                Vec4f v4f_add(Vec4f a, Vec4f b);

                @Intrinsic("simd.reduce_add")
                float v4f_sum(Vec4f v);

                int main() {
                    if (my_popcnt(0xF0F0u32) != 8u32) return 1;
                    if (my_ctlz(0u32) != 32u32 || my_ctlz(1u32) != 31u32) return 2;
                    if (my_bswap(0x12345678u32) != 0x78563412u32) return 3;
                    Vec4f a = v4f_splat(1.5f);
                    Vec4f b = v4f_splat(2.5f);
                    Vec4f c = v4f_add(a, b);
                    if (v4f_sum(c) != 16.0f) return 4;
                    return 0;
                }
                """;
        String ir = emitIr(source);
        assertTrue(ir.contains("@llvm.ctpop.i32"), "Expected @llvm.ctpop.i32 in IR");
        assertTrue(ir.contains("@llvm.ctlz.i32"), "Expected @llvm.ctlz.i32 in IR");
        assertTrue(ir.contains("@llvm.bswap.i32"), "Expected @llvm.bswap.i32 in IR");
        assertTrue(ir.contains("fadd <4 x float>"), "Expected native <4 x float> vector add in IR");
        assertTrue(ir.contains("@llvm.vector.reduce.fadd.v4f32"), "Expected LLVM vector fadd reduction in IR");

        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "intrinsic_e2e");
        assertEquals(0, res.exitCode(), () -> "Program exited with " + res.exitCode() + ":\n" + res.output());
    }

    @Test
    @DisplayName("@Intrinsic rejects unknown names, bodies, bad signatures, and taking intrinsic as function pointer")
    void intrinsicNegativeChecks() throws Exception {
        SemanticModel m1 = check("@Intrinsic(\"llvm.does_not_exist\") uint f(uint x);");
        assertTrue(m1.diagnostics().errors().stream().anyMatch(e -> "E2074".equals(e.code())));

        SemanticModel m2 = check("@Intrinsic(\"llvm.ctpop\") uint f(uint x) { return x; }");
        assertTrue(m2.diagnostics().errors().stream().anyMatch(e -> "E2074".equals(e.code())));

        SemanticModel m3 = check("@Intrinsic(\"llvm.bswap\") ubyte f(ubyte x);");
        assertTrue(m3.diagnostics().errors().stream().anyMatch(e -> "E2074".equals(e.code())));

        SemanticModel m4 = check("""
                @Intrinsic("llvm.ctpop")
                uint pop(uint x);
                void test() {
                    var fp = pop;
                }
                """);
        assertTrue(m4.diagnostics().errors().stream().anyMatch(e -> "E2074".equals(e.code())));
    }
}
