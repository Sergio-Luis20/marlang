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

/**
 * End-to-end tests for Stage 14e-1 (Exception Stack Traces):
 * - Per-thread {@code thread_local} shadow call stack across functions, methods, constructors, and lambdas;
 * - {@code StackTraceElement} ({@code functionName}, {@code moduleName}, {@code fileName}, {@code line}, {@code toString()});
 * - {@code Throwable.getStackTrace()}, {@code fillInStackTrace()}, {@code formatStackTrace()}, {@code printStackTrace()};
 * - Built-in runtime exceptions (NPE, IndexOutOfBounds) capturing the exact throw site;
 * - {@code Suppressed:} and {@code Caused by:} chains + {@code @__mar_uncaught_exception} full trace output;
 * - Zero ARC leaks on repeated captures, formatting, and stderr printing.
 */
class StackTraceTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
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

    @Test
    @DisplayName("E2E: Stack trace capture across functions, methods, lambdas, runtime traps, fillInStackTrace, Suppressed/Cause, printStackTrace, zero ARC leaks")
    void stackTraceEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Worker {
                    public void leaf() {
                        throw new IllegalArgumentException("bad input");
                    }

                    public void runViaLambda() {
                        void()^ fn = () -> {
                            this.leaf();
                        };
                        fn();
                    }
                }

                void middle(Worker w) {
                    w.runViaLambda();
                }

                void triggerOob() {
                    int[] arr = new int[2];
                    int x = arr[10];
                }

                int main() {
                    {
                        // 1. Multi-frame user exception across main -> middle -> Worker.runViaLambda -> Worker.<lambda> -> Worker.leaf
                        Worker w = new Worker();
                        int ok1 = 0;
                        try {
                            middle(w);
                        } catch (IllegalArgumentException e) {
                            StackTraceElement[] trace = e.getStackTrace();
                            if (trace.length != 5UL) return 1;
                            if (trace[0].functionName != "Worker.leaf" || trace[0].line <= 0) return 2;
                            if (trace[1].functionName != "Worker.<lambda>") return 3;
                            if (trace[2].functionName != "Worker.runViaLambda") return 4;
                            if (trace[3].functionName != "middle") return 5;
                            if (trace[4].functionName != "main") return 6;
                            if (trace[0].toString() != "Worker.leaf:" + trace[0].line) return 7;

                            // Print formatted stack trace with a cause and suppressed exception to stderr
                            Exception root = new Exception("root cause");
                            Exception wrapped = new Exception("outer failure", root);
                            wrapped.addSuppressed(e);
                            string fmt = wrapped.formatStackTrace();
                            if (fmt.length < 40UL) return 8;
                            wrapped.printStackTrace();
                            ok1 = 1;
                        }
                        if (ok1 != 1) return 9;

                        // 2. Runtime built-in exception (IndexOutOfBoundsException) captures exact throw site
                        int ok2 = 0;
                        try {
                            triggerOob();
                        } catch (IndexOutOfBoundsException e) {
                            StackTraceElement[] trace = e.getStackTrace();
                            if (trace.length != 2UL) return 10;
                            if (trace[0].functionName != "triggerOob") return 11;
                            if (trace[1].functionName != "main") return 12;
                            ok2 = 1;
                        }
                        if (ok2 != 1) return 13;

                        // 3. fillInStackTrace() recaptures cleanly without leaking previous buffer
                        Exception ex = new Exception("reused");
                        ex.fillInStackTrace();
                        ex.fillInStackTrace();
                        StackTraceElement[] t3 = ex.getStackTrace();
                        if (t3.length != 1UL || t3[0].functionName != "main") return 14;
                    }
                    if (__mar_arc_live_count() != 0) return 15;
                    if (__mar_arc_header_count() != 0) return 16;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14e1_trace");
        assertEquals(0, res.exitCode(), res.output());
        assertTrue(res.output().contains("core.Exception: outer failure"), "Expected outer exception header:\n" + res.output());
        assertTrue(res.output().contains("Suppressed: core.IllegalArgumentException: bad input"), "Expected Suppressed section:\n" + res.output());
        assertTrue(res.output().contains("at Worker.leaf:"), "Expected Worker.leaf frame:\n" + res.output());
        assertTrue(res.output().contains("Caused by: core.Exception: root cause"), "Expected Caused by section:\n" + res.output());
    }

    @Test
    @DisplayName("E2E: Uncaught exception prints full formatted stack trace to stderr and exits with code 1")
    void uncaughtExceptionPrintsFullStackTrace(@TempDir Path tempDir) throws Exception {
        String source = """
                void deepBoom() {
                    throw new IllegalArgumentException("fatal crash");
                }
                void caller() {
                    deepBoom();
                }
                int main() {
                    caller();
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14e1_uncaught");
        assertNotEquals(0, res.exitCode(), "Expected non-zero exit code for uncaught exception");
        assertTrue(res.output().contains("core.IllegalArgumentException: fatal crash"),
                "Missing uncaught header:\n" + res.output());
        assertFalse(res.output().contains("Uncaught exception:"),
                "Should not include 'Uncaught exception:' prefix:\n" + res.output());
        assertTrue(res.output().contains("at deepBoom:2"), "Missing deepBoom:2 frame:\n" + res.output());
        assertTrue(res.output().contains("at caller:5"), "Missing caller:5 frame:\n" + res.output());
        assertTrue(res.output().contains("at main:8"), "Missing main:8 frame:\n" + res.output());
    }
}
