package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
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

class AsAndPatternMatchingTest {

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
        nativeBackend.emitObjectFile(ir, obj, LlvmNativeBackend.OptLevel.O0);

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

    // ==================== 1. Semantics & Flow-Scoping ====================

    @Nested
    @DisplayName("Semantics: 'is', 'as', Flow-Scoping (Java 16+) & Enum Variant Fields")
    class SemanticAndFlowScopingTests {

        @Test
        @DisplayName("Validates Java 16+ flow-scoping across if/else, early returns, &&, ||, !, ternary, while, and for")
        void validFlowScopingPatterns() throws Exception {
            assertNoErrors(analyze("""
                    class Animal { public int legs = 4; }
                    class Dog extends Animal { public int barkLevel = 5; }
                    class Cat extends Animal { public int lives = 9; }

                    Animal fetch() { return new Dog(); }

                    int testAll(Animal a, Animal b) {
                        // 1. Standard if + &&
                        if (a is Dog d && d.barkLevel > 3) {
                            int x = d.barkLevel;
                        }

                        // 2. Reusing same pattern name in consecutive non-escaping ifs
                        if (a is Dog d) {
                            int y = d.barkLevel;
                        } else if (a is Cat d) {
                            int z = d.lives;
                        }

                        // 3. Negated if with else
                        if (!(a is Dog d)) {
                            int nope = 0;
                        } else {
                            int ok = d.barkLevel;
                        }

                        // 4. Negated || guard escaping into enclosing scope
                        if (!(a is Dog d1) || !(b is Cat c1)) {
                            return -1;
                        }
                        int escaped = d1.barkLevel + c1.lives;

                        // 5. Ternary both positive and negated
                        int t1 = a is Dog td ? td.barkLevel : 0;
                        int t2 = !(b is Cat tc) ? 0 : tc.lives;

                        // 6. 'as' binding: non-escaping ifs can reuse name; early-return escapes
                        if (fetch() as f != null) {
                            int l = f.legs;
                        }
                        if (fetch() as f is Dog fd) {
                            int l = f.legs + fd.barkLevel;
                        }
                        if (!(fetch() as kept is Dog kd)) {
                            return escaped;
                        }
                        return escaped + t1 + t2 + kept.legs + kd.barkLevel;
                    }
                    """));
        }

        @Test
        @DisplayName("Rejects out-of-scope pattern variable access, shadowing conflicts, and incompatible 'is' types")
        void rejectsInvalidFlowScopingAndTypes() throws Exception {
            // Pattern var not in scope in else branch -> E3073
            assertHasError(analyze("""
                    class A {}
                    class B extends A { public int x; }
                    int f(A a) {
                        if (a is B b) { return b.x; } else { return b.x; }
                    }
                    """), "E3073");

            // Pattern var not in scope after non-exiting if -> E3073
            assertHasError(analyze("""
                    class A {}
                    class B extends A { public int x; }
                    int f(A a) {
                        if (a is B b) { int y = b.x; }
                        return b.x;
                    }
                    """), "E3073");

            // Negated pattern var NOT in scope in then branch -> E3073
            assertHasError(analyze("""
                    class A {}
                    class B extends A { public int x; }
                    int f(A a) {
                        if (!(a is B b)) { return b.x; }
                        return 0;
                    }
                    """), "E3073");

            // Duplicate binding on && or shadowing local variable -> E3047
            assertHasError(analyze("""
                    class A {}
                    class B extends A {}
                    void f(A a) {
                        int d = 1;
                        if (a is B d) {}
                    }
                    """), "E3047");
            assertHasError(analyze("""
                    class A {}
                    class B extends A {}
                    void f(A a, A b) {
                        if (a is B x && b is B x) {}
                    }
                    """), "E3047");
            assertHasError(analyze("""
                    class A {}
                    class B extends A {}
                    void f(A a) {
                        if (!(a is B x)) { return; }
                        if (a is B x) {}
                    }
                    """), "E3047");

            // Inconvertible types -> E3063
            assertHasError(analyze("class Dog {} class Cat {} boolean f(Dog d) { return d is Cat; }"), "E3063");
            assertHasError(analyze("boolean f(int x) { return x is string; }"), "E3063");
            assertHasError(analyze("interface I {} struct S { int x; } boolean f(S s) { return s is I; }"), "E3063");
            assertHasError(analyze("interface I {} record class R { int x; } boolean f(R r) { return r is I; }"), "E3063");
            assertHasError(analyze("annotation A { int x; } boolean f(object o) { return o is A; }"), "E1009");
        }

