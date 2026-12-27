package com.mar.compiler.semantic;

import com.mar.compiler.Token;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.*;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class OoAndAnnotationSemanticTest {

    // ==================== Harness ====================

    private record CompiledUnit(ModuleId id, List<Statement> statements, SemanticModel model) {
    }

    private List<Statement> parseProgram(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            List<Token> tokens = lexer.getTokens();
            return new Parser(tokens).parseStatements(t -> !t.isAtEnd());
        }
    }

    private SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parseProgram(source));
    }

    private Map<String, CompiledUnit> analyzeProject(LinkedHashMap<String, String> moduleSources) throws Exception {
        Map<String, CompiledUnit> units = new LinkedHashMap<>();
        Map<List<String>, SemanticModel> bySegments = new LinkedHashMap<>();

        ImportBinder.ModuleResolver resolver = new ImportBinder.ModuleResolver() {
            @Override
            public Optional<SemanticModel> resolveModule(List<String> segments) {
                return Optional.ofNullable(bySegments.get(segments));
            }

            @Override
            public List<SemanticModel> resolveWildcardDirectory(List<String> directorySegments) {
                List<SemanticModel> result = new ArrayList<>();
                for (var entry : bySegments.entrySet()) {
                    List<String> segs = entry.getKey();
                    if (segs.size() == directorySegments.size() + 1
                            && segs.subList(0, directorySegments.size()).equals(directorySegments)) {
                        result.add(entry.getValue());
                    }
                }
                return result;
            }
        };

        for (var entry : moduleSources.entrySet()) {
            List<String> segments = Arrays.asList(entry.getKey().split("\\."));
            ModuleId id = new ModuleId(segments, null);
            List<Statement> stmts = parseProgram(entry.getValue());
            SemanticModel model = new SemanticModel(TargetLayout.DEFAULT_64BIT, id);

            new ImportBinder(model, resolver).bind(stmts);
            new DeclarationCollector(model).collect(stmts);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);

            units.put(entry.getKey(), new CompiledUnit(id, stmts, model));
            bySegments.put(segments, model);
        }
        return units;
    }

    private static LinkedHashMap<String, String> modules(String... kvPairs) {
        assertEquals(0, kvPairs.length % 2);
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < kvPairs.length; i += 2) {
            map.put(kvPairs[i], kvPairs[i + 1]);
        }
        return map;
    }

    private static void assertNoErrors(SemanticModel model) {
        assertFalse(model.hasErrors(), () -> "Expected no semantic errors, got: " + model.diagnostics().errors());
    }

    private static void assertHasError(SemanticModel model, String code) {
        boolean found = model.diagnostics().errors().stream().anyMatch(d -> code.equals(d.code()));
        assertTrue(found, () -> "Expected error [" + code + "], got: " + model.diagnostics().errors());
    }

    // ==================== 1. Parser & AST Tests ====================

    @Nested
    @DisplayName("Parser: class, interface, annotation & @AnnotationUse")
    class ParserTests {

        @Test
        @DisplayName("Parses class, interface, annotation declarations and annotation uses on all targets")
        void parsesAllOoAndAnnotationForms() throws Exception {
            List<Statement> stmts = parseProgram("""
                    annotation Author {
                        string name;
                        int version = 1;
                    }

                    @Author(name = "Mar", version = 2,)
                    sealed interface Printable extends Readable, Writable permits BaseDoc {
                        static const int MAX = 100;
                        string render();
                        string summary() { return "doc"; }
                    }

                    @Deprecated("old")
                    abstract class BaseDoc implements Printable {
                        @Author(name = "field")
                        protected int id = 0;

                        @Author(name = "ctor")
                        BaseDoc(@Author(name = "param") int id) {
                            this.id = id;
                        }

                        @Override
                        public string render() {
                            @Author(name = "local")
                            int x = id;
                            return x.toString();
                        }
                    }
                    """);

            assertEquals(3, stmts.size());
            AnnotationDeclarationStatement anno = assertInstanceOf(AnnotationDeclarationStatement.class, stmts.getFirst());
            assertEquals("Author", anno.name().lexeme());
            assertEquals(2, anno.fields().size());

            InterfaceDeclarationStatement iface = assertInstanceOf(InterfaceDeclarationStatement.class, stmts.get(1));
            assertEquals("Printable", iface.name().lexeme());
            assertEquals(1, iface.annotations().size());
            assertEquals(2, iface.annotations().getFirst().arguments().size());
            assertEquals(2, iface.extendedInterfaces().size());
            assertEquals(1, iface.permittedSubtypes().size());
            assertEquals(3, iface.members().size());

            ClassDeclarationStatement cls = assertInstanceOf(ClassDeclarationStatement.class, stmts.get(2));
            assertEquals("BaseDoc", cls.name().lexeme());
            assertEquals(1, cls.annotations().size());
            assertEquals("Deprecated", cls.annotations().getFirst().simpleName());
            assertEquals(1, cls.implementedInterfaces().size());
            assertEquals(3, cls.members().size());
        }

        @Test
        @DisplayName("Rejects invalid annotation syntax, methods/ctors in annotation body, and orphan annotations")
        void rejectsMalformedAnnotations() {
            assertThrows(SyntaxException.class, () -> parseProgram("@Author(1, 2) class A {}"));
            assertThrows(SyntaxException.class, () -> parseProgram("@ class A {}"));
            assertThrows(SyntaxException.class, () -> parseProgram("void f() { @Deprecated return; }"));
            assertThrows(SyntaxException.class, () -> parseProgram("annotation Bad { void m() {} }"));
            assertThrows(SyntaxException.class, () -> parseProgram("annotation Bad { Bad() {} }"));
        }
    }

    // ==================== 2. Annotations Semantics ====================

    @Nested
    @DisplayName("Semantics: Annotations & Compiler Intrinsics")
    class AnnotationSemanticTests {

        @Test
        @DisplayName("User annotations validate required fields, defaults, positional value, named args, and constants")
        void userAnnotationsValidation() throws Exception {
            SemanticModel ok = analyze("""
                    const int VER = 3;
                    annotation Tag {
                        string value;
                    }
                    annotation Meta {
                        string author;
                        int version = 1;
                    }

                    @Tag("core")
                    @Meta(author = "Mar", version = VER)
                    class Service {
                        @Meta(author = "only-required")
                        int count = 0;

                        @Tag("init")
                        Service(@Tag("arg") int x) { count = x; }
                    }

                    @Deprecated
                    @Deprecated("use new_fn")
                    @Deprecated(message = "old", since = "0.1")
                    @SuppressWarnings("unused")
                    void old_fn() {}
                    """);
            assertNoErrors(ok);

            // Missing required field -> E2056
            assertHasError(analyze("""
                    annotation Meta { string author; int version = 1; }
                    @Meta(version = 2)
                    class S {}
                    """), "E2056");

            // Unknown argument -> E2056
            assertHasError(analyze("""
                    annotation Meta { string author; }
                    @Meta(nope = "x", author = "a")
                    class S {}
                    """), "E2056");

            // Duplicate argument -> E2056
            assertHasError(analyze("""
                    annotation Meta { string author; }
                    @Meta(author = "a", author = "b")
                    class S {}
                    """), "E2056");

            // Incompatible type -> E2056
            assertHasError(analyze("""
                    annotation Meta { int version; }
                    @Meta(version = "not-int")
                    class S {}
                    """), "E2056");

            // Positional on multi-field without 'value' -> E2056
            assertHasError(analyze("""
                    annotation Pair { int a; int b; }
                    @Pair(1)
                    class S {}
                    """), "E2056");

            // Non-constant argument -> E2057
            assertHasError(analyze("""
                    annotation Tag { int n; }
                    int runtime_val() { return 5; }
                    @Tag(runtime_val())
                    class S {}
                    """), "E2057");

            // Non-constant default in annotation declaration -> E2057
            assertHasError(analyze("""
                    int runtime_val() { return 5; }
                    annotation Tag { int n = runtime_val(); }
                    """), "E2057");

            // Unknown annotation / non-annotation type used with '@' -> E2053
            assertHasError(analyze("@DoesNotExist class S {}"), "E2053");
            assertHasError(analyze("class NotAnno {} @NotAnno class S {}"), "E2053");

            // Annotation used as value/variable/field type -> E1009
            assertHasError(analyze("annotation MyA { int x; } void f() { MyA a = null; }"), "E1009");
            assertHasError(analyze("annotation MyA { int x; } void f() { var a = MyA(); }"), "E1009");

            // Invalid annotation field type or modifier -> E2055
            assertHasError(analyze("class C {} annotation Bad { C c; }"), "E2055");
            assertHasError(analyze("annotation Bad { static int x = 1; }"), "E2055");
        }

        @Test
        @DisplayName("@Override validates inheritance overrides, built-in overrides, and rejects invalid targets")
        void overrideIntrinsicValidation() throws Exception {
            SemanticModel ok = analyze("""
                    interface Named {
                        string getName();
                    }
                    class Base implements Named {
                        @Override
                        public string getName() { return "Base"; }
                        @Override
                        public string toString() { return "Base"; }
                        @Override
                        public long hashCode() { return 1; }
                        @Override
                        public boolean equals(Base other) { return this === other; }
                    }
                    class Sub extends Base {
                        @Override
                        public string getName() { return "Sub"; }
                    }
                    """);
            assertNoErrors(ok);

            // @Override on non-overriding method -> E2052
            assertHasError(analyze("""
                    class A {
                        @Override
                        public void ghost() {}
                    }
                    """), "E2052");

            // @Override on static method, free function, class, field, or with args -> E2052 / E2056
            assertHasError(analyze("class A { @Override static void f() {} }"), "E2052");
            assertHasError(analyze("@Override void free_fn() {}"), "E2052");
            assertHasError(analyze("@Override class A {}"), "E2052");
            assertHasError(analyze("class A { @Override int x; }"), "E2052");
            assertHasError(analyze("""
                    class A { public void f() {} }
                    class B extends A { @Override("x") public void f() {} }
                    """), "E2056");
        }

        @Test
        @DisplayName("Cross-module annotations preserve defaults and enforce module visibility")
        void crossModuleAnnotations() throws Exception {
            var ok = analyzeProject(modules(
                    "meta.annos", """
                            public annotation Route {
                                string path;
                                string method = "GET";
                            }
                            private annotation SecretAnno {
                                int id;
                            }
                            """,
                    "app.ctrl", """
                            import meta.annos as a;
                            @a.Route(path = "/users")
                            class UserController {}
                            """
            ));
            assertNoErrors(ok.get("meta.annos").model());
            assertNoErrors(ok.get("app.ctrl").model());

            var missingRequired = analyzeProject(modules(
                    "meta.annos", "public annotation Route { string path; string method = \"GET\"; }",
                    "app.ctrl", "import meta.annos; @Route(method = \"POST\") class C {}"
            ));
            assertHasError(missingRequired.get("app.ctrl").model(), "E2056");

            var privAnno = analyzeProject(modules(
                    "meta.annos", "private annotation SecretAnno { int id; }",
                    "app.ctrl", "import meta.annos as a; @a.SecretAnno(1) class C {}"
            ));
            assertHasError(privAnno.get("app.ctrl").model(), "E2103");
        }
    }

    // ==================== 3. Reference Semantics, Hierarchy & Contracts ====================

    @Nested
    @DisplayName("Semantics: Classes, Interfaces, Reference Model, Sealed & Overrides")
    class HierarchyAndContractTests {

        @Test
        @DisplayName("Implicit managed references: Dog vs Dog^, new Dog(), nullable ops, weak, sizeof, and arrays")
        void implicitReferenceModel() throws Exception {
            SemanticModel ok = analyze("""
                    interface Greeter {
                        string greet();
                    }
                    class Person implements Greeter {
                        public string name;
                        public Person(string name) { this.name = name; }
                        public Person self() { return this; }
                        @Override
                        public string greet() { return "Hi " + this.name; }
                    }
                    void f() {
                        Person p = new Person("Ana");
                        Person nul = null;
                        weak Person wp = p;
                        Person* rawPtr = &p;
                        var same = rawPtr.self();
                        Person checked = (nul ?? p)!!;
                        Person safeSelf = nul?.self();
                        Greeter g = p;
                        object o = p;
                        Person[] arr = Person[4];
                        Greeter[] garr = Greeter[2];
                        ulong ps = sizeof(Person);
                        ulong gs = sizeof(Greeter);
                        boolean eq1 = (p == checked);
                        boolean eq2 = (p === same);
                        boolean eq3 = (p == g);
                        boolean eq4 = (p == null);
                        p.name = "Bia";
                        string* namePtr = &p.name;
                    }
                    """);
            assertNoErrors(ok);
            assertEquals(8L, ok.layout().sizeOf(ok.moduleScope().resolveLocalType("Person").orElseThrow().type()).orElseThrow());
            assertEquals(16L, ok.layout().sizeOf(ok.moduleScope().resolveLocalType("Greeter").orElseThrow().type()).orElseThrow());

            // Redundant '^' on class/interface/object -> E1005
            assertHasError(analyze("class Dog {} void f() { Dog^ d = null; }"), "E1005");
            assertHasError(analyze("interface I {} void f() { I^ i = null; }"), "E1005");
            assertHasError(analyze("void f() { object^ o = null; }"), "E1005");

            // Stack allocation of class/interface without 'new' -> E3058
            assertHasError(analyze("class Dog {} void f() { Dog d = Dog(); }"), "E3058");
            assertHasError(analyze("interface I {} void f() { I i = I(); }"), "E3058");

            // Instantiating abstract class or interface with 'new' -> E3058
            assertHasError(analyze("abstract class A {} void f() { A a = new A(); }"), "E3058");
            assertHasError(analyze("interface I {} void f() { I i = new I(); }"), "E3058");
        }

        @Test
        @DisplayName("Inheritance cycles, invalid extends/implements, and sealed/permits rules")
        void hierarchyAndSealedRules() throws Exception {
            // Cyclic class & interface inheritance -> E2040
            assertHasError(analyze("class A extends B {} class B extends A {}"), "E2040");
            assertHasError(analyze("class Self extends Self {}"), "E2040");
            assertHasError(analyze("interface I1 extends I2 {} interface I2 extends I1 {}"), "E2040");

            // Extending interface or implementing class -> E2041
            assertHasError(analyze("interface I {} class A extends I {}"), "E2041");
            assertHasError(analyze("class B {} class A implements B {}"), "E2041");
            assertHasError(analyze("struct S {} class A extends S {}"), "E2041");
            assertHasError(analyze("interface I {} class A implements I, I {}"), "E2041");

            // Valid sealed hierarchy
            assertNoErrors(analyze("""
                    sealed interface Shape permits Circle, Rect {
                        int area();
                    }
                    class Circle implements Shape {
                        int r;
                        Circle(int r) { this.r = r; }
                        public int area() { return r * r * 3; }
                    }
                    struct Rect implements Shape {
                        int w;
                        int h;
                        public int area() { return w * h; }
                    }
                    """));

            // Sealed errors -> E2042
            assertHasError(analyze("sealed nonsealed class A {}"), "E2042");
            assertHasError(analyze("class A permits B {} class B extends A {}"), "E2042");
            assertHasError(analyze("""
                    sealed class Base permits Good {}
                    class Good extends Base {}
                    class Intruder extends Base {}
                    """), "E2042");
            assertHasError(analyze("""
                    sealed class Base permits Orphan {}
                    class Orphan {}
                    """), "E2042");
        }

        @Test
        @DisplayName("Interface restrictions, abstract methods, override covariance, visibility, and static conflicts")
        void abstractAndOverrideContracts() throws Exception {
            // Valid covariant return, default interface method, and struct/union implementing interface
            assertNoErrors(analyze("""
                    interface Animal {
                        Animal cloneSelf();
                        int legs() { return 4; }
                    }
                    class Dog implements Animal {
                        @Override
                        public Dog cloneSelf() { return new Dog(); }
                    }
                    struct Point implements Animal {
                        int x;
                        @Override
                        public Dog cloneSelf() { return new Dog(); }
                    }
                    void use(Point p, Point^ hp) {
                        Animal a1 = p;
                        Animal a2 = hp;
                        int n = a1.legs() + a2.legs();
                    }
                    """));

            // Interface constructors & fields -> E2043 / E2044
            assertHasError(analyze("interface I { I() {} }"), "E2043");
            assertHasError(analyze("interface I { int x; }"), "E2044");
            assertHasError(analyze("interface I { static int x = 1; }"), "E2044");

            // Abstract method errors -> E2045 / E2046 / E2047 / E2048
            assertHasError(analyze("abstract class A { abstract void f() {} }"), "E2045");
            assertHasError(analyze("class A { abstract void f(); }"), "E2046");
            assertHasError(analyze("abstract class A { abstract static void f(); }"), "E2047");
            assertHasError(analyze("abstract class A { private abstract void f(); }"), "E2047");
            assertHasError(analyze("""
                    abstract class Base { public abstract int work(); }
                    class Concrete extends Base {}
                    """), "E2048");
            assertHasError(analyze("""
                    interface I { int work(); }
                    struct S implements I { int x; }
                    """), "E2048");

            // Incompatible return type -> E2049
            assertHasError(analyze("""
                    class Base { public int val() { return 1; } }
                    class Sub extends Base { public long val() { return 1; } }
                    """), "E2049");

            // Visibility reduction -> E2050
            assertHasError(analyze("""
                    class Base { public void run() {} }
                    class Sub extends Base { protected void run() {} }
                    """), "E2050");

            // Static vs instance conflict -> E2051
            assertHasError(analyze("""
                    class Base { public static void f() {} }
                    class Sub extends Base { public void f() {} }
                    """), "E2051");
            assertHasError(analyze("""
                    class Base { public void f() {} }
                    class Sub extends Base { public static void f() {} }
                    """), "E2051");
        }

        @Test
        @DisplayName("super(...) constructor chaining, super.field, super.method(), and error cases")
        void superCallsAndMemberAccess() throws Exception {
            SemanticModel ok = analyze("""
                    abstract class Animal {
                        protected string name;
                        protected Animal(string name) {
                            this.name = name;
                        }
                        public string describe() {
                            return "Animal:" + this.name;
                        }
                        public abstract string sound();
                    }
                    class Dog extends Animal {
                        int age;
                        public Dog(string name, int age) {
                            super(name);
                            this.age = age;
                        }
                        @Override
                        public string describe() {
                            return super.describe() + ":" + super.name;
                        }
                        @Override
                        public string sound() {
                            return "woof";
                        }
                    }
                    """);
            assertNoErrors(ok);

            // Missing explicit super(...) when superclass has no 0-arg constructor -> E3082
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base { Sub() {} }
                    """), "E3082");
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base {}
                    """), "E3082");

            // Flexible constructor prologue (JEP 492/513): validation, locals, and own uninitialized field init before super(...)
            assertNoErrors(analyze("""
                    class Base {
                        protected int x;
                        Base(int x) { this.x = x; }
                    }
                    class Sub extends Base {
                        int y;
                        Sub(int v) {
                            if (v < 0) throw new IllegalArgumentException("neg");
                            int doubled = v * 2;
                            this.y = doubled;
                            super(doubled + 1);
                        }
                    }
                    """));

            // Reading 'this' / instance field, writing field with default init, writing superclass field,
            // returning, or nesting super(...) inside 'if' during prologue -> E3082
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base {
                        int y;
                        Sub() {
                            int z = y;
                            super(z);
                        }
                    }
                    """), "E3082");
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base {
                        int y = 5;
                        Sub() {
                            y = 1;
                            super(2);
                        }
                    }
                    """), "E3082");
            assertHasError(analyze("""
                    class Base { protected int bx; Base(int x) { bx = x; } }
                    class Sub extends Base {
                        Sub() {
                            bx = 1;
                            super(2);
                        }
                    }
                    """), "E3082");
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base {
                        Sub(boolean flag) {
                            if (flag) {
                                super(1);
                            }
                        }
                    }
                    """), "E3082");
            assertHasError(analyze("""
                    class Base { Base(int x) {} }
                    class Sub extends Base {
                        Sub() {
                            return;
                            super(1);
                        }
                    }
                    """), "E3082");

            // super(...) inside a regular method -> E3082
            assertHasError(analyze("""
                    class Base {}
                    class Sub extends Base { void f() { super(); } }
                    """), "E3082");

            // super.abstractMethod() -> E3088
            assertHasError(analyze("""
                    abstract class Base { public abstract void act(); }
                    class Sub extends Base {
                        public void act() { super.act(); }
                    }
                    """), "E3088");

            // Standalone super, super in root class, super in struct -> E3082
            assertHasError(analyze("class Base {} class Sub extends Base { void f() { var x = super; } }"), "E3082");
            assertHasError(analyze("class Root { void f() { super.toString(); } }"), "E3082");
            assertHasError(analyze("struct S { void f() { super.toString(); } }"), "E3082");
        }

        @Test
        @DisplayName("Polymorphic ternary LCA, casts, and unrelated class rejection")
        void polymorphismTernaryAndCasts() throws Exception {
            SemanticModel ok = analyze("""
                    class Animal { public int legs() { return 4; } }
                    class Dog extends Animal { public void bark() {} }
                    class Cat extends Animal { public void meow() {} }

                    void test(boolean flag, Dog d, Cat c) {
                        Animal chosen = flag ? d : c;
                        Animal a = d;
                        Dog back = (Dog) a;
                        object o = chosen;
                        Cat c2 = (Cat) o;
                        int n = chosen.legs() + back.legs();
                    }
                    """);
            assertNoErrors(ok);

            // Unrelated sibling classes cannot be cast or compared with == / ===
            assertHasError(analyze("""
                    class Dog {}
                    class Cat {}
                    void f(Dog d) { Cat c = (Cat) d; }
                    """), "E3061");
            assertHasError(analyze("""
                    class Dog {}
                    class Cat {}
                    boolean f(Dog d, Cat c) { return d == c; }
                    """), "E3015");
            assertHasError(analyze("""
                    class Dog {}
                    class Cat {}
                    boolean f(Dog d, Cat c) { return d === c; }
                    """), "E3019");
        }
    }

    // ==================== 4. Multi-Module OO Visibility (protected / family / internal / private) ====================

    @Nested
    @DisplayName("Multi-Module OO Visibility Matrix")
    class CrossModuleVisibilityTests {

        private static final String BASE_CLASS = """
                public class Base {
                    private int privF = 1;
                    internal int intF = 2;
                    protected int protF = 3;
                    family int famF = 4;
                    public int pubF = 5;

                    protected Base(int x) { privF = x; }
                    public Base() {}

                    protected int protMethod() { return protF; }
                    family int famMethod() { return famF; }
                    internal int intMethod() { return intF; }
                }
                """;

        @Test
        @DisplayName("Subclasses in another directory can access protected & family, but not internal or private")
        void subclassInForeignDirectory() throws Exception {
            var ok = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "other.sub", """
                            import core.base;
                            public class Sub extends Base {
                                public Sub() { super(10); }
                                public int ok(Sub otherSub) {
                                    return protF + famF + pubF
                                            + otherSub.protF + otherSub.famF
                                            + super.protMethod() + famMethod();
                                }
                            }
                            """
            ));
            assertNoErrors(ok.get("other.sub").model());

            // Subclass in foreign directory CANNOT access 'internal' -> E3084
            var badInternal = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "other.sub", """
                            import core.base;
                            public class Sub extends Base {
                                public int bad() { return intF; }
                            }
                            """
            ));
            assertHasError(badInternal.get("other.sub").model(), "E3084");

            // Subclass CANNOT access 'protected' on an unrelated Base instance (receiver check) -> E3084
            var badProtReceiver = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "other.sub", """
                            import core.base;
                            public class Sub extends Base {
                                public int bad(Base rawBase) { return rawBase.protF; }
                            }
                            """
            ));
            assertHasError(badProtReceiver.get("other.sub").model(), "E3084");

            // Non-subclass in foreign directory CANNOT access protected or family -> E3084
            var outsiderProt = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "other.outsider", """
                            import core.base;
                            int bad(Base b) { return b.protF; }
                            """
            ));
            assertHasError(outsiderProt.get("other.outsider").model(), "E3084");

            var outsiderFam = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "other.outsider", """
                            import core.base;
                            int bad(Base b) { return b.famMethod(); }
                            """
            ));
            assertHasError(outsiderFam.get("other.outsider").model(), "E3084");
        }

        @Test
        @DisplayName("Non-subclass in child subdirectory can access internal & family (top-down), but NOT protected")
        void nonSubclassInChildSubdirectory() throws Exception {
            var ok = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "core.child.helper", """
                            import core.base;
                            int ok(Base b) {
                                return b.intF + b.famF + b.pubF + b.intMethod() + b.famMethod();
                            }
                            """
            ));
            assertNoErrors(ok.get("core.child.helper").model());

            // Protected is strictly declaring type + subclasses (not subdirectory non-subclasses) -> E3084
            var badProt = analyzeProject(modules(
                    "core.base", BASE_CLASS,
                    "core.child.helper", """
                            import core.base;
                            int bad(Base b) { return b.protF; }
                            """
            ));
            assertHasError(badProt.get("core.child.helper").model(), "E3084");

            // Parent directory cannot access child's internal/family (bottom-up forbidden) -> E3084
            var badBottomUp = analyzeProject(modules(
                    "core.sub.base", BASE_CLASS,
                    "core.parent", """
                            import core.sub.base;
                            int bad(Base b) { return b.famF; }
                            """
            ));
            assertHasError(badBottomUp.get("core.parent").model(), "E3084");
        }

        @Test
        @DisplayName("Sealed type from another module rejects external subclass unless listed in permits")
        void sealedAcrossModules() throws Exception {
            var forbidden = analyzeProject(modules(
                    "core.api", "public sealed class Locked {}",
                    "other.ext", "import core.api; class Hack extends Locked {}"
            ));
            assertHasError(forbidden.get("other.ext").model(), "E2042");
        }
    }
}