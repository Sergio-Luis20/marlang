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
 * End-to-end and semantic tests for Stage 14d-3:
 * - Granular type qualifiers: {@code const T*}, {@code T* const}, {@code const T* const},
 *   {@code &c -> const T*}, {@code const T[]}, {@code Slice<const T>}, {@code weak User[]}, {@code weak User[N]};
 * - Native stack optional {@code T?} (restricted to non-nullable value types):
 *   boxing/unboxing, {@code == null}/{@code != null}/{@code ==}, {@code ??}, {@code ??=}, {@code !},
 *   {@code ?.} producing {@code T?} ({@code u?.age}, {@code sp?.length}, {@code optPt?.x}),
 *   ARC-managed {@code string?}/{@code int[]?} with zero leaks, and {@code x is int ? 1 : 2} disambiguation.
 */
class QualifiersAndOptionalTest {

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
    @DisplayName("E2E: Granular const T*, T* const, const T* const, &c -> const T*, Slice<const T>, and weak User[] / weak User[N] ARC")
    void granularQualifiersEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Node {
                    public int id;
                    public Node(int id) { this.id = id; }
                }

                int readConstPtr(const int* p) {
                    return *p;
                }

                int sumConstSlice(const int[] s) {
                    int total = 0;
                    for (ulong i = 0; i < s.length; i++) {
                        total += s[i];
                    }
                    return total;
                }

                const int* identityConstPtr(const int* p) {
                    return p;
                }