        @Test
        @DisplayName("Validates private const fields inside enum variant bodies and rejects uninitialized or public ones")
        void enumVariantFieldSemantics() throws Exception {
            assertNoErrors(analyze("""
                    interface Op { int apply(int a, int b); }
                    enum Calc implements Op {
                        SUM {
                            @Override
                            public int apply(int a, int b) { return a + b; }
                        },
                        MUL {
                            int factor = 2;
                            @Override
                            public int apply(int a, int b) { return factor * this.factor * a * b; }
                        }
                    }
                    """));

            // Uninitialized variant field -> E2017
            assertHasError(analyze("enum E { A { int x; } }"), "E2017");
            // Public / static variant field -> E2065
            assertHasError(analyze("enum E { A { public int x = 1; } }"), "E2065");
            assertHasError(analyze("enum E { A { static int x = 1; } }"), "E2065");
            // Mutating variant field -> E3030
            assertHasError(analyze("""
                    enum E {
                        A {
                            int x = 1;
                            @Override
                            public string toString() { x = 2; return "A"; }
                        }
                    }
                    """), "E3030");
            // Variant field not visible from another variant -> E3073
            assertHasError(analyze("""
                    enum E {
                        A { int secret = 1; },
                        B {
                            @Override
                            public string toString() { return secret.toString(); }
                        }
                    }
                    """), "E3073");
        }

        @Test
        @DisplayName("Validates 'is' with primitives, numeric protocols, stack optionals T?, and rejects bindings on numeric protocols")
        void primitiveNumericProtocolAndOptionalTypeChecks() throws Exception {
            // Valid primitive, numeric protocol, optional T?, and monomorphized generic 'is'
            SemanticModel ok = analyze("""
                    <T extends FloatingPoint> int classifyFloat(T x) {
                        if (x is half h) return 16;
                        if (x is float f) return 32;
                        if (x is double d) return 64;
                        if (x is decimal m) return 128;
                        return 0;
                    }

                    <T> boolean isObjectRef(T x) {
                        return x is object;
                    }

                    int testAll(int a, double b, const int? opt) {
                        boolean p1 = a is Number && a is Integer && a is SignedNumber && a is Signed;
                        boolean p2 = !(a is Unsigned) && !(a is FloatingPoint) && !(a is double);
                        boolean p3 = b is Number && b is SignedNumber && b is FloatingPoint && !(b is Integer);
                        int v = (opt is int n) ? n : 0;
                        boolean p4 = opt is Integer;
                        return classifyFloat(1.5f) + classifyFloat(2.5) + (isObjectRef(a) ? 1 : 0) + v + (p1 && p2 && p3 && p4 ? 1 : 0);
                    }
                    """);
            assertFalse(ok.hasErrors(), "Unexpected errors: " + ok.diagnostics().errors());

            // Numeric protocols cannot bind a pattern variable -> E3063
            assertHasError(analyze("boolean f(double x) { return x is FloatingPoint v; }"), "E3063");
            assertHasError(analyze("boolean f(int x) { return x is Number n; }"), "E3063");
            assertHasError(analyze("boolean f(int? x) { return x is Integer n; }"), "E3063");

            // Non-numeric primitive against numeric protocol outside generics -> E3063
            assertHasError(analyze("boolean f(boolean b) { return b is Number; }"), "E3063");
        }
    }

    // ==================== 2. Native LLVM 21 + Clang E2E ====================

    @Nested
    @DisplayName("Native LLVM 21 + Clang E2E: 'is', 'as', Flow-Scoping & Enum Refinements")
    class EndToEndTests {

