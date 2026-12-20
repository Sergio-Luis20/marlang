package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.lexer.LexicalException;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NumericSuffixTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Token> tokenize(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return lexer.getTokens();
        }
    }

    private static List<Statement> parse(String source) throws Exception {
        return new Parser(tokenize(source)).parseStatements(t -> !t.isAtEnd());
    }

    private static SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
    }

    private static void assertNoErrors(SemanticModel model) {
        assertFalse(model.hasErrors(), () -> "Expected no semantic errors, got: " + model.diagnostics().errors());
    }

    private static void assertHasError(SemanticModel model, String code) {
        assertTrue(
                model.diagnostics().errors().stream().anyMatch(d -> code.equals(d.code())),
                () -> "Expected error [" + code + "], got: " + model.diagnostics().errors()
        );
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertNoErrors(model);

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Nested
    @DisplayName("Lexer: numeric suffixes across bases & error rejection")
    class LexerSuffixTests {

        @Test
        @DisplayName("Tokenizes integer and floating-point suffixes in decimal, hex, binary, and octal")
        void tokenizesValidSuffixes() throws Exception {
            List<Token> tokens = tokenize("1b 2u8 3s 4u16 5i 6u 7L 8uL 9c 10uc 1f 1.5f .5f32 2d 3.0h 4.0bh 5.0m 0xFFu8 0b1010u 077L 0x1.4p2f");
            assertEquals(TokenType.INT_LIT, tokens.get(0).type());
            assertEquals("1b", tokens.get(0).lexeme());
            assertEquals(TokenType.INT_LIT, tokens.get(9).type());
            assertEquals("10uc", tokens.get(9).lexeme());
            assertEquals(TokenType.FLOAT_LIT, tokens.get(10).type());
            assertEquals("1f", tokens.get(10).lexeme());
            assertEquals(TokenType.FLOAT_LIT, tokens.get(11).type());
            assertEquals("1.5f", tokens.get(11).lexeme());
            assertEquals(TokenType.FLOAT_LIT, tokens.get(12).type());
            assertEquals(".5f32", tokens.get(12).lexeme());
            assertEquals(TokenType.FLOAT_LIT, tokens.get(16).type());
            assertEquals("5.0m", tokens.get(16).lexeme());
            assertEquals(TokenType.INT_HEX_LIT, tokens.get(17).type());
            assertEquals("0xFFu8", tokens.get(17).lexeme());
            assertEquals(TokenType.INT_BIN_LIT, tokens.get(18).type());
            assertEquals("0b1010u", tokens.get(18).lexeme());
            assertEquals(TokenType.INT_OCTAL_LIT, tokens.get(19).type());
            assertEquals("077L", tokens.get(19).lexeme());
            assertEquals(TokenType.FLOAT_HEX_LIT, tokens.get(20).type());
            assertEquals("0x1.4p2f", tokens.get(20).lexeme());
        }

        @Test
        @DisplayName("Rejects invalid suffixes and mismatched integer/float suffixes")
        void rejectsInvalidSuffixes() {
            assertThrows(LexicalException.class, () -> tokenize("123abc"));
            assertThrows(LexicalException.class, () -> tokenize("1.5L"));
            assertThrows(LexicalException.class, () -> tokenize("1.5u"));
            assertThrows(LexicalException.class, () -> tokenize("0b101f"));
            assertThrows(LexicalException.class, () -> tokenize("077f"));
            assertThrows(LexicalException.class, () -> tokenize("0x1G"));
        }
    }

    @Nested
    @DisplayName("Semantics: forced literal types, var inference, bounds, negation & overload disambiguation")
    class SemanticSuffixTests {

        @Test
        @DisplayName("Forces exact types with suffixes, handles min-negative signed bounds, and rejects narrowing")
        void forcesExactTypesAndChecksBounds() throws Exception {
            assertNoErrors(analyze("""
                    void ok() {
                        var a = 127b;
                        var aMin = -128b;
                        var b = 255u8;
                        var s = -32768s;
                        var us = 65535us;
                        var i = 42i;
                        var u = 42u;
                        var l = 100L;
                        var ul = 100uL;
                        var c = -10c;
                        var uc = 10uc;
                        var h = 1.5h;
                        var bh = 1.5bh;
                        var f = 1.5f;
                        var f0 = 0f;
                        var d = 1.5d;
                        var m = 1.5m;
                        byte bCheck = aMin;
                        float fCheck = f;
                        double dWiden = f;
                    }
                    """));

            // Out-of-range positive byte (128b) -> E3003
            assertHasError(analyze("void f() { var x = 128b; }"), "E3003");
            // Out-of-range negative byte (-129b) -> E3003
            assertHasError(analyze("void f() { var x = -129b; }"), "E3003");
            // Negating unsigned literal (-5u) -> E3011
            assertHasError(analyze("void f() { var x = -5u; }"), "E3011");
            // Explicitly suffixed long cannot implicitly narrow to byte -> E3048
            assertHasError(analyze("void f() { byte b = 10L; }"), "E3048");
            // Explicitly suffixed uint cannot assign to int -> E3048
            assertHasError(analyze("void f() { int x = 10u; }"), "E3048");
            // Unsuffixed double does not narrow to float -> E3048
            assertHasError(analyze("void f() { float x = 1.5; }"), "E3048");
        }
    }

    @Test
    @DisplayName("End-to-end LLVM execution: overload selection, var inference, arithmetic, and float/int suffixes")
    void numericSuffixesEndToEnd(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                int tag(float x) { return 1; }
                int tag(double x) { return 2; }
                int tag(int x) { return 3; }
                int tag(uint x) { return 4; }
                int tag(long x) { return 5; }
                int tag(ulong x) { return 6; }

                int main() {
                    var bMin = -128b;
                    var u8v = 0xFFu8;
                    var f = 1.5f + 2f;
                    var hf = 0x1.4p2f; // 5.0f
                    var b10 = 0b1010i16;
                    var oct = 010u32; // 8u

                    int t1 = tag(1.0f);
                    int t2 = tag(1.0);
                    int t3 = tag(10i);
                    int t4 = tag(10u);
                    int t5 = tag(10L);
                    int t6 = tag(10uL);

                    printf(c"%d|%u|%d|%d|%d|%u|%d%d%d%d%d%d\\n",
                            (int) bMin, (uint) u8v, (int) (f * 2f), (int) hf, (int) b10, oct,
                            t1, t2, t3, t4, t5, t6);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "num_suffixes");
        assertEquals(0, run.exitCode());
        assertEquals("-128|255|7|5|10|8|123456\n", run.output().replace("\r\n", "\n"));
    }
}