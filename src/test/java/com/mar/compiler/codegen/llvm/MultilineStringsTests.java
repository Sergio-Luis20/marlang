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

class MultilineStringsTests {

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

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Unexpected semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O2);

        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    @Test
    @DisplayName("E2E: multiline text blocks preserve content and indentation")
    void multilineTextBlockContent(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                string s = \"""
                    first
                      second
                    third
                    \""";

                printf(c"[%s]\\n", s.cString());
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "multiline_content");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[first\n  second\nthird]\n",
                normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: multiline interpolation on the same and different lines")
    void multilineInterpolation(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                string a = "Alice";
                string b = "Bob";

                string s = \"""
                    \\{a} and \\{b}
                    \\{b}
                    \\{a}
                    \""";

                printf(c"[%s]\\n", s.cString());
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "multiline_interpolation");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[Alice and Bob\nBob\nAlice]\n",
                normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: multiline line continuation")
    void multilineContinuation(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);
                int main() {
                    string s = ""\"
                        hello\\
                        world
                        ""\";
                    printf(c"[%s]\\n", s.cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "multiline_continuation");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[helloworld]\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: raw multiline strings preserve escapes and interpolation markers")
    void rawMultilineString(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);
                int main() {
                    string s = r""\"
                        C:\\Users\\test
                        \\{name}
                        ""\";
                    printf(c"[%s]\\n", s.cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "raw_multiline");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[C:\\Users\\test\n\\{name}]\n",
                normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: multiline text block with trailing newline")
    void multilineTrailingNewline(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                string s = \"""
                    hello

                    \""";

                printf(c"[%s]\\n", s.cString());
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "multiline_trailing_newline");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[hello\n]\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: line continuation immediately before interpolation")
    void continuationBeforeInterpolation(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);
                int main() {
                    string name = "world";
                    string s = ""\"
                        hello\\
                        \\{name}
                        ""\";
                    printf(c"[%s]\\n", s.cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "continuation_interpolation");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("[helloworld]\n", normalizeNewlines(res.output()));
    }
}