        @Test
        @DisplayName("Class hierarchy 'is', null handling, guard-clause flow-scoping, &&/||, ternary, and while/for")
        void classIsAndFlowScopingE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    class Node {
                        public int val;
                        public Node next;
                        public Node(int val, Node next) {
                            this.val = val;
                            this.next = next;
                        }
                    }

                    class SpecialNode extends Node {
                        public int bonus;
                        public SpecialNode(int val, int bonus, Node next) {
                            super(val, next);
                            this.bonus = bonus;
                        }
                    }

                    int scorePair(Node a, Node b) {
                        if (!(a is SpecialNode sa) || !(b is SpecialNode sb)) {
                            return -1;
                        }
                        return sa.bonus + sb.bonus;
                    }

                    int main() {
                        Node n3 = new SpecialNode(3, 30, null);
                        Node n2 = new Node(2, n3);
                        Node n1 = new SpecialNode(1, 10, n2);
                        Node nul = null;

                        // Traverse using while + 'is' pattern matching
                        int total = 0;
                        Node cur = n1;
                        while (cur is Node n) {
                            total += n.val;
                            if (n is SpecialNode sn && sn.bonus >= 10) {
                                total += sn.bonus;
                                sn = null; // pattern var is a local slot, reassigning does not affect n
                            }
                            cur = n.next;
                        }

                        int nulCheck = (nul is Node || nul is SpecialNode || nul is object) ? 1 : 0;
                        int pairOk = scorePair(n1, n3);
                        int pairFail = scorePair(n1, n2);
                        int tern = !(n3 is SpecialNode sp) ? 0 : sp.bonus;

                        printf(c"%d|%d|%d|%d|%d\\n", total, nulCheck, pairOk, pairFail, tern);
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "is_class_flow");
            assertEquals(0, run.exitCode());
            assertEquals("46|0|40|-1|30\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Interface, object, struct, record struct, and enum dynamic 'is' + non-aborting unboxing")
        void interfaceObjectAndValueUnboxIsE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    interface A { int aVal(); }
                    interface B { int bVal(); }

                    class Both implements A, B {
                        int k;
                        public Both(int k) { this.k = k; }
                        @Override public int aVal() { return k + 1; }
                        @Override public int bVal() { return k + 2; }
                    }

                    class OnlyA implements A {
                        @Override public int aVal() { return 100; }
                    }

                    record struct BoxedVal implements A {
                        int v;
                        @Override public int aVal() { return this.v(); }
                    }

                    enum Tag : ubyte implements A {
                        FIRST = 7 {
                            @Override public int aVal() { return 77; }
                        }
                    }

                    int inspect(A item) {
                        if (item is B b) {
                            return b.bVal();
                        }
                        if (item is BoxedVal bv) {
                            return bv.v() * 10;
                        }
                        if (item is Tag t) {
                            return (int) t.value() + t.aVal();
                        }
                        if (item is OnlyA oa) {
                            return oa.aVal();
                        }
                        return -1;
                    }

                    int main() {
                        object o1 = new Both(10);
                        object o2 = new OnlyA();
                        object oNull = null;

                        int r1 = o1 is B b1 ? b1.bVal() : -1;
                        int r2 = o2 is B b2 ? b2.bVal() : -2;
                        int r3 = oNull is A a0 ? a0.aVal() : -3;

                        A i1 = new Both(20);
                        A i2 = BoxedVal(5);
                        A i3 = Tag.FIRST;
                        A i4 = new OnlyA();
                        A iNull = null;

                        int primOk = (42 is int n && n == 42) ? 1 : 0;

                        printf(c"%d|%d|%d|%d|%d|%d|%d|%d|%d\\n",
                                r1, r2, r3,
                                inspect(i1), inspect(i2), inspect(i3), inspect(i4), inspect(iNull),
                                primOk);
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "is_iface_unbox");
            assertEquals(0, run.exitCode());
            assertEquals("12|-2|-3|22|50|84|100|-1|1\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Inline 'expr as name' evaluates expression exactly once and combines with 'is' and early-return")
        void asBindingSingleEvalAndFlowE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    int calls = 0;

                    class Base { public int id; public Base(int id) { this.id = id; } }
                    class Sub extends Base {
                        public int extra;
                        public Sub(int id, int extra) { super(id); this.extra = extra; }
                    }

