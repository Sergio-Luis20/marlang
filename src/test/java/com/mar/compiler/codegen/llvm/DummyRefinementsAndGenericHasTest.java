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

class DummyRefinementsAndGenericHasTest {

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
    @DisplayName("E2E: struct POD stack vs heap 'new { ... }' / 'new Type { ... }' / malloc, and static dummy implicit heap ref")
    void podStructHeapAndStaticDummyImplicitHeap(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);
                extern void* malloc(ulong size);
                extern void free(void* ptr);

                struct Account {
                    public string username = "anon";
                    public int age = 18;
                }

                dummy User {
                    string username = "anon";
                    int age = 18;
                }

                void copyBump(Account a) {
                    a.age = 999;
                }

                void ptrBump(Account* a) {
                    a.age += 10;
                }

                void refBump(Account^ a) {
                    a.age += 5;
                }

                void dummyBump(User u) {
                    u.age += 7;
                }

                int main() {
                    Account stackA = { .username = "Ana", .age = 20 }
                    copyBump(stackA);
                    int afterCopy = stackA.age;
                    ptrBump(&stackA);

                    Account^ heapA = new { .username = "Bob", .age = 40 }
                    refBump(heapA);

                    var explicitHeap = new Account { .username = "Cid" }

                    Account* rawA = (Account*) malloc(sizeof(Account));
                    *rawA = { .username = "Dan", .age = 50 }
                    rawA.age += 1;

                    // Static dummy is always heap-allocated implicitly (no 'new') with reference semantics
                    User u = { username: "Eva", age: 30 }
                    User cloneU = u.clone();
                    dummyBump(u);

                    printf(c"copy=%d stack=%d heap=%s:%d exp=%s:%d raw=%s:%d dummy=%s:%d/%d\\n",
                           afterCopy, stackA.age,
                           heapA.username.cString(), heapA.age,
                           explicitHeap.username.cString(), explicitHeap.age,
                           rawA.username.cString(), rawA.age,
                           u.username.cString(), u.age, cloneU.age);
                    free(rawA);
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_pod_heap");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals("copy=20 stack=30 heap=Bob:45 exp=Cid:18 raw=Dan:51 dummy=Eva:37/30\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: unified dummy API (zero-copy User -> dummy, isDynamic/toDynamic/clear, set/forceSet, runtime static layout guards)")
    void staticAndDynamicDummyUnifiedApi(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                class Animal {
                    public string kind() { return "Animal"; }
                }
                class Dog extends Animal {
                    @Override public string kind() { return "Dog"; }
                }
                class Cat extends Animal {
                    @Override public string kind() { return "Cat"; }
                }
                class Car {}

                dummy User {
                    string name;
                    int score;
                }

                void bumpThroughDummy(dummy d) {
                    int cur = d.score;
                    d.score = cur + 7;
                }

                int testOpaqueStaticGuards(dummy d) {
                    int mask = 0;
                    d.set("score", 33);
                    try { d.set("missing", 1); } catch (UnsupportedOperationException e) { mask |= 2; }
                    try { d.forceSet("score", "bad"); } catch (UnsupportedOperationException e) { mask |= 8; }
                    try { d.setIfAbsent("k", 1); } catch (UnsupportedOperationException e) { mask |= 16; }
                    try { d.remove("score"); } catch (UnsupportedOperationException e) { mask |= 32; }
                    try { d.clear(); } catch (UnsupportedOperationException e) { mask |= 64; }
                    return mask;
                }

                dummy makeOpaqueAnimalHolder() {
                    dummy d = {}
                    d.set("pet", (Animal) new Dog());
                    return d;
                }

                int main() {
                    User u1 = { name: "Leo", score: 10 }
                    User u2 = { name: "Mia", score: 5 }

                    // 1. Direct zero-copy upcast User -> dummy
                    dummy d1 = u1;
                    bumpThroughDummy(d1);
                    bumpThroughDummy(u2);

                    // 2. isDynamic & toDynamic
                    boolean stDyn1 = u1.isDynamic();
                    boolean stDyn2 = d1.isDynamic();
                    dummy copyFromStatic = d1.toDynamic();
                    boolean copyIsDyn = copyFromStatic.isDynamic();
                    copyFromStatic.set("score", 999);
                    copyFromStatic.set("extra", "added");

                    // 3. toDynamic on dynamic returns self (===)
                    dummy dyn = { int x: 10, string tag: "ok" }
                    boolean dynIsDyn = dyn.isDynamic();
                    boolean sameSelf = (dyn.toDynamic() === dyn);

                    // 4. Unified boolean set(...) return semantics + forceSet + clear
                    boolean chSame = dyn.set("x", 10);
                    boolean chDiff = dyn.set("x", 25);
                    boolean chNew = dyn.set("z", 3.5);
                    boolean stSame = u1.set("score", 17);
                    boolean stDiff = u1.set("score", 21);

                    dyn.forceSet("x", "now-string");
                    string newX = dyn.x;
                    string xType = dyn.typeOf("x");

                    // 5. Static cast type preservation in .set + runtime subtype check
                    dummy petBox = makeOpaqueAnimalHolder();
                    string petType = petBox.typeOf("pet");
                    boolean swappedToCat = petBox.set("pet", new Cat());
                    Animal petAfter = petBox.pet;
                    int caughtMask = 0;

                    try {
                        petBox.set("pet", new Car());
                    } catch (CastException e) {
                        caughtMask |= 1;
                    }

                    // 6. Opaque dummy holding static User throws UnsupportedOperationException on layout changes
                    caughtMask |= testOpaqueStaticGuards(u1);

                    // 7. clear() works on real dynamic dummy
                    dyn.clear();
                    ulong afterClear = dyn.fieldCount;

                    printf(c"u=%d su=%d copy=%d/%s dyn=%d/%d/%d/%d ch=%d/%d/%d/%d/%d fs=%s(%s) pet=%s/%d/%s mask=%d clr=%llu\\n",
                           u1.score, u2.score,
                           (int) copyFromStatic.score, ((string) copyFromStatic.extra).cString(),
                           stDyn1 ? 1 : 0, stDyn2 ? 1 : 0, copyIsDyn ? 1 : 0, (dynIsDyn && sameSelf) ? 1 : 0,
                           chSame ? 1 : 0, chDiff ? 1 : 0, chNew ? 1 : 0, stSame ? 1 : 0, stDiff ? 1 : 0,
                           newX.cString(), xType.cString(),
                           petType.cString(), swappedToCat ? 1 : 0, petAfter.kind().cString(),
                           caughtMask, afterClear);
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "dummy_unified_api");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals(
                "u=33 su=12 copy=999/added dyn=0/0/1/1 ch=0/1/1/0/1 fs=now-string(string) pet=Animal/1/Cat mask=123 clr=0\n",
                normalizeNewlines(res.output())
        );
    }

    @Test
    @DisplayName("Semantic: static CastException detection (E3049), aggressive static dummy checks, and relaxed explicit dynamic casts")
    void staticCastExceptionAndStaticDummyRestrictions() throws Exception {
        // 1. Structural param type mismatch at call site
        SemanticModel m1 = check("""
                void f({ float x }) {}
                void test() { f({ x: "foo" }); }
                """);
        assertTrue(m1.hasErrors(), "Expected compile-time error for structural field type mismatch");

        // 2. Reading tracked dynamic dummy field into incompatible type without explicit cast
        SemanticModel m2 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    string b = a.x;
                }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + m2.diagnostics().errors());

