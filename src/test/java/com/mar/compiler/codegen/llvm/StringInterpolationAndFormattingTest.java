package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.StringInterpolationExpression;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement;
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

class StringInterpolationAndFormattingTest {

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
    @DisplayName("Lexer & Parser handle interpolation with nested quotes, braces, nested interpolation, escaped \\\\{ and cr\"...\"")
    void lexerAndParserStringInterpolation() throws Exception {
        String src = """
                void f(int x) {
                    string s1 = "hi \\{x + 1}, \\{"inner \\{x}"}";
                    string s2 = "val=\\{ { int a = 2; yield a * x; } }";
                    string s3 = "escaped \\\\{not_interp}";
                    byte* rawC = cr"C:\\path\\{literal}\\n";
                }
                """;
        try (Lexer lexer = new Lexer(src)) {
            List<Token> tokens = lexer.getTokens();
            assertTrue(tokens.stream().anyMatch(t -> t.type() == TokenType.STRING_INTERP_START));
            assertTrue(tokens.stream().anyMatch(t -> t.type() == TokenType.STRING_INTERP_MID));
            assertTrue(tokens.stream().anyMatch(t -> t.type() == TokenType.STRING_INTERP_END));
        }

        List<Statement> stmts = parse(src);
        FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmts.getFirst());
        var d1 = (VariableDeclarationStatement) fn.body().statements().getFirst();
        StringInterpolationExpression si1 = assertInstanceOf(
                StringInterpolationExpression.class, d1.declarators().getFirst().initializer()
        );
        assertEquals(3, si1.literalParts().size());
        assertEquals(2, si1.expressions().size());
        assertInstanceOf(StringInterpolationExpression.class, si1.expressions().get(1));
    }

    @Test
    @DisplayName("Semantic diagnostics: rejects void in interpolation/concat, interpolation in c\"...\", and invalid Unicode escapes")
    void semanticDiagnosticsForStrings() throws Exception {
        SemanticModel mVoidInterp = analyze("""
                void noop() {}
                void f() { string s = "x=\\{noop()}"; }
                """);
        assertTrue(mVoidInterp.diagnostics().errors().stream().anyMatch(d -> "E3026".equals(d.code())));

        SemanticModel mVoidConcat = analyze("""
                void noop() {}
                void f() { string s = "x=" + noop(); }
                """);
        assertTrue(mVoidConcat.diagnostics().errors().stream().anyMatch(d -> "E3026".equals(d.code())));

        SemanticModel mCInterp = analyze("""
                void f() { byte* p = c"hi \\{1}"; }
                """);
        assertTrue(mCInterp.diagnostics().errors().stream().anyMatch(d -> "E3010".equals(d.code())));

        SemanticModel mOutOfRange = analyze("""
                void f() { string s = "\\u{110000}"; }
                """);
        assertTrue(mOutOfRange.diagnostics().errors().stream().anyMatch(d -> "E3008".equals(d.code())));

        SemanticModel mSurrogate = analyze("""
                void f() { string s = "\\u{D800}"; }
                """);
        assertTrue(mSurrogate.diagnostics().errors().stream().anyMatch(d -> "E3008".equals(d.code())));

        SemanticModel mEmptyBrace = analyze("""
                void f() { string s = "\\u{}"; }
                """);
        assertTrue(mEmptyBrace.diagnostics().errors().stream().anyMatch(d -> "E3007".equals(d.code())));
    }

    @Test
    @DisplayName("E2E: String interpolation, nested quotes/braces/interpolations, multiline, generics & properties")
    void stringInterpolationE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Named {
                    string toString();
                }

                class User implements Named {
                    public string name;
                    public User(string name) { this.name = name; }
                    @Override public string toString() { return "User(" + this.name + ")"; }
                }

                record struct Point {
                    int x;
                    int y;
                }

                class Label {
                    public string text {
                        get => "lbl=\\{field}";
                        set { field = value; }
                    } = "init";
                }

                <T> string tag(string k, T v) {
                    return "\\{k}=\\{v}";
                }

                int main() {
                    User u = new User("Ana");
                    User nulUser = null;
                    Named iface = u;
                    Named nulIface = null;
                    Point p = Point(3, 4);

                    string s1 = "hi \\{u}, nick=\\{(nulUser != null ? nulUser.name : "anon")}";
                    string s2 = "nested=\\{"[\\{p.x() + p.y()}]"}, blk=\\{ { int t = 10; yield t * 2; } }";
                    string s3 = "if=\\{iface}|nul=\\{nulIface}|nl=\\{null}|pt=\\{p}";
                    string s4 = tag("score", 99) + "|" + tag("ok", true);
                    string s5 = "esc=\\\\{raw}";

                    Label lbl = new Label();
                    string s6 = lbl.text;

                    string multi = \"""
                    A=\\{1 + 2}
                    \""";

                    printf(c"%s\\n%s\\n%s\\n%s\\n%s\\n%s\\n%llu\\n",
                            s1.cString(), s2.cString(), s3.cString(),
                            s4.cString(), s5.cString(), s6.cString(),
                            multi.length);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "str_interp");
        assertEquals(0, run.exitCode());
        String[] lines = normalizeNewlines(run.output()).split("\n");
        assertEquals("hi User(Ana), nick=anon", lines[0]);
        assertEquals("nested=[7], blk=20", lines[1]);
        assertEquals("if=User(Ana)|nul=null|nl=null|pt=Point{x=3, y=4}", lines[2]);
        assertEquals("score=99|ok=true", lines[3]);
        assertEquals("esc=\\{raw}", lines[4]);
        assertEquals("lbl=init", lines[5]);
        assertTrue(Long.parseLong(lines[6]) >= 3);
    }

    @Test
    @DisplayName("E2E: Implicit .toString() in '+' / '+=', non-BMP \\u{...} / \\UXXXXXXXX escapes, and raw C strings cr\"...\"")
    void implicitConcatUnicodeAndRawCStringE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);
                extern ulong strlen(byte* s);

                enum Color { RED, GREEN }

                int main() {
                    string a = "id=" + 42 + ", ok=" + false + ", c=" + Color.GREEN;
                    string b = 7 + "!" + 'A';
                    string acc = "list:";
                    acc += 1;
                    acc += ",";
                    acc += null;

                    // Non-BMP Unicode: U+1F600 (4 UTF-8 bytes: F0 9F 98 80) + BMP \\u0041 followed by 'B' ("AB")
                    string u1 = "\\u{1F600}";
                    string u2 = "\\U0001F600";
                    string u3 = "\\u0041B";
                    char ch = '\\u{1F600}';
                    int eqEmoji = (u1 == u2) ? 1 : 0;

                    // Raw C string cr"..." (preserves backslashes and \\{...}, null-terminated byte*)
                    byte* rawPath = cr"C:\\a\\b\\{x}\\n";
                    ulong rawLen = strlen(rawPath);

                    printf(c"%s\\n%s\\n%s\\n%llu|%d|%s|%u\\n%s|%llu\\n",
                            a.cString(), b.cString(), acc.cString(),
                            u1.length, eqEmoji, u3.cString(), (uint) ch,
                            rawPath, rawLen);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "str_concat_unicode_cr");
        assertEquals(0, run.exitCode());
        assertEquals(
                """
                        id=42, ok=false, c=GREEN
                        7!A
                        list:1,null
                        4|1|AB|128512
                        C:\\a\\b\\{x}\\n|12
                        """,
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("E2E: string.fromBytes, string.fromCString, string.buffer, and string.toBytes (including null/empty edge cases)")
    void stringFactoriesAndByteAccess(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(const byte* fmt, object... args);

                int main() {
                    ubyte[] raw = new ubyte[5];
                    raw[0] = (ubyte) 'H';
                    raw[1] = (ubyte) 'e';
                    raw[2] = (ubyte) 'l';
                    raw[3] = (ubyte) 'l';
                    raw[4] = (ubyte) 'o';

                    string s1 = string.fromBytes(raw);
                    string s2 = string.fromBytes(raw[1..4]);
                    string s3 = string.fromBytes((const byte*) raw.buffer, 2);
                    string s4 = string.fromBytes(raw.buffer, 5);
                    string s5 = string.fromCString(c"World!");
                    string sEmpty1 = string.fromCString(null);
                    string sEmpty2 = string.fromBytes((const byte*) null, 0);

                    ubyte[] copied = s5.toBytes();
                    const ubyte* ptr = s1.buffer;

                    printf(c"%s|%s|%s|%s|%s|%llu|%llu|%llu|%u\n",
                            s1.cString(), s2.cString(), s3.cString(), s4.cString(), s5.cString(),
                            sEmpty1.length, sEmpty2.length, copied.length, (uint) ptr[0]);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "str_factories");
        assertEquals(0, run.exitCode(), run.output());
        assertEquals("Hello|ell|He|Hello|World!|0|0|6|72\n", normalizeNewlines(run.output()));
    }
}