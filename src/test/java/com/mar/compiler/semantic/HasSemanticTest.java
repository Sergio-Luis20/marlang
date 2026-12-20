package com.mar.compiler.semantic;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.HasCheckExpression;
import com.mar.compiler.ast.concrete.expression.MemberAccessExpression;
import com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.IfStatement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.model.HasResolution;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class HasSemanticTest {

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

    @Nested
    @DisplayName("Parser: 'has', 'has set', 'obj.this.member', and 'Ret(P...)^' delegates")
    class ParserTests {

        @Test
        @DisplayName("Parses 'has', 'has set', optional binding, delegate types, and 'obj.this.member'")
        void parsesHasAndDirectThis() throws Exception {
            List<Statement> stmts = parse("""
                    void f(object o) {
                        if (o has int x) {}
                        if (o has set int y) {
                            int a = o.this.y;
                        }
                        if (o has void(double, string)^ cb) {
                            cb(1.0, "hi");
                        }
                        if (o has set string) {}
                    }
                    """);
            FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmts.getFirst());
            IfStatement if1 = assertInstanceOf(IfStatement.class, fn.body().statements().getFirst());
            HasCheckExpression h1 = assertInstanceOf(HasCheckExpression.class, if1.condition());
            assertFalse(h1.writable());
            assertTrue(h1.hasBinding());
            assertEquals("x", h1.bindingName().lexeme());

            IfStatement if2 = assertInstanceOf(IfStatement.class, fn.body().statements().get(1));
            HasCheckExpression h2 = assertInstanceOf(HasCheckExpression.class, if2.condition());
            assertTrue(h2.writable());
            assertEquals("y", h2.bindingName().lexeme());

            IfStatement if3 = assertInstanceOf(IfStatement.class, fn.body().statements().get(2));
            HasCheckExpression h3 = assertInstanceOf(HasCheckExpression.class, if3.condition());
            assertFalse(h3.writable());
            assertEquals("cb", h3.bindingName().lexeme());

            IfStatement if4 = assertInstanceOf(IfStatement.class, fn.body().statements().get(3));
            HasCheckExpression h4 = assertInstanceOf(HasCheckExpression.class, if4.condition());
            assertTrue(h4.writable());
            assertFalse(h4.hasBinding());

            // Also verify directThis flag on MemberAccessExpression
            var varDecl = (com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement)
                    ((com.mar.compiler.ast.concrete.statement.BlockStatement) if2.thenBranch()).statements().getFirst();
            MemberAccessExpression mem = assertInstanceOf(MemberAccessExpression.class, varDecl.declarators().getFirst().initializer());
            assertTrue(mem.directThis());
            assertEquals("y", mem.identifier().lexeme());
        }
    }

    @Nested
    @DisplayName("Semantics: 'has', 'has set', '@Expose', 'obj.this.x', Flow-Scoping & Delegates")
    class SemanticTests {

        @Test
        @DisplayName("Validates static & dynamic 'has', 'has set', 'as' chaining, 'obj.this.x', and early-return flow-scoping")
        void validHasAndHasSetFlowScoping() throws Exception {
            assertNoErrors(analyze("""
                    class Vec2 {
                        public double x;
                        public double y;
                        public Vec2(double x, double y) { this.x = x; this.y = y; }
                    }

                    class Entity {
                        @Expose
                        public Vec2 pos { get; set; } = new Vec2(0.0, 0.0);
                        public Vec2 vel { get; set; } = new Vec2(1.0, 1.0);
                        public int posAlias = 42;
                        public int vec = 99;

                        public void tick(double dt, string tag) {}
                    }

                    struct PointHolder {
                        public Vec2 p;
                    }

                    Entity fetchEntity() { return new Entity(); }

                    int test(Entity e, object o, PointHolder h) {
                        // 1. Read-only 'has' with mutation of referenced object & local reassignment
                        if (o has Vec2 v) {
                            v.x = 3.0;
                            v = new Vec2(1.0, 2.0);
                        }

                        // 2. Writable 'has set' with shadowing escape 'e.this.vec'
                        if (e has set Vec2 vec) {
                            e.vec = new Vec2(vec.x + 1.0, vec.y);
                            int realVec = e.this.vec;
                        }

                        // 3. Guard clause early-return escaping BOTH 'v' and 'e.v = ...'
                        if (!(e has set Vec2 v2)) {
                            return -1;
                        }
                        e.v2 = new Vec2(v2.x, v2.y);

                        // 4. Combining 'expr as obj has set T name'
                        if (fetchEntity() as fetched has set Vec2 p) {
                            fetched.p = new Vec2(p.x, p.y);
                        }

                        // 5. Method delegate 'Ret(P...)^' matching via 'has'
                        if (o has void(double, string)^ fn) {
                            fn(0.16, "frame");
                        }

                        // 6. Struct value receiver with static 'has set'
                        if (h has set Vec2 hp) {
                            h.hp = new Vec2(hp.x, hp.y);
                        }

                        return 0;
                    }
                    """));
        }

        @Test
        @DisplayName("Statically resolves final types (struct/record/enum) and respects @Expose and ambiguity -> ALWAYS_FALSE")
        void staticHasResolutionAndExpose() throws Exception {
            String src = """
                    struct PairNoExpose {
                        public int a;
                        public int b;
                    }
                    struct PairWithExpose {
                        @Expose public int a;
                        public int b;
                    }
                    record struct Rec {
                        int x;
                        string name;
                    }
                    void check(PairNoExpose p1, PairWithExpose p2, Rec r) {
                        boolean b1 = p1 has int;
                        boolean b2 = p2 has int;
                        boolean b3 = r has int;
                        boolean b4 = r has set int;
                    }
                    """;
            List<Statement> stmts = parse(src);
            SemanticModel model = new SemanticChecker().analyze(stmts);
            assertNoErrors(model);

            FunctionDeclarationStatement fn = (FunctionDeclarationStatement) stmts.get(3);
            List<Statement> body = fn.body().statements();

            HasCheckExpression h1 = (HasCheckExpression) ((com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement) body.get(0)).declarators().getFirst().initializer();
            HasCheckExpression h2 = (HasCheckExpression) ((com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement) body.get(1)).declarators().getFirst().initializer();
            HasCheckExpression h3 = (HasCheckExpression) ((com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement) body.get(2)).declarators().getFirst().initializer();
            HasCheckExpression h4 = (HasCheckExpression) ((com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement) body.get(3)).declarators().getFirst().initializer();

            assertEquals(HasResolution.Kind.ALWAYS_FALSE, model.getHasResolution(h1).orElseThrow().kind());
            assertEquals(HasResolution.Kind.STATIC_FIELD, model.getHasResolution(h2).orElseThrow().kind());
            assertEquals("a", model.getHasResolution(h2).orElseThrow().field().name());
            assertEquals(HasResolution.Kind.STATIC_RECORD_ACCESSOR, model.getHasResolution(h3).orElseThrow().kind());
            assertEquals(HasResolution.Kind.ALWAYS_FALSE, model.getHasResolution(h4).orElseThrow().kind());
        }

        @Test
        @DisplayName("Validates '@Expose' errors (duplicate same type, static member, invalid target, arguments)")
        void exposeValidationErrors() throws Exception {
            // Duplicate @Expose for same field type -> E2066
            assertHasError(analyze("""
                    class C {
                        @Expose public int a;
                        @Expose public int b;
                    }
                    """), "E2066");

            // Duplicate @Expose between field and property of same type -> E2066
            assertHasError(analyze("""
                    class C {
                        @Expose public int a;
                        @Expose public int b { get; set; }
                    }
                    """), "E2066");

            // Duplicate @Expose between two methods of same signature -> E2066
            assertHasError(analyze("""
                    class C {
                        @Expose public int f(int x) { return x; }
                        @Expose public int g(int y) { return y; }
                    }
                    """), "E2066");

            // Duplicate @Expose between raw fn field and method with matching delegate signature -> E2066
            assertHasError(analyze("""
                    class C {
                        @Expose public int(int) cb;
                        @Expose public int run(int x) { return x; }
                    }
                    """), "E2066");

            // @Expose on static member -> E2066
            assertHasError(analyze("class C { @Expose public static int x; }"), "E2066");
            // @Expose on class or top-level function -> E2066
            assertHasError(analyze("@Expose class C {}"), "E2066");
            assertHasError(analyze("@Expose void f() {}"), "E2066");
            // @Expose with arguments -> E2056
            assertHasError(analyze("class C { @Expose(\"x\") public int a; }"), "E2056");
        }

        @Test
        @DisplayName("Rejects invalid 'has' / 'has set' usages, out-of-scope bindings, const value receivers, and static type mismatches")
        void rejectsInvalidHasUsages() throws Exception {
            // Primitive / void receiver -> E3064
            assertHasError(analyze("boolean f(int x) { return x has int; }"), "E3064");
            // void / annotation attribute type -> E3064 / E1009
            assertHasError(analyze("boolean f(object o) { return o has void; }"), "E3064");
            assertHasError(analyze("annotation A {} boolean f(object o) { return o has A; }"), "E1009");

            // Writable 'has set' with binding on non-variable expression (without 'as') -> E3064
            assertHasError(analyze("""
                    object getObj() { return null; }
                    void f() {
                        if (getObj() has set int x) {}
                    }
                    """), "E3064");

            // Writable 'has set' on const struct value -> E3064
            assertHasError(analyze("""
                    struct S { public int x; }
                    void f() {
                        const S s = S();
                        if (s has set int n) {}
                    }
                    """), "E3064");

            // 'obj.x = ...' outside 'has set' scope -> E3066 (member does not exist on object)
            assertHasError(analyze("""
                    void f(object o) {
                        if (o has set int x) { o.x = 1; }
                        o.x = 2;
                    }
                    """), "E3066");

            // Assigning incompatible type to static 'has set' underlying subtype (Dog field queried as Animal, assigned Cat) -> E3032
            assertHasError(analyze("""
                    class Animal {}
                    class Dog extends Animal {}
                    class Cat extends Animal {}
                    struct Kennel { public Dog pet; }
                    void f(Kennel k) {
                        if (k has set Animal a) {
                            k.a = new Cat();
                        }
                    }
                    """), "E3032");

            // Cannot dereference delegate type Ret(P...)^ -> E3017
            assertHasError(analyze("""
                    void f(int(int)^ d) {
                        var raw = *d;
                    }
                    """), "E3017");

            // Cannot take address of 'has set' binding -> E3014
            assertHasError(analyze("""
                    struct S { public int x; }
                    void f(S s) {
                        if (s has set int n) {
                            int* p = &s.n;
                        }
                    }
                    """), "E3014");
        }

        @Test
        @DisplayName("Validates managed delegate types Ret(P...)^: implicit promotion from raw fn ptr, calling, and sizeof")
        void delegateTypeSemantics() throws Exception {
            assertNoErrors(analyze("""
                    int add1(int x) { return x + 1; }
                    int apply(int(int)^ fn, int v) {
                        return fn(v);
                    }
                    int test() {
                        int(int)^ d = add1;
                        ulong sz = sizeof(int(int)^);
                        return apply(add1, d(5));
                    }
                    """));
        }
    }
}