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

class Stage3CoreAndEnumTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);
        ClangDriver.ProcessResult link = clang.linkObjectFile(obj, exe);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    @Test
    @DisplayName("is_unsafe() evaluates compile-time safety context, works in const if, unsafe/safe blocks, and @UnsafeCall")
    void isUnsafeEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                int mode() {
                    const if (is_unsafe()) {
                        return 99;
                    } else {
                        return 10;
                    }
                }

                @UnsafeCall
                int mode() {
                    const if (is_unsafe()) {
                        return 20;
                    } else {
                        int dead = "not-compiled";
                        return 0;
                    }
                }

                int main() {
                    if (is_unsafe()) return 1;
                    if (mode() != 10) return 2;

                    const if (is_unsafe()) {
                        int broken = "must be discarded";
                    }

                    boolean insideUnsafe = false;
                    boolean insideNestedSafe = true;
                    int modeInUnsafe = 0;
                    unsafe {
                        insideUnsafe = is_unsafe();
                        modeInUnsafe = mode();
                        const if (is_unsafe()) {
                            int ok = 1;
                            if (ok != 1) return 3;
                        } else {
                            int dead = "discarded";
                        }
                        safe {
                            insideNestedSafe = is_unsafe();
                        }
                    }
                    if (!insideUnsafe || insideNestedSafe || modeInUnsafe != 20) return 4;
                    if (is_unsafe()) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "is_unsafe_e2e");
        assertEquals(0, res.exitCode(), () -> "Exited with " + res.exitCode() + ":\n" + res.output());
    }

    @Test
    @DisplayName("Every enum implicitly implements Enum<E> and Comparable<E> with F-bounded generics and interface boxing")
    void implicitEnumInterfaceEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                enum Color : ubyte {
                    RED = 10,
                    GREEN = 20,
                    BLUE = 30
                }

                <E extends Enum<E>> int sumOrdinals() {
                    E[] vals = E.values();
                    int sum = 0;
                    for (ulong i = 0ul; i < vals.length; i++) {
                        sum += vals[i].ordinal();
                    }
                    return sum;
                }

                <E extends Enum<E>> int compareValues(E a, E b) {
                    return a.compareTo(b);
                }

                <T extends Comparable<T>> boolean isOrdered(T a, T b) {
                    return a.compareTo(b) < 0;
                }

                int main() {
                    if (sumOrdinals<Color>() != 3) return 1;
                    if (compareValues<Color>(Color.RED, Color.BLUE) >= 0) return 2;
                    if (!isOrdered<Color>(Color.RED, Color.GREEN)) return 3;

                    // Boxing enum into Enum<Color> and Comparable<Color>
                    Enum<Color> boxed = Color.GREEN;
                    if (boxed.ordinal() != 1) return 4;
                    if (boxed.name() != "GREEN") return 5;
                    if (boxed.compareTo(Color.RED) <= 0) return 6;

                    Comparable<Color> cmp = Color.RED;
                    if (cmp.compareTo(Color.BLUE) >= 0) return 7;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "enum_iface_e2e");
        assertEquals(0, res.exitCode(), () -> "Exited with " + res.exitCode() + ":\n" + res.output());
    }

    @Test
    @DisplayName("Non-enum types fail F-bounded Enum<E> generic constraint")
    void nonEnumRejectedForEnumBound() throws Exception {
        String src = """
                struct NotAnEnum { int x; }
                <E extends Enum<E>> int count() { return 0; }
                void test() {
                    count<NotAnEnum>();
                }
                """;
        SemanticModel m = check(src);
        assertTrue(m.hasErrors(), "Expected bound error for non-enum type in <E extends Enum<E>>");
    }
}