                    Base nextObj(boolean makeSub) {
                        calls++;
                        if (makeSub) {
                            return new Sub(calls * 10, calls);
                        }
                        return new Base(calls * 10);
                    }

                    int compute(boolean flag) {
                        if (!(nextObj(flag) as obj is Sub sub)) {
                            return obj.id;
                        }
                        return obj.id + sub.extra;
                    }

                    int main() {
                        int a = compute(true);
                        int b = compute(false);
                        int c = 0;
                        if (nextObj(true) as x is Sub s && x.id == 30) {
                            c = x.id + s.extra;
                        }
                        printf(c"%d|%d|%d|%d\\n", a, b, c, calls);
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "as_binding_e2e");
            assertEquals(0, run.exitCode());
            assertEquals("11|20|33|3\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Enum variant-local fields work natively, and fieldless enums omit redundant @__mar_enum_data_*")
        void enumVariantFieldsAndNoRedundantDataTableE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    interface MyOp {
                        int op(int a, int b);
                    }

                    enum Plain { A, B, C }

                    enum MyEnum implements MyOp {
                        SUM {
                            @Override
                            public int op(int a, int b) {
                                return a + b;
                            }
                        },
                        MUL {
                            int factor = 2;

                            @Override
                            public int op(int a, int b) {
                                return factor * a * b;
                            }
                        }
                    }

                    int main() {
                        MyOp o1 = MyEnum.SUM;
                        MyOp o2 = MyEnum.MUL;
                        int unboxOk = (o2 is MyEnum e && e == MyEnum.MUL) ? 1 : 0;
                        printf(c"%d|%d|%d|%d\\n", o1.op(3, 4), o2.op(3, 4), Plain.B.ordinal(), unboxOk);
                        return 0;
                    }
                    """;

            // Verify generated IR omits @__mar_enum_data_* for both fieldless enums (Plain and MyEnum)!
            List<Statement> stmts = parse(src);
            SemanticModel model = new SemanticChecker().analyze(stmts);
            assertNoErrors(model);
            String ir = new LlvmCodeGenerator(model).generate(stmts);
            assertFalse(ir.contains("__mar_enum_data_"), () -> "Fieldless enums should not emit __mar_enum_data_:\n" + ir);

            ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_variant_fields");
            assertEquals(0, run.exitCode());
            assertEquals("7|24|1|1\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Multi-module 'is' and 'as' across separately compiled files")
        void multiModuleIsAndAsE2E(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
            writeFile(srcDir, "domain/shapes.mar", """
                    public interface Shape { int area(); }
                    public class Circle implements Shape {
                        public int r;
                        public Circle(int r) { this.r = r; }
                        @Override public int area() { return r * r * 3; }
                    }
                    public record struct Square implements Shape {
                        int side;
                        @Override public int area() { return side() * side(); }
                    }
                    """);
            Path entry = writeFile(srcDir, "app/main.mar", """
                    import ffi.stdio;
                    import domain.shapes as s;

                    int describe(s.Shape sh) {
                        if (sh is s.Circle c) {
                            return c.r;
                        }
                        if (!(sh is s.Square sq)) {
                            return -1;
                        }
                        return sq.side() * 10;
                    }

                    int main() {
                        s.Shape a = new s.Circle(4);
                        s.Shape b = s.Square(5);
                        printf(c"%d|%d\\n", describe(a), describe(b));
                        return 0;
                    }
                    """);

            MarProjectCompiler compiler = new MarProjectCompiler();
            MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                    entry, srcDir, tempDir.resolve("is_multi"), LlvmNativeBackend.OptLevel.O0
            );
            assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

            ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
            assertEquals(0, run.exitCode());
            assertEquals("4|50\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Primitives, numeric protocols, generic 'is' dispatch, stack optionals T?, and sized 'object[]' + ARC cleanup")
        void primitivesNumericProtocolsOptionalsAndObjectArraysE2E(@TempDir Path tempDir) throws Exception {
            String source = """
                    extern long __mar_arc_live_count();

                    class Tag {
                        public int id;
                        public Tag(int id) { this.id = id; }
                    }

