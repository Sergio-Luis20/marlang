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

class PolishTest {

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
    @DisplayName("E2E: defer runs in LIFO order on block exit, early return, loop break, and exception unwinding with zero ARC leaks")
    void deferLifoAndUnwinding(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                string trace = "";

                void appendTrace(string s) {
                    trace = trace + s;
                }

                int earlyReturnWithDefer() {
                    int val = 10;
                    defer {
                        appendTrace("R1");
                        val = 999;
                    }
                    defer appendTrace("R2");
                    return val;
                }

                void throwWithDefer() {
                    string localMsg = "E";
                    defer appendTrace("1");
                    defer {
                        appendTrace(localMsg + "2");
                    }
                    throw new IllegalArgumentException("fail");
                }

                int main() {
                    {
                        {
                            defer appendTrace("A");
                            if (true) {
                                defer appendTrace("B");
                                appendTrace("0");
                            }
                            defer appendTrace("C");
                        }
                        if (trace != "0BCA") return 1;

                        trace = "";
                        int r = earlyReturnWithDefer();
                        if (r != 10 || trace != "R2R1") return 2;

                        trace = "";
                        for (int i = 0; i < 4; i++) {
                            int cur = i;
                            defer appendTrace("D" + cur);
                            if (i == 2) break;
                        }
                        if (trace != "D0D1D2") return 3;

                        trace = "";
                        int caught = 0;
                        try {
                            throwWithDefer();
                        } catch (IllegalArgumentException e) {
                            appendTrace("C");
                            caught = 1;
                        }
                        if (caught != 1 || trace != "E21C") return 4;

                        trace = "";
                    }
                    if (__mar_arc_live_count() != 0) return 5;
                    if (__mar_arc_header_count() != 0) return 6;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14c_defer");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Nested types (regular, multi-level, enum, nestmate privacy, and inside generic SimpleList<T>)")
    void nestedTypesAndGenerics(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Outer {
                    private static int SECRET = 40;

                    public struct Point {
                        public int x;
                        public int y;
                        public Point(int x, int y) {
                            this.x = x;
                            this.y = y;
                        }
                        public int sumWithSecret() {
                            return this.x + this.y + Outer.SECRET;
                        }
                    }

                    public class Mid {
                        public enum Kind { A, B }
                        public static int tag(Kind k) {
                            return k == Kind.A ? 1 : 2;
                        }
                    }

                    public static Point makePoint(int x, int y) {
                        return Point(x, y);
                    }
                }

                class SimpleList<T> {
                    public class Node {
                        public T value;
                        public Node next;
                        public Node(T value, Node next) {
                            this.value = value;
                            this.next = next;
                        }
                    }

                    private Node head = null;

                    public void pushFront(T v) {
                        this.head = new Node(v, this.head);
                    }

                    public Node headNode() {
                        return this.head;
                    }
                }

                int main() {
                    {
                        Outer.Point p = Outer.makePoint(1, 1);
                        if (p.sumWithSecret() != 42) return 1;

                        Outer.Point p2 = Outer.Point(5, 7);
                        if (p2.x + p2.y != 12) return 2;

                        Outer.Mid.Kind k = Outer.Mid.Kind.B;
                        if (Outer.Mid.tag(k) != 2) return 3;

                        SimpleList<int> list = new SimpleList<int>();
                        list.pushFront(10);
                        list.pushFront(32);
                        SimpleList<int>.Node n = list.headNode();
                        if (n == null || n.next == null) return 4;
                        if (n.value + n.next.value != 42) return 5;
                    }
                    if (__mar_arc_live_count() != 0) return 6;
                    if (__mar_arc_header_count() != 0) return 7;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14c_nested_types");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Variadic FunctionType, (fn)(args) disambiguation, and FlowValidator infinite loops / boolean switch")
    void variadicFnTypeParenCallAndFlow(@TempDir Path tempDir) throws Exception {
        String source = """
                int sumFrom(int base, int... nums) {
                    int total = base;
                    for (ulong i = 0; i < nums.length; i++) {
                        total += nums[i];
                    }
                    return total;
                }

                int inc(int x) { return x + 1; }
                int zero() { return 7; }
                int add(int a, int b) { return a + b; }

                int boolCode(boolean b) {
                    switch (b) {
                        case true -> return 11;
                        case false -> return 22;
                    }
                }

                int findFirstEven(int start) {
                    int cur = start;
                    while (true) {
                        if (cur % 2 == 0) return cur;
                        cur++;
                    }
                }

                int forEver(int start) {
                    int cur = start;
                    for (;;) {
                        if (cur >= 10) return cur;
                        cur += 3;
                    }
                }

                int main() {
                    int(int, int...) fn = sumFrom;
                    if (fn(10) != 10) return 1;
                    if (fn(10, 5, 7, 20) != 42) return 2;
                    int[] arr = new int[2];
                    arr[0] = 3; arr[1] = 4;
                    if (fn(10, arr) != 17) return 3;

                    int() f0 = zero;
                    int(int) f1 = inc;
                    int(int, int) f2 = add;
                    if ((f0)() != 7) return 4;
                    if ((f1)(41) != 42) return 5;
                    if ((f2)(19, 23) != 42) return 6;
                    if ((inc)(9) != 10) return 7;

                    if (boolCode(true) != 11 || boolCode(false) != 22) return 8;
                    if (findFirstEven(7) != 8) return 9;
                    if (forEver(2) != 11) return 10;

                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14c_variadic_flow");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: @Deprecated (W2012), use-before-init (W3011), do-while labeled break outer, and asm dialect/placeholder validation")
    void semanticWarningsAndValidation() throws Exception {
        SemanticModel m1 = check("""
                @Deprecated(message = "use newFn", since = "1.0")
                int oldFn() { return 1; }

                int caller() {
                    return oldFn();
                }

                @SuppressWarnings("deprecated")
                int suppressedCaller() {
                    return oldFn();
                }
                """);
        assertFalse(m1.hasErrors(), "Unexpected errors: " + m1.diagnostics().errors());
        assertEquals(1, m1.diagnostics().warnings().stream().filter(w -> "W2012".equals(w.code())).count(),
                "Expected exactly 1 W2012 warning: " + m1.diagnostics().warnings());

        SemanticModel m2 = check("""
                struct Pt { public int x; public int y; }
                void initPt(Pt* p) { p.x = 1; p.y = 2; }

                int testUseBeforeInit() {
                    Pt p;
                    p.x = 10;
                    p.y = 20;
                    Pt q;
                    initPt(&q);
                    int uninit;
                    int bad = uninit + 1;
                    return p.x + q.x + bad;
                }
                """);
        assertFalse(m2.hasErrors(), "Unexpected errors: " + m2.diagnostics().errors());
        assertEquals(1, m2.diagnostics().warnings().stream().filter(w -> "W3011".equals(w.code())).count(),
                "Expected exactly 1 W3011 warning (only for 'uninit'): " + m2.diagnostics().warnings());

        SemanticModel m3 = check("""
                int badDoWhile(boolean c) {
                    outer: do {
                        while (c) {
                            break outer;
                        }
                        return 1;
                    } while (c);
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(e -> "E4001".equals(e.code())),
                "Expected E4001 when inner loop breaks outer do-while: " + m3.diagnostics().errors());

        SemanticModel m4 = check("""
                void goodAsm(int x) {
                    asm ("intel") volatile { "mov eax, {val}" } with { val => x }
                }
                void badAsm(int x) {
                    asm ("mips") { "nop" }
                    asm ("intel") { "mov eax, {missing}" } with { val => x }
                }
                """);
        assertEquals(2, m4.diagnostics().errors().stream().filter(e -> "E3101".equals(e.code())).count(),
                "Expected 2 E3101 errors for bad asm dialect & missing placeholder: " + m4.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: defer, finally and managed captures during exception unwinding")
    void deferFinallyWithManagedCaptures(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            string trace = "";

            void append(string s) {
                trace = trace + s;
            }

            class Box {
                public string text;
                public Box(string text) {
                    this.text = text;
                }
            }

            int earlyReturn() {
                Box b = new Box("A");
                defer append(b.text);
                defer append("B");

                try {
                    return 42;
                } finally {
                    append("F");
                }
            }

            void throwWithCleanup() {
                Box b = new Box("X");
                defer append(b.text);
                defer append("Y");

                try {
                    throw new IllegalArgumentException("failure");
                } finally {
                    append("F");
                }
            }

            int main() {
                {
                    if (earlyReturn() != 42) return 1;
                    if (trace != "FBA") return 2;

                    trace = "";
                    int caught = 0;
                    try {
                        throwWithCleanup();
                    } catch (IllegalArgumentException e) {
                        if (e.getMessage() != "failure") return 3;
                        caught = 1;
                        append("C");
                    }

                    if (caught != 1 || trace != "FYXC") return 4;
                    trace = "";
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "defer_finally_arc");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: nested defer captures observe the final value of managed locals")
    void deferManagedLocalMutation(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            string trace = "";

            void run() {
                string value = "initial";
                defer {
                    trace = trace + value;
                }

                value = "final-" + 42;
                {
                    string inner = "inner";
                    defer {
                        trace = trace + inner;
                    }
                    inner = "updated-";
                }
            }

            int main() {
                run();
                if (trace != "updated-final-42") return 1;
                trace = "";

                if (__mar_arc_live_count() != 0) return 2;
                if (__mar_arc_header_count() != 0) return 3;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "defer_managed_mutation");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: return cannot escape a defer boundary")
    void deferRejectsEscapingReturn() throws Exception {
        SemanticModel model = check("""
            int f() {
                defer {
                    return 10;
                }
                return 20;
            }
            """);

        assertTrue(
                model.diagnostics().errors().stream()
                        .anyMatch(d -> "E3093".equals(d.code())),
                "Expected E3093: " + model.diagnostics().errors()
        );
    }
}