                int main() {
                    {
                        const int c = 42;
                        const int* cp = &c;
                        if (*cp != 42) return 1;
                        if (readConstPtr(cp) != 42) return 2;
                        if (*identityConstPtr(&c) != 42) return 3;

                        int m = 10;
                        cp = &m;
                        if (*cp != 10) return 4;

                        int* const fixedPtr = &m;
                        *fixedPtr = 99;
                        if (m != 99) return 5;

                        const int* const frozen = &c;
                        if (*frozen != 42) return 6;

                        int[] nums = new int[3];
                        nums[0] = 10; nums[1] = 20; nums[2] = 12;
                        if (sumConstSlice(nums) != 42) return 7;
                        Slice<const int> roView = nums;
                        if (roView[0] + roView[1] + roView[2] != 42) return 8;

                        weak Node[] refs = new weak Node[2];
                        Node survivor = new Node(7);
                        refs[0] = survivor;
                        {
                            Node temp = new Node(99);
                            refs[1] = temp;
                            if (refs[1] == null || refs[1].id != 99) return 9;
                        }
                        if (refs[1] != null) return 10;
                        if (refs[0] == null || refs[0].id != 7) return 11;

                        weak Node[2] fixedRefs;
                        fixedRefs[0] = survivor;
                        {
                            Node ephem = new Node(55);
                            fixedRefs[1] = ephem;
                            if (fixedRefs[1] == null || fixedRefs[1].id != 55) return 12;
                        }
                        if (fixedRefs[1] != null) return 13;
                        if (fixedRefs[0] == null || fixedRefs[0].id != 7) return 14;
                    }
                    if (__mar_arc_live_count() != 0) return 15;
                    if (__mar_arc_header_count() != 0) return 16;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d3_qualifiers");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: Native stack optional T? (primitives, structs, strings, safe navigation ?., ??, ??=, !, zero ARC leaks)")
    void stackOptionalEndToEnd(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                struct Pt {
                    public int x;
                    public int y;
                    public Pt(int x, int y) {
                        this.x = x;
                        this.y = y;
                    }
                    public int sum() {
                        return this.x + this.y;
                    }
                }

                class User {
                    public int age;
                    public string name;
                    public User(int age, string name) {
                        this.age = age;
                        this.name = name;
                    }
                    public int nextAge() {
                        return this.age + 1;
                    }
                }

                int? findPositive(int v) {
                    if (v > 0) return v;
                    return null;
                }

                int main() {
                    {
                        int? a = null;
                        int? b = 42;
                        if (a != null || b == null) return 1;
                        if (b != 42 || a == 42) return 2;
                        if (a == b) return 3;
                        if ((a ?? 99) != 99) return 4;
                        if ((b ?? 99) != 42) return 5;
                        if (b! != 42) return 6;

                        a ??= 15;
                        if (a == null || a! != 15) return 7;
                        a ??= 999;
                        if (a! != 15) return 8;

                        int? f1 = findPositive(10);
                        int? f2 = findPositive(-3);
                        if ((f1 ?? 0) != 10 || (f2 ?? -1) != -1) return 9;

                        User u = new User(29, "Mar");
                        User nilUser = null;
                        int? uAge = u?.age;
                        int? nilAge = nilUser?.age;
                        if ((uAge ?? 0) != 29 || nilAge != null) return 10;
                        if ((nilUser?.nextAge() ?? 100) != 100) return 11;
                        if ((u?.nextAge() ?? 0) != 30) return 12;

                        string? optName = u?.name;
                        string? nilName = nilUser?.name;
                        if ((optName?.length ?? 0UL) != 3UL) return 13;
                        if ((nilName?.length ?? 99UL) != 99UL) return 14;
                        if (optName.toString() != "Mar" || nilName.toString() != "null") return 15;

                        string s = "hello";
                        string* sp = &s;
                        string* nilSp = null;
                        if ((sp?.length ?? 0UL) != 5UL) return 16;
                        if ((nilSp?.length ?? 77UL) != 77UL) return 17;

                        Pt? pSome = Pt(12, 30);
                        Pt? pNone = null;
                        if ((pSome?.x ?? 0) != 12) return 18;
                        if ((pSome?.sum() ?? 0) != 42) return 19;
                        if ((pNone?.x ?? -1) != -1) return 20;
                        if ((pNone?.sum() ?? -1) != -1) return 21;

                        int npe = 0;
                        try {
                            int? empty = null;
                            int boom = empty!;
                        } catch (NullPointerException e) {
                            npe = 1;
                        }
                        if (npe != 1) return 22;

                        object obj = u;
                        int tern = obj is User ? 1 : 2;
                        if (tern != 1) return 23;

                        string? dynStr = "A" + "B" + u.age;
                        if ((dynStr ?? "") != "AB29") return 24;
                    }
                    if (__mar_arc_live_count() != 0) return 25;
                    if (__mar_arc_header_count() != 0) return 26;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage14d3_optional");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: enforce const correctness (E3030/E3048), weak element validation (E3045), and T? value-only restriction (E1012)")
    void semanticChecks() throws Exception {
        SemanticModel m1 = check("""
                void f() {
                    const int c = 1;
                    const int* cp = &c;
                    *cp = 2;
                    cp[0] = 3;
                    int x = 1;
                    int* const fp = &x;
                    fp = &x;
                    int[] arr = new int[2];
                    const int[] ro = arr;
                    ro[0] = 5;
                }
                """);
        assertEquals(4, m1.diagnostics().errors().stream().filter(e -> "E3030".equals(e.code())).count(),
                "Expected 4 E3030 errors: " + m1.diagnostics().errors());

        SemanticModel m2 = check("""
                void f() {
                    const int c = 1;
                    const int* cp = &c;
                    int* mp = cp;
                    void* vp = cp;
                }
                """);
        assertEquals(2, m2.diagnostics().errors().stream().filter(e -> "E3048".equals(e.code())).count(),
                "Expected 2 E3048 errors for dropping const: " + m2.diagnostics().errors());

        SemanticModel m3 = check("""
                void f() {
                    weak int[] bad = null;
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(e -> "E3045".equals(e.code())),
                "Expected E3045 for weak int[]: " + m3.diagnostics().errors());

        SemanticModel m4 = check("""
                class User { }
                void f() {
                    User? u = null;
                    int*? p = null;
                    object? o = null;
                    int?? d = null;
                    void? v = null;
                }
                """);
        assertEquals(5, m4.diagnostics().errors().stream().filter(e -> "E1012".equals(e.code())).count(),
                "Expected 5 E1012 errors for invalid T?: " + m4.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: generic optional values, zero, null and coalescing")
    void genericOptionalValues(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            <T> T? identity(T? value) {
                return value;
            }

            int main() {
                {
                    int? missing = null;
                    int? zero = 0;
                    int? answer = 42;

                    if (missing != null || zero == null) return 1;
                    if ((missing ?? 7) != 7) return 2;
                    if ((zero ?? 7) != 0) return 3;
                    if ((answer ?? 7) != 42) return 4;

                    int? a = identity<int>(answer);
                    int? b = identity<int>(missing);

                    if (a == null || a! != 42) return 5;
                    if (b != null) return 6;

                    missing ??= 21;
                    missing ??= 99;
                    if (missing! != 21) return 7;

                    long? widened = (long?) answer;
                    if (widened == null || widened! != 42L) return 8;

                    long? emptyWide = (long?) b;
                    if (emptyWide != null) return 9;
                }

                if (__mar_arc_live_count() != 0) return 10;
                if (__mar_arc_header_count() != 0) return 11;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "optional_generic_conversion");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: optional managed values and weak references do not retain targets")
    void optionalAndWeakLifetime(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            class Node {
                public int id;
                public Node(int id) {
                    this.id = id;
                }
            }

            int main() {
                {
                    weak Node[] observers = new weak Node[1];

                    {
                        Node owner = new Node(42);
                        observers[0] = owner;

                        int? id = observers[0]?.id;
                        if (id == null || id! != 42) return 1;
                    }

                    if (observers[0] != null) return 2;

                    int? absent = observers[0]?.id;
                    if (absent != null) return 3;
                    if ((absent ?? 17) != 17) return 4;
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "optional_weak_lifetime");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: optional managed values survive copies and conversions")
    void optionalManagedCopyAndConversion(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            string? makeText() {
                string? text = "value-" + 42;
                return text;
            }

            int main() {
                {
                    string? original = makeText();
                    string? copy = original;

                    original = null;
                    if (original != null) return 1;
                    if (copy == null || copy! != "value-42") return 2;
                    boolean flag = true;
                    if (!(!!flag)) return 3;

                    string fallback = original ?? "fallback";
                    if (fallback != "fallback") return 3;

                    copy = null;
                    if (fallback != "fallback") return 4;
                }

                if (__mar_arc_live_count() != 0) return 5;
                if (__mar_arc_header_count() != 0) return 6;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "optional_managed_copy");

        assertEquals(0, res.exitCode(), res.output());
    }
}
