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
 * End-to-end and semantic tests for Stage 10B: ARC weak references,
 * atomic weak_lock promotion, automatic nulling after target death,
 * header reclamation, and reference-cycle breaking.
 */
class ArcWeakReferenceTest {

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
    @DisplayName("E2E Weak: safe promotion while alive, automatic nulling when dead, header freed on weak exit")
    void weakPromotionNullingAndHeaderReclamation(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Box {
                    public int v;
                    public Box next;
                    public Box(int v) { this.v = v; }
                    public int doubled() { return this.v * 2; }
                    public Box self() { return this; }
                }

                int main() {
                    {
                        weak Box w = null;
                        {
                            Box strong = new Box(21);
                            w = strong;
                            if (__mar_arc_live_count() != 1) return 1;
                            if (__mar_arc_header_count() != 1) return 2;
                            if (w == null) return 3;
                            if (w.v != 21) return 4;
                            if (w.doubled() != 42) return 5;

                            // Promote weak -> strong
                            Box promoted = w;
                            if (promoted == null || promoted.v != 21) return 6;
                        }
                        // Strong owner exited -> payload dropped immediately (live == 0),
                        // header stays alive until weak reference is released (header == 1)
                        if (__mar_arc_live_count() != 0) return 7;
                        if (__mar_arc_header_count() != 1) return 8;

                        // All weak reads now safely observe null
                        if (w != null) return 9;
                        if (w?.next != null) return 10;
                        if (w?.self() != null) return 11;

                        Box fallback = new Box(99);
                        Box chosen = w ?? fallback;
                        if (chosen.v != 99) return 12;

                        int npeCaught = 0;
                        try {
                            Box boom = w!!;
                        } catch (NullPointerException e) {
                            npeCaught = 1;
                        }
                        if (npeCaught != 1) return 13;
                    }
                    // Weak exited -> 16-byte header freed too
                    if (__mar_arc_live_count() != 0) return 14;
                    if (__mar_arc_header_count() != 0) return 15;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "weak_promotion_nulling");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E Weak: parent-child and self cycles broken cleanly with zero leaks")
    void weakBreaksParentChildAndSelfCycles(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Node {
                    public int id;
                    public Node child;
                    public weak Node parent;
                    public Node(int id) { this.id = id; }
                }

                int main() {
                    {
                        Node root = new Node(1);
                        Node leaf = new Node(2);
                        root.child = leaf;
                        leaf.parent = root;

                        if (leaf.parent == null || leaf.parent.id != 1) return 1;
                        if (__mar_arc_live_count() != 2) return 2;

                        // Self-cycle via weak field
                        root.parent = root;
                        if (root.parent == null || root.parent.id != 1) return 3;
                    }
                    if (__mar_arc_live_count() != 0) return 4;
                    if (__mar_arc_header_count() != 0) return 5;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "weak_cycle_breaking");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E Weak: weak temporary dies immediately, and ??= reclaims dead weak header")
    void weakTemporaryAndCoalescingAssignReclaimsDeadHeader(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Tag {
                    public int id;
                    public Tag(int id) { this.id = id; }
                }

                int main() {
                    {
                        // Temporary has no strong owner -> dies at end of initializer
                        weak Tag w = new Tag(1);
                        if (__mar_arc_live_count() != 0) return 1;
                        if (__mar_arc_header_count() != 1) return 2;
                        if (w != null) return 3;

                        // ??= sees promoted null, overwrites w, and weak-releases the dead header
                        Tag keeper = new Tag(2);
                        w ??= keeper;
                        if (__mar_arc_live_count() != 1) return 4;
                        if (__mar_arc_header_count() != 1) return 5;
                        if (w == null || w.id != 2) return 6;
                    }
                    if (__mar_arc_live_count() != 0) return 7;
                    if (__mar_arc_header_count() != 0) return 8;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "weak_temp_coalesce");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E Weak: weak interface (class & static enum), weak T^, and struct with weak field")
    void weakInterfaceManagedRefAndStructField(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                interface Greeter {
                    public int code();
                }

                class Bot implements Greeter {
                    public int c;
                    public Bot(int c) { this.c = c; }
                    public int code() { return this.c; }
                }

                enum StaticGreeter implements Greeter {
                    ALPHA(77);
                    public int v;
                    StaticGreeter(int v) { this.v = v; }
                    public int code() { return this.v; }
                }

                struct Point {
                    public int x;
                    public Point(int x) { this.x = x; }
                }

                struct WeakHolder {
                    public weak Bot bot;
                }

                int inspectWeakParam(weak Bot b) {
                    return b == null ? -1 : b.c;
                }

                int main() {
                    {
                        weak Greeter wg = null;
                        weak Point^ wp = null;
                        WeakHolder h = {};
                        {
                            Bot b = new Bot(10);
                            Point^ p = new Point(55);
                            wg = b;
                            wp = p;
                            h = { .bot = b };

                            if (wg == null || wg.code() != 10) return 1;
                            if (wp == null || wp.x != 55) return 2;
                            if (h.bot == null || h.bot.c != 10) return 3;
                            if (inspectWeakParam(b) != 10) return 4;
                        }
                        if (__mar_arc_live_count() != 0) return 5;
                        if (wg != null) return 6;
                        if (wp != null) return 7;
                        if (h.bot != null) return 8;

                        // Struct equality compares dead weak field equal to null
                        WeakHolder empty = {};
                        if (!(h == empty)) return 9;

                        // Unmanaged static enum in weak interface remains alive
                        wg = StaticGreeter.ALPHA;
                        if (wg == null || wg.code() != 77) return 10;
                    }
                    if (__mar_arc_live_count() != 0) return 11;
                    if (__mar_arc_header_count() != 0) return 12;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "weak_iface_ref_struct");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: weak modifier rejected on non-ARC types (local, global, parameter)")
    void weakModifierSemanticErrors() throws Exception {
        SemanticModel m = check("""
                weak int g = 1;
                void f(weak int p) {
                    weak double d = 2.0;
                }
                """);
        long e3045Count = m.diagnostics().errors().stream()
                .filter(d -> "E3045".equals(d.code()))
                .count();
        assertEquals(3, e3045Count, "Expected 3 E3045 errors, got: " + m.diagnostics().errors());
    }
}