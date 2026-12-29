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

import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for built-in {@code Comparable<T>} conformance on primitives and
 * {@code string} (direct calls, monomorphized {@code <T extends Comparable<T>>} generics,
 * interface boxing, floating-point total order with {@code NaN}/{@code -0.0}) and
 * {@code Comparator<T>} default combinators ({@code reversed()}, {@code thenComparing(...)}).
 */
class BuiltInComparableAndComparatorTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(new StringReader(source))) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    @Test
    @DisplayName("E2E: Built-in Comparable<T> (integers, floats/NaN/decimal, char, boolean, string, generics, boxing) and Comparator<T> combinators")
    void builtInComparableAndComparatorEndToEnd(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        String source = """
                <T extends Comparable<T>> int cmpGeneric(T a, T b) {
                    return a.compareTo(b);
                }

                <T extends Comparable<T>> T maxOf(T a, T b) {
                    return a.compareTo(b) >= 0 ? a : b;
                }

                int compareBoxedInt(Comparable<int> c, int other) {
                    return c.compareTo(other);
                }

                int compareBoxedStr(Comparable<string> c, string other) {
                    return c.compareTo(other);
                }

                struct Pair {
                    public int first;
                    public int second;
                    public Pair(int f, int s) { this.first = f; this.second = s; }
                }

                int main() {
                    // 1. Direct & generic signed/unsigned integer compareTo (overflow-free!)
                    if (int.MIN_VALUE.compareTo(int.MAX_VALUE) >= 0) return 1;
                    if (int.MAX_VALUE.compareTo(int.MIN_VALUE) <= 0) return 2;
                    if (42.compareTo(42) != 0) return 3;
                    if (cmpGeneric<ulong>(10ul, 20ul) >= 0) return 4;
                    if (cmpGeneric<cent>(cent.MIN_VALUE, cent.MAX_VALUE) >= 0) return 5;
                    if (maxOf(10, 25) != 25) return 6;

                    // 2. char & boolean
                    if ('a'.compareTo('z') >= 0) return 7;
                    if (false.compareTo(true) >= 0) return 8;
                    if (true.compareTo(true) != 0) return 9;

                    // 3. Floating-point total order (-0.0 == +0.0, NaN > +Inf, NaN == NaN)
                    if ((-0.0).compareTo(0.0) != 0) return 10;
                    if (double.POS_INF.compareTo(double.NAN) >= 0) return 11;
                    if (double.NAN.compareTo(double.POS_INF) <= 0) return 12;
                    if (double.NAN.compareTo(double.NAN) != 0) return 13;
                    if ((1.5f).compareTo(2.5f) >= 0) return 14;
                    if ((2.5h).compareTo(1.5h) <= 0) return 15;
                    if ((1.0m).compareTo(2.0m) >= 0) return 16;
                    if (decimal.POS_INF.compareTo(decimal.NAN) >= 0) return 17;
                    if (decimal.NAN.compareTo(decimal.NAN) != 0) return 18;

                    // 4. string lexicographic compareTo
                    if ("apple".compareTo("banana") >= 0) return 19;
                    if ("banana".compareTo("apple") <= 0) return 20;
                    if ("abc".compareTo("abcd") >= 0) return 21;
                    if ("abc".compareTo("abc") != 0) return 22;
                    if (maxOf("alpha", "omega") != "omega") return 23;

                    // 5. Interface boxing to Comparable<int> and Comparable<string>
                    Comparable<int> bi = 100;
                    if (compareBoxedInt(bi, 50) <= 0) return 24;
                    if (compareBoxedInt(bi, 100) != 0) return 25;
                    Comparable<string> bs = "beta";
                    if (compareBoxedStr(bs, "gamma") >= 0) return 26;

                    // 6. Comparator<T> SAM default combinators: reversed() & thenComparing()
                    Comparator<int> asc = (int a, int b) -> a.compareTo(b);
                    Comparator<int> desc = asc.reversed();
                    if (desc.compare(10, 20) <= 0) return 27;
                    if (desc.compare(20, 10) >= 0) return 28;

                    Comparator<Pair> byFirst = (Pair a, Pair b) -> a.first.compareTo(b.first);
                    Comparator<Pair> bySecond = (Pair a, Pair b) -> a.second.compareTo(b.second);
                    Comparator<Pair> combined = byFirst.thenComparing(bySecond);
                    if (combined.compare(Pair(1, 5), Pair(1, 9)) >= 0) return 29;
                    if (combined.compare(Pair(2, 1), Pair(1, 9)) <= 0) return 30;
                    if (combined.reversed().compare(Pair(1, 5), Pair(1, 9)) <= 0) return 31;

                    return 0;
                }
                """;

        List<Statement> stmts = parse(source);
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve("builtin_comparable" + objExt);
        Path exe = tempDir.resolve("builtin_comparable");
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);
        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output());
        ClangDriver.ProcessResult run = clang.runExecutable(exe);
        assertEquals(0, run.exitCode(), () -> "Unexpected exit code " + run.exitCode() + ":\n" + run.output());
    }
}