        // 3. Assigning incompatible type to tracked dynamic dummy field (both a.x = ... and a.set(...))
        SemanticModel m3 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    a.x = "abc";
                }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + m3.diagnostics().errors());

        SemanticModel m4 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    a.set("x", "abc");
                }
                """);
        assertTrue(m4.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + m4.diagnostics().errors());

        // 4. Calling non-callable tracked dynamic dummy field
        SemanticModel m5 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    int r = a.x();
                }
                """);
        assertTrue(m5.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + m5.diagnostics().errors());

        // 5. Static dummy rejects 'new User { ... }', 'new User()', and 'User^'
        SemanticModel m6 = check("""
                dummy User { int age; }
                void test() {
                    User a = new User { age: 10 }
                    User b = new User();
                    User^ c = null;
                }
                """);
        assertTrue(m6.diagnostics().errors().size() >= 3,
                "Expected errors for 'new User {...}', 'new User()', and 'User^': " + m6.diagnostics().errors());

        // 6. Aggressive static dummy checks: layout mutators and unknown fields blocked on User and inferred dummy
        SemanticModel m7 = check("""
                dummy User { int age; }
                void test() {
                    User u = { age: 10 }
                    dummy d = u;
                    d.forceSet("age", 1);
                    d.setIfAbsent("x", 1);
                    d.remove("age");
                    d.clear();
                    int bad1 = d.missing;
                    u.set("missing", 1);
                }
                """);
        assertEquals(4, m7.diagnostics().errors().stream().filter(d -> "E3030".equals(d.code())).count(),
                "Expected 4 E3030 errors, got: " + m7.diagnostics().errors());
        assertEquals(2, m7.diagnostics().errors().stream().filter(d -> "E3066".equals(d.code())).count(),
                "Expected 2 E3066 errors, got: " + m7.diagnostics().errors());

        // 7. Explicit cast allowed on dynamic dummy (opts into runtime check), still blocked on static dummy
        SemanticModel m8 = check("""
                void test() {
                    dummy a = { int x: 23 }
                    string ok = (string) a.x;
                }
                """);
        assertFalse(m8.hasErrors(), "Explicit cast on dynamic dummy should be allowed: " + m8.diagnostics().errors());

        SemanticModel m9 = check("""
                dummy User { int age; }
                void test() {
                    User u = { age: 10 }
                    dummy d = u;
                    string bad = (string) d.age;
                }
                """);
        assertTrue(m9.diagnostics().errors().stream().anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049 on explicit incompatible cast of static dummy field: " + m9.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: generic 'has' / 'has set' constraints (named bindings, extends + has, in-place struct mutation, .this., delegates)")
    void genericHasConstraintsE2E(@TempDir Path tempDir) throws Exception {
        String source = """
                extern int printf(byte* fmt, object... args);

                struct Vec2 {
                    public int x;
                    public int y;
                    public Vec2(int x, int y) { this.x = x; this.y = y; }
                }

                class Entity {
                    public int id;
                    public Entity(int id) { this.id = id; }
                }

                class Player extends Entity {
                    @Expose public Vec2 location;
                    public Vec2 vel;
                    public int pos = 777; // same name as constraint binding to test .this. disambiguation!
                    public Player(int id, int x, int y) {
                        super(id);
                        this.location = Vec2(x, y);
                        this.vel = Vec2(1, 2);
                    }
                    public int boost(int n) { return n * 2; }
                }

                struct Crate {
                    private Vec2 _coords;
                    public Vec2 coords {
                        get => this._coords;
                        set { this._coords = value; }
                    }
                    public Crate(int x, int y) { this._coords = Vec2(x, y); }
                }

                <T has set Vec2 pos> void moveRight(T entity, int dx) {
                    entity.pos.x += dx;
                }

                <T has set Vec2 pos> void movePtrRight(T* entity, int dx) {
                    Vec2 cur = entity.pos;
                    cur.x += dx;
                    entity.pos = cur;
                }

                <T extends Entity & has Vec2 pos> int sumIdAndX(T e) {
                    return e.id + e.pos.x;
                }

                <T has int(int)^ fn> int applyFn(T obj, int v) {
                    return obj.fn(v);
                }

                class Tracker<T has set Vec2 pos> {
                    public T target;
                    public Tracker(T target) { this.target = target; }
                    public void nudgeY(int dy) {
                        this.target.pos.y += dy;
                    }
                    public int getY() {
                        return this.target.pos.y;
                    }
                }

                int main() {
                    Player p = new Player(100, 3, 4);
                    moveRight(p, 5);
                    int s = sumIdAndX(p);
                    int doubled = applyFn(p, 21);

                    Tracker<Player> tr = new Tracker<>(p);
                    tr.nudgeY(10);

                    Crate c = Crate(1, 2);
                    movePtrRight(&c, 9);

                    printf(c"px=%d py=%d sum=%d direct=%d fn=%d cx=%d ty=%d\\n",
                           p.location.x, p.location.y, s, p.this.pos, doubled, c.coords.x, tr.getY());
                    return 0;
                }
                """;
        ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "generic_has_constraints");
        assertEquals(0, res.exitCode(), res.output());
        assertEquals("px=8 py=14 sum=108 direct=777 fn=42 cx=10 ty=14\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("Semantic: generic 'has' / 'has set' constraint violations (E1019 & read-only write E3030)")
    void genericHasConstraintErrors() throws Exception {
        // Missing attribute -> E1019
        SemanticModel m1 = check("""
                struct Vec2 { public int x; }
                class Rock { public int weight; }
                <T has Vec2 pos> int getX(T t) { return t.pos.x; }
                void test() { getX(new Rock()); }
                """);
        assertTrue(m1.diagnostics().errors().stream().anyMatch(d -> "E1019".equals(d.code())),
                "Expected E1019, got: " + m1.diagnostics().errors());

        // Const field cannot satisfy 'has set' -> E1019
        SemanticModel m2 = check("""
                struct Vec2 { public int x; }
                class Frozen { public const Vec2 p = Vec2(); }
                <T has set Vec2 pos> void reset(T t) { t.pos = Vec2(); }
                void test() { reset(new Frozen()); }
                """);
        assertTrue(m2.diagnostics().errors().stream().anyMatch(d -> "E1019".equals(d.code())),
                "Expected E1019, got: " + m2.diagnostics().errors());

        // Writing through read-only 'has' binding -> E3030
        SemanticModel m3 = check("""
                struct Vec2 { public int x; }
                class Mover { public Vec2 p; }
                <T has Vec2 pos> void badWrite(T t) { t.pos = Vec2(); }
                void test() { badWrite(new Mover()); }
                """);
        assertTrue(m3.diagnostics().errors().stream().anyMatch(d -> "E3030".equals(d.code())),
                "Expected E3030, got: " + m3.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation through alias")
    void dummySchemaInvalidationThroughAlias() throws Exception {
        SemanticModel model = check("""
            void test() {
                dummy a = { int x: 23 }
                dummy b = a;

                b.forceSet("x", "hello");

                string result = a.x;
            }
            """);

        assertFalse(model.hasErrors(),
                "A mutation through an alias must not leave a stale schema: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: dummy alias observes changed field type")
    void dummyAliasObservesChangedFieldType(@TempDir Path tempDir)
            throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                dummy a = { int x: 23 }
                dummy b = a;

                b.forceSet("x", "hello");

                int caught = 0;
                try {
                    int result = a.x;
                } catch (CastException e) {
                    caught = 1;
                }

                printf(c"caught=%d\\n", caught);
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_alias_cast");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("caught=1\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation after function call")
    void dummySchemaInvalidationAfterFunctionCall() throws Exception {
        SemanticModel model = check("""
            void change(dummy d) {
                d.forceSet("x", "hello");
            }

            void test() {
                dummy a = { int x: 23 }
                change(a);

                string result = a.x;
            }
            """);

        assertFalse(model.hasErrors(),
                "Schema must not remain stale after a potentially mutating call: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: forceSet with unknown key invalidates schema")
    void forceSetWithUnknownKeyInvalidatesSchema() throws Exception {
        SemanticModel model = check("""
            void test(string key) {
                dummy d = { int x: 23 }

                d.forceSet(key, "hello");

                string result = d.x;
            }
            """);

        assertFalse(model.hasErrors(),
                "Unknown key may have changed the type of x: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("E2E: clearing a dummy through an alias")
    void clearDummyThroughAlias(@TempDir Path tempDir) throws Exception {
        String source = """
            extern int printf(byte* fmt, object... args);

            int main() {
                dummy a = { int x: 23 }
                dummy b = a;

                b.clear();

                int caught = 0;
                try {
                    int result = a.x;
                } catch (NullPointerException e) {
                    caught = 1;
                }

                printf(c"count=%llu caught=%d\\n", a.fieldCount, caught);
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_alias_clear");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("count=0 caught=1\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("Semantic: has set rejects incompatible writable field type")
    void hasSetRejectsNarrowerFieldType() throws Exception {
        SemanticModel model = check("""
            class Animal {}
            class Dog extends Animal {}
            class Cat extends Animal {}

            class Kennel {
                public Dog pet;
            }

            <T has set Animal pet>
            void replace(T obj) {
                obj.pet = new Cat();
            }

            void test() {
                replace(new Kennel());
            }
            """);

        assertTrue(
                model.diagnostics().errors().stream()
                        .anyMatch(d -> "E1019".equals(d.code())),
                "Expected E1019, got: " + model.diagnostics().errors()
        );
    }

    @Test
    @DisplayName("Semantic: read-only has accepts covariant field type")
    void hasAcceptsCovariantFieldType() throws Exception {
        SemanticModel model = check("""
            class Animal {}
            class Dog extends Animal {}

            class Kennel {
                public Dog pet;
            }

            <T has Animal pet>
            Animal getPet(T obj) {
                return obj.pet;
            }

            void test() {
                Animal a = getPet(new Kennel());
            }
            """);

        assertFalse(model.hasErrors(),
                "Read-only access should allow covariance: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema differs across branches")
    void dummySchemaDiffersAcrossBranches() throws Exception {
        SemanticModel model = check("""
            void test(boolean condition) {
                dummy d = { int x: 23 }

                if (condition) {
                    d.forceSet("x", "hello");
                }

                string result = d.x;
            }
            """);

        assertFalse(model.hasErrors(),
                "Field type is not guaranteed after the conditional: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema preserved across branches")
    void dummySchemaPreservedAcrossBranches() throws Exception {
        SemanticModel model = check("""
            void test(boolean condition) {
                dummy d = { int x: 23 }

                if (condition) {
                    d.x = 10;
                } else {
                    d.x = 20;
                }

                string result = d.x;
            }
            """);

        assertTrue(
                model.diagnostics().errors().stream()
                        .anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + model.diagnostics().errors()
        );
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation through object parameter")
    void dummySchemaInvalidationThroughObjectParameter() throws Exception {
        SemanticModel model = check("""
        void change(object obj) {
            dummy d = (dummy) obj;
            d.forceSet("x", "hello");
        }

        void test() {
            dummy a = { int x: 23 }

            change(a);

            string result = a.x;
        }
        """);

        assertFalse(model.hasErrors(),
                "Passing a dummy as object may invalidate its schema: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation through a class field")
    void dummySchemaInvalidationThroughClassField() throws Exception {
        SemanticModel model = check("""
        class Holder {
            public dummy value;
        }

        void test() {
            dummy a = { int x: 23 }

            Holder holder = new Holder();
            holder.value = a;

            holder.value.forceSet("x", "hello");

            string result = a.x;
        }
        """);

        assertFalse(model.hasErrors(),
                "Mutating a dummy through a class field may invalidate its schema: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation through an array alias")
    void dummySchemaInvalidationThroughArrayAlias() throws Exception {
        SemanticModel model = check("""
        void test() {
            dummy a = { int x: 23 }

            dummy[] aliases = new dummy[1];
            aliases[0] = a;

            aliases[0].forceSet("x", "hello");

            string result = a.x;
        }
        """);

        assertFalse(model.hasErrors(),
                "Mutating a dummy through an array may invalidate its schema: "
                        + model.diagnostics().errors());
    }

    @Test
    @DisplayName("Semantic: dummy schema invalidation through an object method")
    void dummySchemaInvalidationThroughObjectMethod() throws Exception {
        SemanticModel model = check("""
        class Holder {
            public dummy value;

            public void change() {
                value.forceSet("x", "hello");
            }
        }

        void test() {
            dummy a = { int x: 23 }

            Holder holder = new Holder();
            holder.value = a;

            holder.change();

            string result = a.x;
        }
        """);

        assertTrue(
                model.diagnostics().errors().stream()
                        .anyMatch(d -> "E3049".equals(d.code())),
                "Expected E3049, got: " + model.diagnostics().errors()
        );
    }

    @Test
    @DisplayName("E2E: dummy mutation through a class field with explicit cast")
    void dummyMutationThroughClassField(@TempDir Path tempDir) throws Exception {
        String source = """
        extern int printf(byte* fmt, object... args);

        class Holder {
            public dummy value;

            public void change() {
                value.forceSet("x", "hello");
            }
        }

        int main() {
            dummy a = { int x: 23 }

            Holder holder = new Holder();
            holder.value = a;

            holder.change();

            string result = (string) a.x;

            printf(c"result=%s\\n", result.cString());
            return 0;
        }
        """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_indirect_mutation");

        assertEquals(0, res.exitCode(), res.output());
        assertEquals("result=hello\n", normalizeNewlines(res.output()));
    }

    @Test
    @DisplayName("E2E: dummy mutation through a class method")
    void dummyMutationThroughClassMethod(@TempDir Path tempDir) throws Exception {
        String source = """
            class Holder {
                public dummy value;

                public void change() {
                    value.forceSet("x", "hello");
                }
            }

            int main() {
                dummy a = { int x: 23 }
                Holder holder = new Holder();
                holder.value = a;

                holder.change();

                string result = (string) a.x;
                if (result != "hello") return 1;

                int caught = 0;
                try {
                    int stale = a.x;
                } catch (CastException e) {
                    caught = 1;
                }

                if (caught != 1) return 2;
                return 0;
            }
            """;

        ClangDriver.ProcessResult res =
                compileAndRun(source, tempDir, "dummy_indirect_method");

        assertEquals(0, res.exitCode(), res.output());
    }
}
