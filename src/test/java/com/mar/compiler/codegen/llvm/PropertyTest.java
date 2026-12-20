package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.ClassDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.PropertyDeclarationStatement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PropertyTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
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

    private static Path writeFile(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n");
    }

    // ==================== 1. Parser & Semantic Rules ====================

    @Nested
    @DisplayName("Parser & Semantics: Properties ('get', 'set', 'field', '=>')")
    class PropertySemanticTests {

        @Test
        @DisplayName("Parses auto, expression-bodied, block-bodied, mixed, and initialized properties cleanly")
        void parsesAllPropertyForms() throws Exception {
            List<Statement> stmts = parse("""
                    class Hero {
                        public int hp { get; private set; } = 100;
                        public int maxHp { get; } = 200;
                        public int armor {
                            get => field;
                            set => field = value < 0 ? 0 : value;
                        } = 10;
                        public int effectiveHp => this.hp + this.armor;
                        public int bonus {
                            get { return field * 2; }
                            set { field = value; }
                        }
                    }
                    """);
            ClassDeclarationStatement cls = assertInstanceOf(ClassDeclarationStatement.class, stmts.getFirst());
            assertEquals(5, cls.members().size());
            for (Statement m : cls.members()) {
                assertInstanceOf(PropertyDeclarationStatement.class, m);
            }

            assertThrows(SyntaxException.class, () -> parse("class Bad { int x { foo; } }"));
            assertThrows(SyntaxException.class, () -> parse("class Bad { int x { get } }"));
        }

        @Test
        @DisplayName("Rejects invalid property declarations (empty, duplicate accessors, bad modifiers, backing field rules)")
        void rejectsInvalidPropertyDeclarations() throws Exception {
            // Empty property or duplicate get/set -> E2067
            assertHasError(analyze("class C { public int x {} }"), "E2067");
            assertHasError(analyze("class C { public int x { get; get; } }"), "E2067");
            assertHasError(analyze("class C { public int x { set; set; } }"), "E2067");

            // Initializer without backing field -> E2067
            assertHasError(analyze("class C { public int x { get => 1; } = 5; }"), "E2067");

            // Both accessors specifying access modifier, or less restrictive accessor -> E2067
            assertHasError(analyze("class C { public int x { internal get; private set; } }"), "E2067");
            assertHasError(analyze("class C { private int x { public get; } }"), "E2067");

            // Backing field forbidden in interface (E2044), union, record, and enum instance properties (E2067)
            assertHasError(analyze("interface I { int x { get => field; } }"), "E2044");
            assertHasError(analyze("union U { int a; public int x { get; set; } }"), "E2067");
            assertHasError(analyze("record struct R { int a; public int x { get; set; } }"), "E2067");
            assertHasError(analyze("enum E { A; public int x { get; set; } }"), "E2067");

            // void / var property & conflict with field
            assertHasError(analyze("class C { public void x { get; } }"), "E2015");
            assertHasError(analyze("class C { public var x { get => 1; } }"), "E2031");
            assertHasError(analyze("class C { int x; public int x { get => 1; } }"), "E2031");

            // Abstract property missing implementation -> E2048
            assertHasError(analyze("""
                    interface I { int x { get; set; } }
                    class C implements I {
                        @Override public int x { get => 1; }
                    }
                    """), "E2048");

            // Block getter missing return on a path -> E4001
            assertHasError(analyze("""
                    class C {
                        public int x {
                            get {
                                if (true) { return 1; }
                            }
                        }
                    }
                    """), "E4001");
        }

        @Test
        @DisplayName("Enforces read-only, write-only, accessor visibility, non-addressability, and struct rvalue immutability")
        void enforcesPropertyAccessAndSafetyRules() throws Exception {
            // Read-only property write -> E3030
            assertHasError(analyze("""
                    class C { public int x => 5; }
                    void f(C c) { c.x = 10; }
                    """), "E3030");

            // Write-only property read -> E3089
            assertHasError(analyze("""
                    class C {
                        int raw;
                        public int secret { set => this.raw = value; }
                    }
                    int f(C c) { return c.secret; }
                    """), "E3089");

            // Private setter called from outside -> E3084
            assertHasError(analyze("""
                    class C { public int hp { get; private set; } = 100; }
                    void f(C c) { c.hp = 50; }
                    """), "E3084");

            // Compound assignment on private setter -> E3084
            assertHasError(analyze("""
                    class C { public int hp { get; private set; } = 100; }
                    void f(C c) { c.hp += 10; }
                    """), "E3084");

            // Taking address of property -> E3014
            assertHasError(analyze("""
                    class C { public int hp { get; set; } = 100; }
                    void f(C c) { int* p = &c.hp; }
                    """), "E3014");

            // Mutating a field on a struct returned by a property (temporary copy) -> E3030
            assertHasError(analyze("""
                    struct Vec { public int x; }
                    class Box { public Vec pos { get; set; } }
                    void f(Box b) { b.pos.x = 5; }
                    """), "E3030");

            // Local variable named 'field' shadows contextual 'field' cleanly (no backing field error)
            assertNoErrors(analyze("""
                    enum E {
                        A;
                        public int computed {
                            get {
                                int field = 42;
                                return field;
                            }
                        }
                    }
                    """));
        }
    }

    // ==================== 2. Native LLVM 21 + Clang E2E ====================

    @Nested
    @DisplayName("Native LLVM 21 + Clang E2E: Properties")
    class PropertyEndToEndTests {

        @Test
        @DisplayName("Auto-properties, 'field', 'value', '=>', blocks, get-only ctor init, static props, compound ops & single-eval receiver")
        void corePropertiesAndOperatorsE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    int fetchCalls = 0;

                    class Player {
                        public static int totalDamage { get; set; } = 0;

                        public int id { get; }
                        public int hp { get; private set; } = 100;
                        public int armor {
                            get => field;
                            set => field = value < 0 ? 0 : (value > 50 ? 50 : value);
                        } = 10;
                        public int effectiveHp => this.hp + this.armor;
                        public string nickname { get; set; } = null;
                        public int lastSet {
                            set {
                                totalDamage += value;
                            }
                        }

                        public Player(int id) {
                            this.id = id;
                        }

                        public void damage(int dmg) {
                            hp -= dmg;
                            totalDamage += dmg;
                        }
                    }

                    struct Meter {
                        public int level { get; set; } = 5;
                        public int doubled => level * 2;
                    }

                    Player fetchPlayer(Player p) {
                        fetchCalls++;
                        return p;
                    }

                    int main() {
                        Player p = new Player(7);
                        p.damage(25);
                        p.armor = 80;
                        p.armor -= 20;
                        int oldA = p.armor++;
                        int newA = ++p.armor;

                        // Receiver must be evaluated only once in compound assignment!
                        fetchPlayer(p).armor += 3;

                        // Write-only property
                        p.lastSet = 5;

                        // Value-type struct with auto-property & compound assignment
                        Meter m = Meter();
                        m.level += 4;
                        m.level++;

                        printf(c"%d|%d|%d|%d|%d|%d|%d|%d|%d|%d|%d|%s\\n",
                                p.id, p.hp, oldA, newA, p.armor, p.effectiveHp,
                                Player.totalDamage, fetchCalls,
                                m.level, m.doubled,
                                m.toString().intLength() > 0 ? 1 : 0,
                                m.toString().cString());
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "prop_core");
            assertEquals(0, run.exitCode());
            assertEquals("7|75|30|32|35|110|30|1|10|20|1|Meter{level=10}\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Polymorphic properties: abstract, interface (abstract + default), @Override, partial override, and super.prop")
        void polymorphicAndInterfacePropertiesE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    interface Measurable {
                        int score { get; set; }
                        int twice => this.score * 2;
                        int boosted {
                            get {
                                return this.score + 100;
                            }
                        }
                    }

                    abstract class BaseEntity implements Measurable {
                        public abstract int weight { get; }

                        @Override
                        public int score {
                            get => field;
                            set => field = value;
                        } = 5;
                    }

                    class HeavyEntity extends BaseEntity {
                        public int bonus { get; set; } = 3;

                        @Override
                        public int weight => 40 + this.bonus;

                        // Partial override: overrides only 'get', inherits 'set' from BaseEntity!
                        @Override
                        public int score {
                            get => super.score + this.bonus;
                        }

                        public void bumpViaSuper(int delta) {
                            super.score += delta;
                        }
                    }

                    int main() {
                        HeavyEntity h = new HeavyEntity();
                        BaseEntity b = h;
                        Measurable m = h;

                        int s0 = m.score;     // 5 + 3 = 8
                        m.score = 20;         // calls BaseEntity.$set$score(20) via itable!
                        int s1 = b.score;     // 20 + 3 = 23 (virtual dispatch)
                        h.bumpViaSuper(7);    // super.score: 20 -> 27
                        int s2 = m.score;     // 27 + 3 = 30
                        int t = m.twice;      // 60
                        int bo = m.boosted;   // 130
                        int w = b.weight;     // 43

                        printf(c"%d|%d|%d|%d|%d|%d\\n", s0, s1, s2, t, bo, w);
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "prop_poly");
            assertEquals(0, run.exitCode());
            assertEquals("8|23|30|60|130|43\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Computed properties in records & enums, safe navigation '?.', '??=', and function-typed properties")
        void recordsEnumsSafeNavAndFnPropertiesE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    int triple(int x) { return x * 3; }

                    record struct Rect {
                        int w;
                        int h;
                        public int area => w() * h();
                    }

                    enum Tier : ubyte {
                        BRONZE = 1,
                        GOLD = 3;

                        public static int basePoints { get; set; } = 10;
                        public int points => (int) this.value() * basePoints;
                    }

                    class Holder {
                        public Holder next { get; set; } = null;
                        public int(int) transform { get; set; } = triple;
                        public int id { get; set; } = 1;

                        public int runTransform(int v) {
                            return transform(v);
                        }
                    }

                    int main() {
                        Rect r = Rect(4, 5);
                        Tier.basePoints = 25;

                        Holder h1 = new Holder();
                        Holder h2 = new Holder();
                        h2.id = 99;
                        Holder nul = null;

                        // Safe navigation on nullable property
                        Holder safe1 = nul?.next;
                        // Null-coalescing assignment on property
                        h1.next ??= h2;
                        Holder backup = new Holder();
                        backup.id = 55;
                        h1.next ??= backup; // must NOT overwrite h2!

                        printf(c"%d|%d|%d|%d|%d|%d|%d\\n",
                                r.area,
                                Tier.BRONZE.points,
                                Tier.GOLD.points,
                                safe1 == null ? 1 : 0,
                                h1.next.id,
                                h1.transform(7),
                                h1.runTransform(8));
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "prop_misc");
            assertEquals(0, run.exitCode());
            assertEquals("20|25|75|1|99|21|24\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Multi-module properties: cross-file auto/computed properties, interface properties, and subclass override")
        void multiModulePropertiesE2E(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
            writeFile(srcDir, "model/stats.mar", """
                    public interface HasHealth {
                        int hp { get; set; }
                        boolean alive => this.hp > 0;
                    }

                    public class Unit implements HasHealth {
                        public static int created { get; set; } = 0;

                        @Override
                        public int hp {
                            get => field;
                            set => field = value < 0 ? 0 : value;
                        } = 50;

                        public Unit() {
                            created++;
                        }
                    }
                    """);
            Path entry = writeFile(srcDir, "app/main.mar", """
                    import ffi.stdio;
                    import model.stats;

                    class Boss extends Unit {
                        @Override
                        public int hp {
                            get => super.hp * 2;
                        }
                    }

                    int main() {
                        Unit u = new Unit();
                        Boss b = new Boss();
                        HasHealth hu = u;
                        HasHealth hb = b;

                        hu.hp -= 60; // clamped to 0
                        hb.hp = 40;  // super.hp = 40 -> Boss.hp = 80

                        printf(c"%d|%d|%d|%d|%d\\n",
                                hu.hp, hu.alive ? 1 : 0,
                                hb.hp, hb.alive ? 1 : 0,
                                Unit.created);
                        return 0;
                    }
                    """);

            MarProjectCompiler compiler = new MarProjectCompiler();
            MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                    entry, srcDir, tempDir.resolve("prop_multi"), LlvmNativeBackend.OptLevel.O2
            );
            assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

            ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
            assertEquals(0, run.exitCode());
            assertEquals("0|0|80|1|2\n", normalizeNewlines(run.output()));
        }
    }
}