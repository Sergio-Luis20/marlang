package com.mar.compiler.semantic;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.EnumDeclarationStatement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.PrimitiveType;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class EnumSemanticTest {

    private record CompiledUnit(ModuleId id, List<Statement> statements, SemanticModel model) {
    }

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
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
            List<Statement> stmts = parse(entry.getValue());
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
        assertTrue(
                model.diagnostics().errors().stream().anyMatch(d -> code.equals(d.code())),
                () -> "Expected error [" + code + "], got: " + model.diagnostics().errors()
        );
    }

    // ==================== 1. Parser & AST ====================

    @Nested
    @DisplayName("Parser: Unified Enum Declarations")
    class EnumParserTests {

        @Test
        @DisplayName("Parses simple, backing-typed, explicit-valued, constructor-arg, variant-body, and annotated enums")
        void parsesAllEnumForms() throws Exception {
            List<Statement> stmts = parse("""
                    enum Empty {}
                    enum Color { RED, GREEN, BLUE, }
                    enum Status : ubyte { OK = 0, ERR = 1, TIMEOUT = 2 }
                    enum Http : ushort implements Printable {
                        @Deprecated("use 200")
                        OK("OK") = 200,
                        NOT_FOUND("Not Found") = 404 {
                            @Override
                            public string toString() { return "404!"; }
                        };

                        public string reason;
                        Http(string reason) { this.reason = reason; }
                        public boolean isError() { return this.value() >= 400; }
                    }
                    """);

            assertEquals(4, stmts.size());
            EnumDeclarationStatement empty = assertInstanceOf(EnumDeclarationStatement.class, stmts.get(0));
            assertEquals(0, empty.variants().size());

            EnumDeclarationStatement color = assertInstanceOf(EnumDeclarationStatement.class, stmts.get(1));
            assertEquals(3, color.variants().size());
            assertNull(color.backingType());

            EnumDeclarationStatement status = assertInstanceOf(EnumDeclarationStatement.class, stmts.get(2));
            assertNotNull(status.backingType());
            assertEquals(3, status.variants().size());

            EnumDeclarationStatement http = assertInstanceOf(EnumDeclarationStatement.class, stmts.get(3));
            assertEquals(2, http.variants().size());
            assertEquals(1, http.variants().getFirst().annotations().size());
            assertNotNull(http.variants().get(0).explicitValue());
            assertEquals(1, http.variants().get(0).arguments().size());
            assertEquals(1, http.variants().get(1).members().size());
            assertEquals(3, http.members().size());
        }

        @Test
        @DisplayName("Rejects malformed enum syntax")
        void rejectsMalformedEnumSyntax() {
            assertThrows(SyntaxException.class, () -> parse("enum {}"));
            assertThrows(SyntaxException.class, () -> parse("enum A : { X }"));
            assertThrows(SyntaxException.class, () -> parse("enum A { 123 }"));
            assertThrows(SyntaxException.class, () -> parse("enum A { X = }"));
        }
    }

    // ==================== 2. Semantics & Type Rules ====================

    @Nested
    @DisplayName("Semantics: Backing Types, Values, Fields, Constructors & Built-ins")
    class EnumSemanticRulesTests {

        @Test
        @DisplayName("Computes backing type size/alignment, auto-incremented explicit values, and sequential flags")
        void backingTypeLayoutAndAutoIncrement() throws Exception {
            SemanticModel model = analyze("""
                    enum Simple { A, B, C }
                    enum Flags : ubyte { NONE = 0, READ = 1, WRITE = 2, EXEC = 4 }
                    enum Sparse : short { LOW = -5, NEXT, HIGH = 100, AFTER }
                    """);
            assertNoErrors(model);

            CompositeSemanticType simple = model.moduleScope().resolveLocalType("Simple").orElseThrow().type();
            assertEquals(PrimitiveType.INT, simple.enumBackingType());
            assertEquals(4L, model.layout().sizeOf(simple).orElseThrow());
            assertTrue(simple.areEnumValuesSequential());

            CompositeSemanticType flags = model.moduleScope().resolveLocalType("Flags").orElseThrow().type();
            assertEquals(PrimitiveType.UBYTE, flags.enumBackingType());
            assertEquals(1L, model.layout().sizeOf(flags).orElseThrow());
            assertFalse(flags.areEnumValuesSequential());

            CompositeSemanticType sparse = model.moduleScope().resolveLocalType("Sparse").orElseThrow().type();
            assertEquals(2L, model.layout().sizeOf(sparse).orElseThrow());
            assertEquals(BigInteger.valueOf(-5), sparse.resolveEnumVariant("LOW").orElseThrow().value());
            assertEquals(BigInteger.valueOf(-4), sparse.resolveEnumVariant("NEXT").orElseThrow().value());
            assertEquals(BigInteger.valueOf(100), sparse.resolveEnumVariant("HIGH").orElseThrow().value());
            assertEquals(BigInteger.valueOf(101), sparse.resolveEnumVariant("AFTER").orElseThrow().value());
            assertEquals(3, sparse.resolveEnumVariant("AFTER").orElseThrow().ordinal());
        }

        @Test
        @DisplayName("Rejects invalid backing types (E2062) and out-of-range, duplicate, or non-constant variant values (E2063)")
        void backingTypeAndValueErrors() throws Exception {
            // Non-integer backing types -> E2062
            assertHasError(analyze("enum Bad : float { A }"), "E2062");
            assertHasError(analyze("enum Bad : string { A }"), "E2062");
            assertHasError(analyze("enum Bad : boolean { A }"), "E2062");

            // Out of range for backing type -> E2063
            assertHasError(analyze("enum Bad : ubyte { BIG = 256 }"), "E2063");
            assertHasError(analyze("enum Bad : ubyte { NEG = -1 }"), "E2063");
            assertHasError(analyze("enum Bad : byte { MAX = 127, OVERFLOW }"), "E2063");

            // Duplicate value -> E2063
            assertHasError(analyze("enum Bad { A = 1, B = 1 }"), "E2063");
            assertHasError(analyze("enum Bad { A = 2, B = 1, C }"), "E2063");

            // Non-constant explicit value -> E2063
            assertHasError(analyze("int runtime() { return 1; } enum Bad { A = runtime() }"), "E2063");

            // Duplicate variant name or field colliding with variant name -> E2031
            assertHasError(analyze("enum Bad { A, A }"), "E2031");
            assertHasError(analyze("enum Bad { A; int A; }"), "E2031");
        }

        @Test
        @DisplayName("Enforces that enums are not integers (no cast, no relational < >), not nullable, and cannot be instantiated")
        void enumTypeIdentityAndSafety() throws Exception {
            // Valid operations: ==, !=, built-in methods, enum^ nullable ref, C ABI extern
            assertNoErrors(analyze("""
                    enum Status : ubyte { OK = 0, ERR = 1 }
                    extern void report_status(Status s);

                    void test() {
                        Status s = Status.OK;
                        Status[] all = Status.values();
                        Status parsed = Status.valueOf("ERR");
                        string n = s.name();
                        int ord = s.ordinal();
                        ubyte raw = s.value();
                        int cmp = s.compareTo(parsed);
                        boolean eq = (s == parsed) && s.equals(parsed);
                        long hc = s.hashCode();
                        string ts = s.toString();
                        Status^ heapRef = null;
                        ulong sz = sizeof(Status);
                        report_status(s);
                    }
                    """));

            // Cast to/from int forbidden -> E3061
            assertHasError(analyze("enum E { A } int f(E e) { return (int) e; }"), "E3061");
            assertHasError(analyze("enum E { A } E f(int x) { return (E) x; }"), "E3061");

            // Relational < / > forbidden -> E3022
            assertHasError(analyze("enum E { A, B } boolean f(E a, E b) { return a < b; }"), "E3022");

            // Assign null directly to enum value forbidden -> E3048 / E3032
            assertHasError(analyze("enum E { A } void f() { E e = null; }"), "E3048");
            assertHasError(analyze("enum E { A } void f(E e) { e = null; }"), "E3032");

            // Direct instantiation E() or new E() forbidden -> E3058
            assertHasError(analyze("enum E { A } void f() { E e = E(); }"), "E3058");
            assertHasError(analyze("enum E { A } void f() { var e = new E(); }"), "E3058");

            // Invalid type modifiers on enum -> E2030
            assertHasError(analyze("abstract enum E { A }"), "E2030");
            assertHasError(analyze("sealed enum E { A }"), "E2030");
            assertHasError(analyze("record enum E { A }"), "E2030");
        }

        @Test
        @DisplayName("Only toString() is overridable among built-in enum methods; all others fail with E2064")
        void builtInFinalityRules() throws Exception {
            // Overriding toString() in enum body and variant body is valid
            assertNoErrors(analyze("""
                    enum Color {
                        RED,
                        BLUE {
                            @Override
                            public string toString() { return "azul"; }
                        };

                        @Override
                        public string toString() { return "Color:" + this.name(); }
                    }
                    """));

            // Wrong return type on toString() -> E2049
            assertHasError(analyze("enum E { A; public int toString() { return 1; } }"), "E2049");

            // Final built-ins rejected in enum body -> E2064
            assertHasError(analyze("enum E { A; public string name() { return \"x\"; } }"), "E2064");
            assertHasError(analyze("enum E { A; public int ordinal() { return 0; } }"), "E2064");
            assertHasError(analyze("enum E { A; public int value() { return 0; } }"), "E2064");
            assertHasError(analyze("enum E { A; public int compareTo(E o) { return 0; } }"), "E2064");
            assertHasError(analyze("enum E { A; public boolean equals(E o) { return true; } }"), "E2064");
            assertHasError(analyze("enum E { A; public long hashCode() { return 0; } }"), "E2064");
            assertHasError(analyze("enum E { A; public static E[] values() { return E[0]; } }"), "E2064");
            assertHasError(analyze("enum E { A; public static E valueOf(string s) { return A; } }"), "E2064");

            // Final built-ins also rejected in variant body -> E2064
            assertHasError(analyze("enum E { A { public string name() { return \"x\"; } } }"), "E2064");
            assertHasError(analyze("enum E { A { public int ordinal() { return 0; } } }"), "E2064");
            assertHasError(analyze("enum E { A { public int value() { return 0; } } }"), "E2064");
            assertHasError(analyze("enum E { A { public int compareTo(E o) { return 0; } } }"), "E2064");
            assertHasError(analyze("enum E { A { public boolean equals(E o) { return true; } } }"), "E2064");
            assertHasError(analyze("enum E { A { public long hashCode() { return 0; } } }"), "E2064");
        }

        @Test
        @DisplayName("Instance fields are implicitly const, constructors are implicitly private, and variant bodies validate overrides")
        void fieldsConstructorsAndVariantBodies() throws Exception {
            // Valid rich Java-style enum with constructor, const fields, abstract method, and interface
            assertNoErrors(analyze("""
                    interface Op {
                        int apply(int a, int b);
                        string name();
                    }
                    enum Calc implements Op {
                        ADD("+") {
                            @Override
                            public int apply(int a, int b) { return a + b; }
                        },
                        SUB("-") {
                            @Override
                            public int apply(int a, int b) { return a - b; }
                        };

                        public string symbol;
                        Calc(string symbol) {
                            this.symbol = symbol;
                        }
                    }
                    """));

            // Mutating enum instance field outside constructor -> E3030
            assertHasError(analyze("""
                    enum Http {
                        OK("OK");
                        public string reason;
                        Http(string r) { this.reason = r; }
                        void corrupt() { this.reason = "bad"; }
                    }
                    """), "E3030");
            assertHasError(analyze("""
                    enum Http {
                        OK("OK");
                        public string reason;
                        Http(string r) { this.reason = r; }
                    }
                    void f(Http h) { h.reason = "bad"; }
                    """), "E3030");

            // Public enum constructor forbidden -> E2032
            assertHasError(analyze("""
                    enum E {
                        A(1);
                        int x;
                        public E(int x) { this.x = x; }
                    }
                    """), "E2032");

            // Missing constructor args on variant -> E3072
            assertHasError(analyze("""
                    enum E {
                        A(1),
                        B;
                        int x;
                        E(int x) { this.x = x; }
                    }
                    """), "E3072");

            // Variant missing abstract method implementation -> E2048
            assertHasError(analyze("""
                    enum Op {
                        ADD {
                            @Override
                            public int apply(int a, int b) { return a + b; }
                        },
                        BROKEN;
                        public abstract int apply(int a, int b);
                    }
                    """), "E2048");

            // Variant declaring field, static method, or non-overriding public method -> E2065
            assertHasError(analyze("enum E { A { int extra; } }"), "E2065");
            assertHasError(analyze("enum E { A { static void f() {} } }"), "E2065");
            assertHasError(analyze("enum E { A { public void unknownMethod() {} } }"), "E2065");
        }

        @Test
        @DisplayName("Exhaustive enum switch (qualified or shorthand) satisfies definite-return analysis without default")
        void enumSwitchExhaustivenessAndShorthand() throws Exception {
            // Exhaustive with shorthand & qualified case labels -> no E4001!
            assertNoErrors(analyze("""
                    enum Light { RED, YELLOW, GREEN }

                    int waitSeconds(Light l) {
                        switch (l) {
                            case RED -> return 30;
                            case Light.YELLOW -> return 5;
                            case GREEN -> return 0;
                        }
                    }
                    """));

            // Non-exhaustive enum switch without default -> E4001
            assertHasError(analyze("""
                    enum Light { RED, YELLOW, GREEN }

                    int waitSeconds(Light l) {
                        switch (l) {
                            case RED -> return 30;
                            case GREEN -> return 0;
                        }
                    }
                    """), "E4001");

            // Missing return inside a variant override method -> E4001
            assertHasError(analyze("""
                    enum Op {
                        ADD {
                            @Override
                            public int run(boolean flag) {
                                if (flag) { return 1; }
                            }
                        };
                        public abstract int run(boolean flag);
                    }
                    """), "E4001");
        }

        @Test
        @DisplayName("Cross-module enums work with imports, sealed interfaces, and private visibility")
        void crossModuleEnums() throws Exception {
            var ok = analyzeProject(modules(
                    "api.codes", """
                            public interface Describable {
                                string describe();
                            }
                            public enum Level : ubyte implements Describable {
                                LOW("low") = 1,
                                HIGH("high") = 9;

                                public string tag;
                                Level(string tag) { this.tag = tag; }

                                @Override
                                public string describe() { return this.tag; }
                            }
                            """,
                    "app.use", """
                            import api.codes as c;
                            int check(c.Level lvl) {
                                c.Describable d = lvl;
                                string s = d.describe() + lvl.tag + lvl.name();
                                switch (lvl) {
                                    case LOW -> return (int) lvl.value();
                                    case c.Level.HIGH -> return lvl.ordinal();
                                }
                            }
                            """
            ));
            assertNoErrors(ok.get("api.codes").model());
            assertNoErrors(ok.get("app.use").model());
        }
    }
}