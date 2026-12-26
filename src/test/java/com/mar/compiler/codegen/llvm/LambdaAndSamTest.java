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
 * End-to-end and semantic tests for Stage 14a:
 * - Java-style lambdas ({@code () -> ...}, {@code x -> ...}, {@code (a, b) -> ...}, {@code (int a) -> { ... }});
 * - Direct function pointer ({@code Ret(P...)}) for non-capturing lambdas and managed delegates ({@code Ret(P...)^}) for closures;
 * - Safe mutable variable capture via ARC heap cells (surviving stack frame exit, nested lambdas, ARC objects, per-iteration {@code for} snapshots);
 * - Capturing {@code this} inside classes and interfaces;
 * - Built-in SAM interfaces ({@code Runnable}, {@code Consumer<T>}, {@code Predicate<T>}, {@code Function<A, B>}, {@code Supplier<T>})
 *   and custom SAM interfaces (including with {@code default} methods), plus generic call inference;
 * - Zero interaction conflicts with {@code switch} arrow cases ({@code case X -> ...});
 * - Reserved keywords {@code async} and {@code await}.
 */
class LambdaAndSamTest {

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

    @Test
    @DisplayName("E2E: Non-capturing lambdas, direct function pointers, delegates, and switch arrow coexistence")
    void nonCapturingLambdasAndFunctionPointers(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                enum Mode { ADD, MUL }

                int applyBinary(int a, int b, int(int, int) op) {
                    return op(a, b);
                }

                int main() {
                    {
                        // 1. Explicitly typed lambda -> raw function pointer (zero heap alloc!)
                        int(int, int) add = (int a, int b) -> a + b;
                        if (add(10, 32) != 42) return 1;
                        if (__mar_arc_live_count() != 0) return 2;

                        // 2. Contextual type inference for untyped lambda in variable and call argument
                        int(int) square = x -> x * x;
                        if (square(7) != 49) return 3;
                        if (applyBinary(6, 7, (a, b) -> a * b) != 42) return 4;

                        // 3. Block body with multiple returns & immediately invoked lambda
                        int(int) abs = x -> {
                            if (x < 0) return -x;
                            return x;
                        };
                        if (abs(-15) != 15 || abs(8) != 8) return 5;
                        int imm = ((int a, int b) -> a - b)(100, 58);
                        if (imm != 42) return 6;

                        // 4. Raw function pointer promotes seamlessly to managed delegate
                        int(int, int)^ del = (a, b) -> a + b * 2;
                        if (del(10, 5) != 20) return 7;

                        // 5. Switch arrow syntax 'case ADD -> ...' still works without colliding with 'x -> ...'
                        Mode m = Mode.MUL;
                        int sw = 0;
                        switch (m) {
                            case ADD -> sw = applyBinary(3, 4, (x, y) -> x + y);
                            case MUL -> sw = applyBinary(3, 4, (x, y) -> x * y);
                        }
                        if (sw != 12) return 8;
                    }
                    if (__mar_arc_live_count() != 0) return 9;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14a_basic_lambdas");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Mutable ARC capture cells survive stack frame exit, support nested closures, ARC objects, and per-iteration for-loop snapshots")
    void mutableArcCaptureCellsAndClosures(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Tag {
                    public int id;
                    public Tag(int id) { this.id = id; }
                }

                // Returns an escaping closure whose captured mutable parameter lives in an ARC heap cell!
                int()^ makeCounter(int start) {
                    return () -> {
                        start++;
                        return start;
                    };
                }

                // Nested lambda mutating outer local + ARC object capture
                int()^ makeNestedAccumulator(int seed) {
                    int total = seed;
                    Tag tag = new Tag(10);
                    int(int)^ step = (int delta) -> {
                        int()^ inner = () -> {
                            total += delta + tag.id;
                            return total;
                        };
                        return inner();
                    };
                    return () -> step(5);
                }

                int main() {
                    {
                        // 1. Escaping counter closure (stack frame of makeCounter is gone!)
                        int()^ c1 = makeCounter(10);
                        int()^ c2 = makeCounter(100);
                        if (c1() != 11 || c1() != 12) return 1;
                        if (c2() != 101 || c1() != 13) return 2;

                        // 2. Shared mutation between outer function and lambda (both directions!)
                        int shared = 5;
                        int()^ readShared = () -> shared;
                        void(int)^ addShared = d -> { shared += d; };
                        shared = 20;
                        if (readShared() != 20) return 3;
                        addShared(7);
                        if (shared != 27 || readShared() != 27) return 4;

                        // 3. Escaping nested closure capturing mutable local + ARC class instance
                        int()^ acc = makeNestedAccumulator(1);
                        if (acc() != 16 || acc() != 31) return 5; // +15 each call

                        // 4. Per-iteration snapshot for 'for'-loop header variable only read by lambdas
                        int()^[] getters = new int()^[4];
                        for (int i = 0; i < 4; i++) {
                            getters[i] = () -> i * 10;
                        }
                        if (getters[0]() != 0 || getters[1]() != 10 || getters[2]() != 20 || getters[3]() != 30) return 6;

                        // 5. Capturing mutable string in closure (ARC-managed inner value in capture cell!)
                        string log = "start";
                        void(string)^ append = s -> { log = log + ":" + s; };
                        append("a");
                        append("b");
                        if (log != "start:a:b") return 7;
                    }
                    if (__mar_arc_live_count() != 0) return 8;
                    if (__mar_arc_header_count() != 0) return 9;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14a_mutable_captures");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Built-in SAM interfaces (Runnable, Consumer, Predicate, Function, Supplier), custom SAM with default methods, 'this' capture, and generic inference")
    void samInterfacesThisCaptureAndGenerics(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                interface IntReducer {
                    int combine(int a, int b);
                    default int combineTwice(int a, int b) {
                        return combine(combine(a, b), b);
                    }
                }

                class Adder {
                    private int bias;
                    public Adder(int bias) { this.bias = bias; }

                    public Function<int, int> makeFn() {
                        // Captures 'this' (ARC-retained!) and converts directly to Function<int, int>
                        return x -> x + this.bias;
                    }

                    public Runnable makeBumpTask(int delta) {
                        return () -> { this.bias += delta; };
                    }
                }

                <T> void forEach(T[] items, Consumer<T> action) {
                    for (ulong i = 0; i < items.length; i++) {
                        action.accept(items[i]);
                    }
                }

                <T> int countIf(T[] items, Predicate<T> pred) {
                    int n = 0;
                    for (ulong i = 0; i < items.length; i++) {
                        if (pred.test(items[i])) n++;
                    }
                    return n;
                }

                <A, B> B transform(A value, Function<A, B> mapper) {
                    return mapper.apply(value);
                }

                <T> T supply(Supplier<T> s) {
                    return s.get();
                }

                int namedDouble(int x) { return x * 2; }

                int main() {
                    {
                        // 1. Runnable with mutable capture
                        int ran = 0;
                        Runnable r = () -> { ran += 42; };
                        r.run();
                        if (ran != 42) return 1;

                        // 2. Generic calls with untyped lambdas for Consumer<T>, Predicate<T>, Function<A, B>, Supplier<T>
                        int[] nums = new int[5];
                        nums[0] = 1; nums[1] = 2; nums[2] = 3; nums[3] = 4; nums[4] = 5;

                        int sum = 0;
                        forEach(nums, x -> { sum += x; });
                        if (sum != 15) return 2;

                        int evens = countIf(nums, x -> x % 2 == 0);
                        if (evens != 2) return 3;

                        // Function<int, string> inferred from both argument type (int) and lambda body (string)!
                        string label = transform(42, n -> "v=" + n);
                        if (label != "v=42") return 4;

                        // Supplier<int> with non-capturing & capturing lambdas
                        int s1 = supply(() -> 99);
                        int s2 = supply(() -> sum + 5);
                        if (s1 != 99 || s2 != 20) return 5;

                        // 3. Named function pointer directly assigned to SAM interface
                        Function<int, int> fnRef = namedDouble;
                        if (fnRef.apply(21) != 42) return 6;

                        // 4. Custom SAM interface with default method
                        IntReducer red = (a, b) -> a + b;
                        if (red.combine(3, 4) != 7 || red.combineTwice(3, 4) != 11) return 7;

                        // 5. Capturing 'this' in class method and returning escaping Function / Runnable
                        Function<int, int> adderFn = null;
                        Runnable bump = null;
                        {
                            Adder a = new Adder(10);
                            adderFn = a.makeFn();
                            bump = a.makeBumpTask(5);
                        }
                        // Local 'a' exited scope, but both closures keep Adder alive via ARC!
                        if (adderFn.apply(7) != 17) return 8;
                        bump.run();
                        if (adderFn.apply(7) != 22) return 9;
                    }
                    if (__mar_arc_live_count() != 0) return 10;
                    if (__mar_arc_header_count() != 0) return 11;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14a_sam_and_generics");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: uninferred lambda parameter (E3099), arity mismatch (E3075), missing return (E4001), and reserved async/await")
    void semanticLambdaErrorsAndReservedKeywords() throws Exception {
        // 1. Untyped lambda without target type -> E3099
        SemanticModel m1 = check("""
                void test() {
                    var f = x -> x + 1;
                }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E3099".equals(d.code())),
                "Expected E3099 for untyped lambda without target type, got: " + m1.diagnostics().errors());

        // 2. Arity mismatch -> E3075
        SemanticModel m2 = check("""
                void test() {
                    Function<int, int> f = (a, b) -> a + b;
                }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E3075".equals(d.code())),
                "Expected E3075 for lambda arity mismatch, got: " + m2.diagnostics().errors());

        // 3. Block lambda missing return on path -> E4001
        SemanticModel m3 = check("""
                void test() {
                    Function<int, int> f = x -> {
                        if (x > 0) return 1;
                    };
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E4001".equals(d.code())),
                "Expected E4001 for missing return in block lambda, got: " + m3.diagnostics().errors());

        // 4. 'async' and 'await' are reserved keywords in TokenType
        try (Lexer lexer = new Lexer("async await")) {
            var toks = lexer.getTokens();
            assertEquals(com.mar.compiler.TokenType.KW_ASYNC, toks.get(0).type());
            assertEquals(com.mar.compiler.TokenType.KW_AWAIT, toks.get(1).type());
        }
    }
}
