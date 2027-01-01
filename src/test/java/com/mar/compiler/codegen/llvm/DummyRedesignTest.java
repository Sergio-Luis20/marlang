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
 * End-to-end and semantic tests for Stage 11: Dummy Redesign.
 * Covers heap-allocated static dummies (implicit, no 'new'), unified 'User <: dummy <: object'
 * hierarchy, zero-copy upcast, polymorphic 'is'/casts, 'has'/'has set' on object/dummy,
 * aggressive static dummy typing, relaxed explicit casts on dynamic dummies, '.clone()' shallow copy,
 * and ARC leak freedom.
 */
class DummyRedesignTest {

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
    @DisplayName("E2E: static & dynamic dummies on heap as subtypes of object, zero-copy upcast, 'is', casts, and ARC cleanup")
    void heapDummiesObjectHierarchyAndZeroLeak(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Box {
                    public int v;
                    public Box(int v) { this.v = v; }
                }

                dummy User {
                    string name = "anon";
                    int age = 18;
                    Box box;
                }

                void bumpThroughDummy(dummy d) {
                    int cur = d.age;
                    d.age = cur + 5;
                }

                void mutateThroughObject(object o) {
                    if (o is dummy d) {
                        d.set("age", (int) d.age + 10);
                    }
                }

                int main() {
                    {
                        // Implicit heap allocation without 'new'
                        User u = { name: "Ana", age: 20, box: new Box(7) }
                        // Reference semantics: assigning copies reference, not value
                        User alias = u;
                        alias.age = 25;
                        if (u.age != 25) return 1;

                        // Zero-copy upcast User -> dummy -> object
                        dummy d = u;
                        object o = d;
                        if (!(d === u)) return 2;
                        if (!(o === u)) return 3;
                        if (u.isDynamic() || d.isDynamic()) return 4;

                        bumpThroughDummy(u);
                        if (u.age != 30) return 5;
                        mutateThroughObject(u);
                        if (u.age != 40) return 6;

                        // 'is' and polymorphic downcasts
                        if (!(o is dummy)) return 7;
                        if (!(o is User)) return 8;
                        if (!(d is User)) return 9;
                        if (o is Box) return 10;

                        User back = (User) o;
                        if (back.name != "Ana" || back.box.v != 7) return 11;

                        // Dynamic dummy as object
                        dummy dyn = { int x: 100, Box b: new Box(9) }
                        object dynObj = dyn;
                        if (!(dynObj is dummy)) return 12;
                        if (dynObj is User) return 13;
                        if (!dyn.isDynamic()) return 14;

                        // Invalid cast object -> User when holding dynamic dummy throws CastException
                        int caught = 0;
                        try {
                            User bad = (User) dynObj;
                        } catch (CastException e) {
                            caught |= 1;
                        }
                        try {
                            dummy bad2 = (dummy) (object) new Box(1);
                        } catch (CastException e) {
                            caught |= 2;
                        }
                        if (caught != 3) return 15;
                    }
                    if (__mar_arc_live_count() != 0) return 16;
                    if (__mar_arc_header_count() != 0) return 17;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_redesign_hierarchy");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: '.clone()' shallow copy on static dummy, polymorphic dummy, and dynamic dummy with ARC safety")
    void dummyCloneShallowCopyAndArcSafety(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Payload {
                    public int v;
                    public Payload(int v) { this.v = v; }
                }

                dummy User {
                    string name;
                    int score;
                    Payload shared;
                }

                dummy cloneOpaque(dummy d) {
                    return d.clone();
                }

                int main() {
                    {
                        Payload p = new Payload(50);
                        User u1 = { name: "Leo-" + 1, score: 10, shared: p }
                        User u2 = u1.clone();

                        // Independent dummy instances, shallow-copied reference field
                        if (u1 === u2) return 1;
                        if (!(u1.shared === u2.shared)) return 2;
                        u2.score = 99;
                        if (u1.score != 10 || u2.score != 99) return 3;
                        if (u2.name != "Leo-1") return 4;

                        // Polymorphic clone through opaque 'dummy' preserves static dummy type!
                        dummy polyCopy = cloneOpaque(u1);
                        if (polyCopy === u1) return 5;
                        if (polyCopy.isDynamic()) return 6;
                        if (!(polyCopy is User)) return 7;
                        User u3 = (User) polyCopy;
                        u3.score = 77;
                        if (u1.score != 10 || u3.score != 77) return 8;

                        // Dynamic dummy clone creates independent shallow copy (unlike toDynamic which returns self)
                        dummy d1 = { int x: 1, string s: "hi-" + 2, Payload pl: p }
                        dummy d2 = d1.clone();
                        if (d1 === d2) return 9;
                        if (!d2.isDynamic()) return 10;
                        d2.x = 42;
                        d2.set("extra", "yes");
                        if ((int) d1.x != 1 || (int) d2.x != 42) return 11;
                        if (d1.hasField("extra") || !d2.hasField("extra")) return 12;
                        Payload pl2 = d2.pl;
                        if (!(pl2 === p)) return 13;

                        // Null clone throws NullPointerException
                        User nul = null;
                        int caughtNpe = 0;
                        try {
                            User x = nul.clone();
                        } catch (NullPointerException e) {
                            caughtNpe = 1;
                        }
                        if (caughtNpe != 1) return 14;
                    }
                    if (__mar_arc_live_count() != 0) return 15;
                    if (__mar_arc_header_count() != 0) return 16;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_redesign_clone");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: 'has' / 'has set' on object and dummy (both static and dynamic dummies, including subtype matching)")
    void hasAndHasSetOnObjectAndDummies(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                interface Speaker {
                    public int speak();
                }

                class Animal {
                    public int legs;
                    public Animal(int l) { this.legs = l; }
                }

                class Dog extends Animal implements Speaker {
                    public Dog() { super(4); }
                    public int speak() { return 7; }
                }

                dummy Player {
                    string tag;
                    int hp;
                }

                int inspectAndBump(object o) {
                    int score = 0;
                    if (o has set int hp) {
                        score += hp;
                        o.hp = hp + 10;
                    }
                    if (o has string s) {
                        if (s == "hero" || s == "dyn") score += 100;
                    }
                    if (o has Animal a) {
                        score += a.legs;
                    }
                    if (o has Speaker sp) {
                        score += sp.speak();
                    }
                    return score;
                }

                int main() {
                    {
                        // 1. Static dummy directly and through object
                        Player p = { tag: "hero", hp: 50 }
                        int s1 = inspectAndBump(p);
                        if (s1 != 150 || p.hp != 60) return 1;

                        // 2. Dynamic dummy directly and through object (with int, string, Dog -> Animal & Speaker)
                        dummy d = {
                            string label: "dyn",
                            int count: 20,
                            Dog pet: new Dog()
                        }
                        int s2 = inspectAndBump(d);
                        // 20 (hp) + 100 ("dyn") + 4 (Animal.legs) + 7 (Speaker.speak) = 131
                        if (s2 != 131) return 2;
                        if ((int) d.count != 30) return 3;

                        // 3. Direct 'has set' on dummy variable
                        if (d has set int v) {
                            d.v = v + 5;
                        }
                        if ((int) d.count != 35) return 4;

                        // 4. Ambiguity (two ints) -> 'has int' returns false
                        d.set("other", 99);
                        if (d has int x) return 5;
                    }
                    if (__mar_arc_live_count() != 0) return 6;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_redesign_has");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: dynamic dummy indirect mutation succeeds with explicit cast '(string) a.x'")
    void dynamicDummyIndirectMutationWithExplicitCast(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();

                class Holder {
                    public dummy value;
                    public void change() {
                        this.value.forceSet("x", "hello");
                    }
                }

                int main() {
                    {
                        dummy a = { int x: 23 }
                        Holder h = new Holder();
                        h.value = a;
                        h.change();

                        // Explicit cast opts into runtime check and succeeds!
                        string result = (string) a.x;
                        if (result != "hello") return 1;
                    }
                    if (__mar_arc_live_count() != 0) return 2;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_explicit_cast_mutation");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: aggressive static dummy typing, relaxed dynamic explicit casts, and removed sealed/nonsealed/new")
    void aggressiveStaticDummyChecksAndRemovedSyntax() throws Exception {
        // 1. Static dummy inferred through a 'dummy' variable rejects unknown field, layout mutators, and even explicit incompatible cast
        SemanticModel m1 = check("""
                dummy User {
                    string name;
                    int age;
                }
                void test() {
                    User u = { name: "Ana", age: 20 }
                    dummy d = u;
                    int bad1 = d.missing;
                    d.forceSet("age", "bad");
                    d.remove("age");
                    d.clear();
                    string bad2 = (string) d.age;
                }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E3066".equals(d.code())),
                "Expected E3066 for missing field on inferred static dummy: " + m1.diagnostics().errors());
        assertTrue(m1.diagnostics().errors().stream().filter(d -> "E3030".equals(d.code())).count() >= 3,
                "Expected E3030 for layout mutators on inferred static dummy: " + m1.diagnostics().errors());
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049 even on explicit incompatible cast of static dummy field: " + m1.diagnostics().errors());

        // 2. Static dummy rejects 'new User { ... }', 'new User()', and 'User^'
        SemanticModel m2 = check("""
                dummy User { int age; }
                void test() {
                    User a = new User { age: 1 }
                    User b = new User();
                    User^ c = null;
                }
                """);
        assertTrue(m2.diagnostics().errors().size() >= 3,
                "Expected errors for 'new User {...}', 'new User()', and 'User^': " + m2.diagnostics().errors());

        // 3. Dynamic dummy blocks direct incompatible assignment (E3049) but allows explicit cast '(string) a.x'
        SemanticModel m3 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    string okCast = (string) a.x;
                }
                """);
        assertFalse(m3.hasErrors(), "Explicit cast on dynamic dummy should be allowed: " + m3.diagnostics().errors());

        SemanticModel m4 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    string badDirect = a.x;
                }
                """);
        assertTrue(m4.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Direct assignment without cast should still report E3049: " + m4.diagnostics().errors());

        // 4. Merged branch (static dummy vs dynamic dummy) loses static guarantee -> runtime checks ("segue o baile")
        SemanticModel m5 = check("""
                dummy User { int age; }
                void test(boolean cond) {
                    User u = { age: 20 }
                    dummy d = { age: 10 }
                    if (cond) {
                        d = u;
                    }
                    d.set("extra", 1);
                }
                """);
        assertFalse(m5.hasErrors(), "Merged static/dynamic dummy should fall back to runtime checks: " + m5.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: dynamicCopy() always creates an independent dynamic dummy for both static and dynamic dummies")
    void dynamicCopyAlwaysIndependent(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Tag {
                    public string label;
                    public Tag(string l) { this.label = l; }
                }

                dummy User {
                    string name;
                    int age;
                    Tag tag;
                }

                int main() {
                    {
                        Tag t = new Tag("vip-" + 1);
                        User u = { name: "Ana", age: 20, tag: t }
                        dummy dcStatic = u.dynamicCopy();
                        if (!dcStatic.isDynamic()) return 1;
                        if (dcStatic === u) return 2;
                        dcStatic.age = 99;
                        dcStatic.set("extra", true);
                        if (u.age != 20 || (int) dcStatic.age != 99) return 3;
                        if (!((boolean) dcStatic.extra)) return 4;

                        // On a dynamic dummy, toDynamic() returns self, while dynamicCopy() returns a fresh copy
                        dummy d1 = { int x: 10, Tag t: t }
                        if (!(d1.toDynamic() === d1)) return 5;
                        dummy d2 = d1.dynamicCopy();
                        if (d2 === d1) return 6;
                        if (!d2.isDynamic()) return 7;
                        d2.x = 42;
                        d2.set("y", "new");
                        if ((int) d1.x != 10 || (int) d2.x != 42) return 8;
                        if (d1.hasField("y") || !d2.hasField("y")) return 9;

                        // Null throws NullPointerException
                        dummy nul = null;
                        int caught = 0;
                        try {
                            dummy bad = nul.dynamicCopy();
                        } catch (NullPointerException e) {
                            caught = 1;
                        }
                        if (caught != 1) return 10;
                    }
                    if (__mar_arc_live_count() != 0) return 11;
                    if (__mar_arc_header_count() != 0) return 12;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_dynamic_copy");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: static dummy inheritance (extends), inherited defaults, polymorphic reflection/clone/is/has, and destructuring")
    void staticDummyInheritanceE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Badge {
                    public int id;
                    public Badge(int id) { this.id = id; }
                }

                dummy User {
                    string name = "anon";
                    int age = 18;
                    Badge badge;
                }

                dummy Admin extends User {
                    string role = "mod";
                    int level = 1;
                }

                dummy SuperAdmin extends Admin {
                    boolean root = true;
                }

                int readUserNameLen(User { name, age }) {
                    return name.intLength() + age;
                }

                int readStructural({ string name, int level }) {
                    return name.intLength() * 10 + level;
                }

                int main() {
                    {
                        Badge b = new Badge(7);
                        // Inherits parent defaults ('anon', 18) and own defaults ('mod', 1)
                        Admin a1 = { name: "Leo", badge: b, level: 5 }
                        if (a1.name != "Leo" || a1.age != 18 || a1.role != "mod" || a1.level != 5) return 1;
                        if (a1.badge.id != 7) return 2;

                        // Multi-level inheritance + zero-copy upcasts SuperAdmin -> Admin -> User -> dummy -> object
                        SuperAdmin sa = { name: "Ada", age: 30, badge: b, role: "owner", level: 99 }
                        Admin asAdmin = sa;
                        User asUser = asAdmin;
                        dummy asDummy = asUser;
                        object asObj = asDummy;
                        if (!(asUser === sa) || !(asDummy === sa) || !(asObj === sa)) return 3;

                        // 'is' and casts along dummy hierarchy
                        if (!(asUser is Admin) || !(asUser is SuperAdmin)) return 4;
                        if (!(asObj is User) || !(asObj is Admin) || !(asObj is SuperAdmin)) return 5;
                        if (a1 is SuperAdmin) return 6;
                        int caughtCast = 0;
                        try {
                            SuperAdmin bad = (SuperAdmin) (User) a1;
                        } catch (CastException e) {
                            caughtCast = 1;
                        }
                        if (caughtCast != 1) return 7;

                        // Polymorphic reflection and clone through base static dummy type 'User'
                        if (asUser.fieldCount != 6) return 8;
                        if (!asUser.hasField("root") || !asUser.hasField("role")) return 9;
                        if (!((boolean) asUser.get("root"))) return 10;
                        User clonedPoly = asUser.clone();
                        if (clonedPoly === sa) return 11;
                        if (!(clonedPoly is SuperAdmin)) return 12;
                        SuperAdmin saCopy = (SuperAdmin) clonedPoly;
                        saCopy.level = 10;
                        if (sa.level != 99 || saCopy.level != 10) return 13;

                        // Polymorphic 'has' on User holding Admin finds Admin's 'role' (or 'root' on SuperAdmin)
                        if (!(asUser has boolean isRoot && isRoot)) return 14;
                        if (asUser has set boolean rootFlag) {
                            asUser.rootFlag = false;
                        }
                        if (sa.root) return 15;

                        // Destructuring and structural typing work with inherited fields
                        if (readUserNameLen(a1) != 21) return 16; // "Leo"(3) + 18
                        if (readStructural(a1) != 35) return 17;  // 3*10 + 5
                    }
                    if (__mar_arc_live_count() != 0) return 18;
                    if (__mar_arc_header_count() != 0) return 19;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_static_inheritance");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: static dummy inheritance errors (non-dummy parent, cycles, field shadowing)")
    void staticDummyInheritanceSemanticErrors() throws Exception {
        SemanticModel m1 = check("""
                class Base { public int x; }
                dummy Child extends Base { int y; }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E2041".equals(d.code())),
                "Expected E2041 when dummy extends class: " + m1.diagnostics().errors());

        SemanticModel m2 = check("""
                dummy A extends B { int x; }
                dummy B extends A { int y; }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E2040".equals(d.code())),
                "Expected E2040 for cyclic dummy inheritance: " + m2.diagnostics().errors());

        SemanticModel m3 = check("""
                dummy User { string name; int age; }
                dummy Admin extends User { int age; }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E2031".equals(d.code())),
                "Expected E2031 for field shadowing in child dummy: " + m3.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: addAll() and addAllIfAbsent() with dynamic/static sources, schema tracking, and static guards")
    void dummyAddAllAndAddAllIfAbsent(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                dummy Defaults {
                    string host = "localhost";
                    int port = 8080;
                }

                int testOpaqueStaticAddAll(dummy target, dummy src) {
                    int mask = 0;
                    try { target.addAll(src); } catch (UnsupportedOperationException e) { mask |= 1; }
                    try { target.addAllIfAbsent(src); } catch (UnsupportedOperationException e) { mask |= 2; }
                    return mask;
                }

                int main() {
                    {
                        Defaults defs = {}
                        dummy cfg = { int port: 9000, string env: "prod" }

                        // addAllIfAbsent fills missing defaults without overwriting existing 'port'
                        cfg.addAllIfAbsent(defs);
                        if ((string) cfg.host != "localhost") return 1;
                        if ((int) cfg.port != 9000) return 2;
                        if ((string) cfg.env != "prod") return 3;

                        // addAll overwrites existing fields (even changing type!) and adds new ones
                        dummy patch = { string port: "https", boolean tls: true }
                        cfg.addAll(patch);
                        string newPort = cfg.port;
                        if (newPort != "https") return 4;
                        if (!((boolean) cfg.tls)) return 5;

                        // Self addAll is a safe no-op
                        cfg.addAll(cfg);
                        if (cfg.fieldCount != 4) return 6;

                        // Opaque static receiver throws UnsupportedOperationException
                        if (testOpaqueStaticAddAll(defs, patch) != 3) return 7;
                    }
                    if (__mar_arc_live_count() != 0) return 8;
                    if (__mar_arc_header_count() != 0) return 9;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_add_all");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: structural equals/==/!=, hashCode, debug toString, matchesSchema/sameSchema, and cycle safety")
    void dummyEqualsHashToStringSchemaAndCycles(@TempDir Path tempDir) throws Exception {
        String source = """
                extern long __mar_arc_live_count();
                extern long __mar_arc_header_count();

                class Animal {}
                class Dog extends Animal {}

                dummy User {
                    string name;
                    int age;
                }

                dummy Admin extends User {
                    int level;
                }

                dummy Node {
                    int id;
                    Node next;
                }

                int main() {
                    {
                        // 1. Static dummy structural equals, hashCode, and toString
                        User u1 = { name: "Ana", age: 20 }
                        User u2 = { name: "Ana", age: 20 }
                        User u3 = { name: "Bob", age: 20 }
                        Admin a1 = { name: "Ana", age: 20, level: 5 }

                        if (!(u1 == u2) || !u1.equals(u2)) return 1;
                        if (u1 == u3 || !(u1 != u3)) return 2;
                        if (u1.hashCode() != u2.hashCode()) return 3;
                        if (u1 == a1 || u1.equals(a1)) return 4;
                        if (u1.toString() != "User{name=\\"Ana\\", age=20}") return 5;

                        // 2. Dynamic dummy structural equals & order-independent hashCode
                        dummy d1 = { string name: "Ana", int age: 20 }
                        dummy d2 = { int age: 20, string name: "Ana" }
                        dummy d3 = { string name: "Ana", int age: 21 }

                        if (!(d1 == d2) || !d1.equals(d2)) return 6;
                        if (d1 == d3) return 7;
                        if (d1.hashCode() != d2.hashCode()) return 8;
                        // Static vs Dynamic is NOT equal in equals/==
                        if (u1 == d1 || u1.equals(d1) || d1.equals(u1)) return 9;
                        if (d1.toString() != "{name=\\"Ana\\", age=20}") return 10;

                        // String interpolation uses dummy toString() without leaking
                        string msg = "got=\\{u1}";
                        if (msg != "got=User{name=\\"Ana\\", age=20}") return 11;

                        // 3. Schema comparison: matchesSchema (at least) vs sameSchema (exact), static & dynamic
                        if (!d1.sameSchema(u1) || !u1.sameSchema(d1)) return 12;
                        if (!d2.sameSchema(u1)) return 13;
                        if (!a1.matchesSchema(u1)) return 14;
                        if (a1.sameSchema(u1)) return 15;
                        if (u1.matchesSchema(a1)) return 16;

                        dummy wrongType = { string name: "Ana", string age: "20" }
                        if (wrongType.matchesSchema(u1) || wrongType.sameSchema(u1)) return 17;

                        // OO subtype compatibility in matchesSchema vs exact in sameSchema
                        dummy subHolder = { Dog pet: new Dog(), int extra: 1 }
                        dummy baseSchema = { Animal pet: new Animal() }
                        if (!subHolder.matchesSchema(baseSchema)) return 18;
                        if (subHolder.sameSchema(baseSchema)) return 19;

                        // 4. Nested dummies and cycle safety in equals, hashCode, and toString
                        Node n1 = { id: 1, next: null }
                        Node n2 = { id: 1, next: null }
                        n1.next = n1;
                        n2.next = n2;
                        if (!(n1 == n2)) return 20;
                        long h1 = n1.hashCode();
                        long h2 = n2.hashCode();
                        if (h1 != h2) return 21;
                        if (n1.toString() != "Node{id=1, next=Node{...}}") return 22;
                        // Break strong self-cycle before exit so ARC frees cleanly
                        n1.next = null;
                        n2.next = null;

                        dummy cycA = { int v: 7 }
                        cycA.set("self", cycA);
                        dummy cycB = { int v: 7 }
                        cycB.set("self", cycB);
                        if (!(cycA == cycB)) return 23;
                        if (cycA.hashCode() != cycB.hashCode()) return 24;
                        if (cycA.toString() != "{v=7, self={...}}") return 25;
                        cycA.clear();
                        cycB.clear();
                    }
                    if (__mar_arc_live_count() != 0) return 26;
                    if (__mar_arc_header_count() != 0) return 27;
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_equals_hash_str_schema");
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Semantic: forbids callable dummy fields named after built-in dummy methods and any field named after built-in properties")
    void dummyBuiltInMethodAndPropertyNameCollisions() throws Exception {
        // 1. Static dummy: callable field named after built-in method -> E2031
        SemanticModel m1 = check("""
                dummy BadStatic {
                    int() clone;
                    string() toString;
                    int fieldCount;
                    string[] fields;
                }
                """);
        assertEquals(4, m1.diagnostics().errors().stream().filter(d -> "E2031".equals(d.code())).count(),
                "Expected 4 E2031 errors, got: " + m1.diagnostics().errors());

        // 2. Static dummy: non-callable field named 'get' is allowed and does not hijack .get("get")
        SemanticModel m2 = check("""
                dummy OkStatic {
                    int get = 5;
                }
                int test() {
                    OkStatic o = {}
                    int a = o.get;
                    int b = o.get("get");
                    return a + b;
                }
                """);
        assertFalse(m2.hasErrors(), "Non-callable field named 'get' should coexist with .get(): " + m2.diagnostics().errors());

        // 3. Dynamic dummy: callable field named after built-in method in literal, dot-assign, set, forceSet, setIfAbsent -> E3048
        SemanticModel m3 = check("""
                int f() { return 1; }
                void test() {
                    dummy a = { int() clone: f, int fieldCount: 2 }
                    dummy b = {}
                    b.toString = f;
                    b.set("equals", f);
                    b.forceSet("hashCode", f);
                    b.setIfAbsent("clear", f);
                    b.fieldCount = 10;
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().filter(d -> "E3048".equals(d.code())).count() >= 6,
                "Expected >= 6 E3048 errors for dynamic dummy built-in collisions, got: " + m3.diagnostics().errors());
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3030".equals(d.code())),
                "Expected E3030 for writing to read-only 'fieldCount', got: " + m3.diagnostics().errors());

        // 4. Opaque base static dummy parameter allows polymorphic .get("root") while still checking known base fields
        SemanticModel m4 = check("""
                dummy User { int age; }
                dummy Admin extends User { boolean root; }
                boolean checkOpaque(User u) {
                    return (boolean) u.get("root");
                }
                """);
        assertFalse(m4.hasErrors(), "Opaque base dummy parameter should allow polymorphic .get(): " + m4.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: polymorphic clone retains inherited managed fields and weak references")
    void derivedDummyCloneWithManagedAndWeakFields(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            class Payload {
                public string label;
                public Payload(string label) {
                    this.label = label;
                }
            }

            dummy Base {
                string name;
                Payload strong;
            }

            dummy Derived extends Base {
                weak Payload observer;
                string extra;
            }

            Base copy(Base value) {
                return value.clone();
            }

            int main() {
                {
                    Payload p = new Payload("shared-" + 1);
                    Derived original = {
                        name: "base-" + 1,
                        strong: p,
                        observer: p,
                        extra: "derived-" + 2
                    }

                    Base baseCopy = copy(original);
                    if (baseCopy === original) return 1;
                    if (!(baseCopy is Derived)) return 2;

                    Derived cloned = (Derived) baseCopy;
                    if (!(cloned.strong === p)) return 3;
                    if (!(cloned.observer === p)) return 4;
                    if (cloned.name != "base-1") return 5;
                    if (cloned.extra != "derived-2") return 6;

                    cloned.name = "changed";
                    cloned.extra = "other";
                    cloned.strong = null;

                    if (original.name != "base-1") return 7;
                    if (original.extra != "derived-2") return 8;
                    if (!(original.strong === p)) return 9;

                    original.strong = null;
                    p = null;

                    // Neither clone nor original may keep the weak target alive.
                    if (original.observer != null) return 10;
                    if (cloned.observer != null) return 11;
                }

                if (__mar_arc_live_count() != 0) return 12;
                if (__mar_arc_header_count() != 0) return 13;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_clone_inherited_weak");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: shallow clone of self-referencing static and dynamic dummies")
    void dummyCloneSelfReference(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            dummy Node {
                int id;
                Node next;
            }

            int main() {
                {
                    Node original = { id: 7, next: null }
                    original.next = original;

                    Node cloned = original.clone();

                    if (cloned === original) return 1;
                    if (!(cloned.next === original)) return 2;
                    if (cloned.next === cloned) return 3;

                    cloned.id = 99;
                    if (original.id != 7) return 4;

                    // Break the strong cycle explicitly.
                    original.next = null;
                    cloned.next = null;

                    dummy d = { int value: 10 }
                    d.set("self", d);

                    dummy dc = d.clone();
                    if (dc === d) return 5;

                    dummy self = (dummy) dc.get("self");
                    if (!(self === d)) return 6;

                    dc.set("value", 20);
                    if ((int) d.get("value") != 10) return 7;
                    if ((int) dc.get("value") != 20) return 8;

                    d.clear();
                    dc.clear();
                }

                if (__mar_arc_live_count() != 0) return 9;
                if (__mar_arc_header_count() != 0) return 10;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_clone_self_reference");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: cyclic dummy equality, inequality and hash consistency")
    void dummyCyclicEqualityAndHash(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            dummy Node {
                int id;
                Node next;
            }

            int main() {
                {
                    Node a = { id: 1, next: null }
                    Node b = { id: 1, next: null }
                    Node c = { id: 2, next: null }
                    Node d = { id: 2, next: null }

                    // Two independently allocated, equivalent cycles.
                    a.next = c;
                    c.next = a;
                    b.next = d;
                    d.next = b;

                    if (!(a == b)) return 1;
                    if (!a.equals(b)) return 2;
                    if (a.hashCode() != b.hashCode()) return 3;

                    // Difference is beyond the root node.
                    d.id = 3;
                    if (a == b || a.equals(b)) return 4;

                    a.next = null;
                    b.next = null;
                    c.next = null;
                    d.next = null;

                    dummy x = { int id: 1 }
                    dummy y = { int id: 1 }
                    dummy x2 = { int id: 2 }
                    dummy y2 = { int id: 2 }

                    x.set("next", x2);
                    x2.set("next", x);
                    y.set("next", y2);
                    y2.set("next", y);

                    if (!(x == y)) return 5;
                    if (x.hashCode() != y.hashCode()) return 6;

                    y2.set("id", 3);
                    if (x == y) return 7;

                    x.clear();
                    x2.clear();
                    y.clear();
                    y2.clear();
                }

                if (__mar_arc_live_count() != 0) return 8;
                if (__mar_arc_header_count() != 0) return 9;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_cyclic_equality");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: static and dynamic dummy equality remains distinct despite identical schema")
    void staticDynamicDummyEqualityAndHash(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            dummy User {
                string name;
                int age;
            }

            int main() {
                {
                    User a = { name: "Ana", age: 20 }
                    User b = a.clone();

                    dummy opaque = a;
                    dummy dynamic = a.toDynamic();
                    dummy dynamicCopy = dynamic.clone();

                    if (!(a == b)) return 1;
                    if (a.hashCode() != b.hashCode()) return 2;

                    if (!a.sameSchema(dynamic)) return 3;
                    if (!dynamic.sameSchema(a)) return 4;

                    if (a == dynamic || dynamic == a) return 5;
                    if (a.equals(dynamic) || dynamic.equals(a)) return 6;
                    if (opaque.equals(dynamic)) return 7;

                    if (!(dynamic == dynamicCopy)) return 8;
                    if (dynamic.hashCode() != dynamicCopy.hashCode()) return 9;

                    dynamicCopy.set("age", 21);
                    if (dynamic == dynamicCopy) return 10;
                    if (a.age != 20) return 11;
                }

                if (__mar_arc_live_count() != 0) return 12;
                if (__mar_arc_header_count() != 0) return 13;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_static_dynamic_equality");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: addAll shares managed values without sharing the field layout")
    void dummyAddAllSharedManagedValues(@TempDir Path tempDir) throws Exception {
        String source = """
            extern long __mar_arc_live_count();
            extern long __mar_arc_header_count();

            class Payload {
                public int value;
                public Payload(int value) {
                    this.value = value;
                }
            }

            int main() {
                {
                    Payload p = new Payload(42);
                    dummy source = { Payload item: p, string label: "a-" + 1 }
                    dummy dest = { int count: 3 }

                    dest.addAll(source);

                    Payload shared = (Payload) dest.get("item");
                    if (!(shared === p)) return 1;

                    source.remove("item");
                    source.clear();
                    p = null;

                    if (shared.value != 42) return 2;
                    if (((Payload) dest.get("item")).value != 42) return 3;
                    if ((string) dest.get("label") != "a-1") return 4;

                    dummy other = { int count: 99, string extra: "ok" }
                    dest.addAllIfAbsent(other);

                    if ((int) dest.get("count") != 3) return 5;
                    if ((string) dest.get("extra") != "ok") return 6;

                    dest.clear();
                    if (shared.value != 42) return 7;
                }

                if (__mar_arc_live_count() != 0) return 8;
                if (__mar_arc_header_count() != 0) return 9;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_add_all_shared");

        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("E2E: explicit cast of an incompatible dynamic dummy field throws CastException")
    void incompatibleDynamicDummyFieldCastThrowsAtRuntime(@TempDir Path tempDir) throws Exception {
        String source = """
                int main() {
                    dummy value = { int x: 42 }
                    int caught = 0;
                    try {
                        string invalid = (string) value.x;
                    } catch (CastException ex) {
                        caught = 1;
                    }
                    return caught == 1 ? 0 : 1;
                }
                """;

        ClangDriver.ProcessResult result = compileAndRun(source, tempDir, "dynamic_dummy_invalid_field_cast");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    @DisplayName("Semantic: statically known dummy field rejects incompatible initialization without explicit cast")
    void staticallyKnownDummyFieldRejectsImplicitIncompatibleAssignment() throws Exception {
        SemanticModel model = check("""
                dummy User {
                    int age;
                }
                void test() {
                    User user = { age: 20 }
                    string invalid = user.age;
                }
                """);

        assertTrue(
                model.diagnostics().errors().stream().anyMatch(d -> "E3048".equals(d.code())),
                "Expected E3048 for implicit incompatible initialization from a statically known dummy field: "
                        + model.diagnostics().errors()
        );
    }
}