                    struct Pair<K, V> {
                        public K key;
                        public V value;
                        public Pair() {}
                        public Pair(K key, V value) {
                            this.key = key;
                            this.value = value;
                        }
                    }

                    <T extends FloatingPoint> int floatWidth(T x) {
                        if (x is half h) {
                            return h > 0.0h ? 16 : -16;
                        } else if (x is float f) {
                            return f > 0.0f ? 32 : -32;
                        } else if (x is double d) {
                            return d > 0.0 ? 64 : -64;
                        } else if (x is decimal m) {
                            return m > 0.0m ? 128 : -128;
                        }
                        return 0;
                    }

                    <T extends Number> int numberKind(T x) {
                        if (x is FloatingPoint) return 3;
                        if (x is Signed) return 1;
                        if (x is Unsigned) return 2;
                        return 0;
                    }

                    <T> boolean sameAsObj(T candidate, object target) {
                        if (candidate is object o) {
                            return o === target;
                        }
                        return false;
                    }
                    
                    int runChecks() {
                        // 1. Numeric protocol & primitive-to-primitive 'is'
                        int si = -10;
                        uint ui = 10u;
                        double d = 3.5;
                        if (!(si is Number && si is Integer && si is SignedNumber && si is Signed)) return 1;
                        if (si is Unsigned || si is FloatingPoint || si is double) return 2;
                        if (!(ui is Number && ui is Integer && ui is Unsigned)) return 3;
                        if (ui is Signed || ui is SignedNumber || ui is FloatingPoint) return 4;
                        if (!(d is Number && d is SignedNumber && d is FloatingPoint)) return 5;
                        if (d is Integer || d is int) return 6;

                        // 2. Monomorphized generic dispatch via 'is' (math-style)
                        if (floatWidth(1.0h) != 16) return 7;
                        if (floatWidth(1.0f) != 32) return 8;
                        if (floatWidth(1.0) != 64) return 9;
                        if (floatWidth(1.0m) != 128) return 10;
                        if (numberKind(si) != 1 || numberKind(ui) != 2 || numberKind(d) != 3) return 11;

                        // 3. Monomorphized generic 'T is object o' (int -> false, class -> identity check)
                        Tag t = new Tag(42);
                        if (sameAsObj(123, t)) return 12;
                        if (!sameAsObj(t, t)) return 13;
                        if (sameAsObj(new Tag(42), t)) return 14;

                        // 4. Stack optionals T? (present, null, const int?, and ARC string?)
                        int? presentOpt = 77;
                        int? emptyOpt = null;
                        const int? constOpt = 5;
                        if (!(presentOpt is int pv && pv == 77)) return 15;
                        if (!(presentOpt is Integer) || (presentOpt is FloatingPoint)) return 16;
                        if (emptyOpt is int ev) return 17;
                        if (emptyOpt is Integer) return 18;
                        if (!(constOpt is int cv && cv == 5)) return 19;

                        string? strOpt = "hello";
                        string? strEmpty = null;
                        if (!(strOpt is string sv && sv == "hello")) return 20;
                        if (strEmpty is string _) return 21;

                        // 5. Sized 'object': sizeof(object), object[], and Pair<string, object>[] with ARC cleanup
                        if (sizeof(object) != 8ul) return 22;
                        object[] objs = new object[2];
                        objs[0] = t;
                        objs[1] = new Tag(99);
                        if (!(objs[0] is Tag t0 && t0.id == 42)) return 23;
                        if (!(objs[1] is Tag t1 && t1.id == 99)) return 24;

                        Pair<string, object>[] pairs = new Pair<string, object>[1];
                        pairs[0] = Pair<string, object>("me", t);
                        if (pairs[0].key != "me" || pairs[0].value !== t) return 25;
                        return 0;
                    }

                    int main() {
                        int rc = runChecks();
                        if (rc != 0) return rc;
                        if (__mar_arc_live_count() != 0) return 26;
                        return 0;
                    }
                    """;
            ClangDriver.ProcessResult res = compileAndRun(source, tempDir, "stage_prim_is_and_object_array");
            assertEquals(0, res.exitCode(), res.output());
        }
    }
}