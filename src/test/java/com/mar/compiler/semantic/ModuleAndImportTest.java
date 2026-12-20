package com.mar.compiler.semantic;

import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.MarType;
import com.mar.compiler.ast.concrete.statement.ImportDeclarationStatement;
import com.mar.compiler.ast.concrete.statement.VariableDeclarationStatement;
import com.mar.compiler.ast.concrete.type.*;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.codegen.llvm.NameMangler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.ImportBinder;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.VariableSymbol;
import com.mar.compiler.semantic.type.CompositeSemanticType;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ModuleAndImportTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    // ==================== Test Harness ====================

    private record CompiledUnit(ModuleId id, List<Statement> statements, SemanticModel model) {
    }

    private List<Statement> parseProgram(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);
            return parser.parseStatements(t -> !t.isAtEnd());
        }
    }

    private MarType parseType(String typeSource) throws Exception {
        try (Lexer lexer = new Lexer(typeSource)) {
            List<Token> tokens = lexer.getTokens();
            Parser parser = new Parser(tokens);
            return parser.parseType();
        }
    }

    private SemanticModel analyzeSingle(String source) throws Exception {
        List<Statement> stmts = parseProgram(source);
        return new SemanticChecker().analyze(stmts);
    }

    /**
     * Compiles modules in dependency order (dependencies first, consumer last).
     * Map keys are dot-separated module names (e.g., "math.vec", "app.main").
     */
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
                for (Map.Entry<List<String>, SemanticModel> entry : bySegments.entrySet()) {
                    List<String> segs = entry.getKey();
                    if (segs.size() == directorySegments.size() + 1
                            && segs.subList(0, directorySegments.size()).equals(directorySegments)) {
                        result.add(entry.getValue());
                    }
                }
                return result;
            }
        };

        for (Map.Entry<String, String> entry : moduleSources.entrySet()) {
            List<String> segments = Arrays.asList(entry.getKey().split("\\."));
            ModuleId id = new ModuleId(segments, null);
            List<Statement> stmts = parseProgram(entry.getValue());
            SemanticModel model = new SemanticModel(TargetLayout.DEFAULT_64BIT, id);

            new ImportBinder(model, resolver).bind(stmts);
            new DeclarationCollector(model).collect(stmts);
            new SemanticAnalyzer(model).analyze(stmts);
            new FlowValidator(model).validate(stmts);

            CompiledUnit unit = new CompiledUnit(id, stmts, model);
            units.put(entry.getKey(), unit);
            bySegments.put(segments, model);
        }

        return units;
    }

    private ClangDriver.ProcessResult compileAndRunProject(
            LinkedHashMap<String, String> moduleSources,
            String entryModuleName,
            Path tempDir,
            String exeName,
            LlvmNativeBackend.OptLevel optLevel,
            String... args
    ) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        Map<String, CompiledUnit> units = analyzeProject(moduleSources);
        for (CompiledUnit unit : units.values()) {
            assertNoErrors(unit.model(), "Module '" + unit.id().qualifiedName() + "'");
        }

        List<String> depInitFns = new ArrayList<>();
        Map<String, String> irByModule = new LinkedHashMap<>();

        for (Map.Entry<String, CompiledUnit> entry : units.entrySet()) {
            if (entry.getKey().equals(entryModuleName)) {
                continue;
            }
            CompiledUnit dep = entry.getValue();
            String ir = new LlvmCodeGenerator(dep.model()).generate(dep.statements());
            irByModule.put(entry.getKey(), ir);
            dep.model().getModuleInitFunctionName().ifPresent(depInitFns::add);
        }

        CompiledUnit entryUnit = units.get(entryModuleName);
        assertNotNull(entryUnit, "Entry module not found: " + entryModuleName);
        entryUnit.model().setDependencyInitFunctions(depInitFns);
        String entryIr = new LlvmCodeGenerator(entryUnit.model()).generate(entryUnit.statements());
        irByModule.put(entryModuleName, entryIr);

        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        List<Path> objFiles = new ArrayList<>();
        for (Map.Entry<String, String> irEntry : irByModule.entrySet()) {
            Path objFile = tempDir.resolve(irEntry.getKey().replace('.', '_') + objExt);
            nativeBackend.emitObjectFile(irEntry.getValue(), objFile, optLevel);
            objFiles.add(objFile);
        }

        Path exeFile = tempDir.resolve(exeName);
        ClangDriver.ProcessResult link = clang.linkObjectFiles(objFiles, exeFile);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + irByModule);
        return clang.runExecutable(exeFile, args);
    }

    private static LinkedHashMap<String, String> modules(String... kvPairs) {
        assertEquals(0, kvPairs.length % 2, "Expected key/value pairs");
        LinkedHashMap<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < kvPairs.length; i += 2) {
            map.put(kvPairs[i], kvPairs[i + 1]);
        }
        return map;
    }

    private static void assertNoErrors(SemanticModel model) {
        assertNoErrors(model, "");
    }

    private static void assertNoErrors(SemanticModel model, String label) {
        assertFalse(model.hasErrors(), () -> (label.isEmpty() ? "" : label + ": ")
                + "Expected no semantic errors, got: " + model.diagnostics().errors());
    }

    private static void assertHasError(SemanticModel model, String code) {
        boolean found = model.diagnostics().errors().stream()
                .anyMatch(d -> code.equals(d.code()));
        assertTrue(found, () -> "Expected error [" + code + "], got: " + model.diagnostics().errors());
    }

    private static String normalizeNewlines(String text) {
        return text.replace("\r\n", "\n");
    }

    // ==================== 1. ModuleId Tests ====================

    @Nested
    @DisplayName("ModuleId & Top-Down Directory Visibility")
    class ModuleIdTests {

        @Test
        @DisplayName("ANONYMOUS module metadata and empty prefix")
        void anonymousModule() {
            assertTrue(ModuleId.ANONYMOUS.isAnonymous());
            assertEquals("", ModuleId.ANONYMOUS.qualifiedName());
            assertEquals("", ModuleId.ANONYMOUS.moduleSimpleName());
            assertEquals(List.of(), ModuleId.ANONYMOUS.directorySegments());
            assertEquals("", ModuleId.ANONYMOUS.manglePrefix());
        }

        @Test
        @DisplayName("fromRelativePath strips .mar extension and builds segments")
        void fromRelativePath(@TempDir Path root) {
            ModuleId rootFile = ModuleId.fromRelativePath(root, root.resolve("main.mar"));
            assertFalse(rootFile.isAnonymous());
            assertEquals("main", rootFile.qualifiedName());
            assertEquals("main", rootFile.moduleSimpleName());
            assertEquals(List.of(), rootFile.directorySegments());
            assertEquals("M1_4_main_", rootFile.manglePrefix());

            ModuleId nested = ModuleId.fromRelativePath(root, root.resolve("math/geom/vec.mar"));
            assertEquals("math.geom.vec", nested.qualifiedName());
            assertEquals("vec", nested.moduleSimpleName());
            assertEquals(List.of("math", "geom"), nested.directorySegments());
            assertEquals("M3_4_math_4_geom_3_vec_", nested.manglePrefix());
        }

        @Test
        @DisplayName("isInternalVisibleTo enforces strictly one-way top-down directory rules")
        void internalVisibilityMatrix() {
            ModuleId rootMod = new ModuleId(List.of("root"), null);
            ModuleId pkgA = new ModuleId(List.of("pkg", "a"), null);
            ModuleId pkgB = new ModuleId(List.of("pkg", "b"), null);
            ModuleId pkgSub = new ModuleId(List.of("pkg", "sub", "c"), null);
            ModuleId pkgDeep = new ModuleId(List.of("pkg", "sub", "deep", "d"), null);
            ModuleId siblingDir = new ModuleId(List.of("other", "x"), null);
            ModuleId prefixTrap = new ModuleId(List.of("pkg2", "x"), null);

            // Same module and same directory
            assertTrue(pkgA.isInternalVisibleTo(pkgA));
            assertTrue(pkgA.isInternalVisibleTo(pkgB));

            // Top-down: ancestor -> direct child and deep child
            assertTrue(rootMod.isInternalVisibleTo(pkgA));
            assertTrue(rootMod.isInternalVisibleTo(pkgDeep));
            assertTrue(pkgA.isInternalVisibleTo(pkgSub));
            assertTrue(pkgA.isInternalVisibleTo(pkgDeep));
            assertTrue(pkgSub.isInternalVisibleTo(pkgDeep));

            // Bottom-up forbidden: child -> parent/root
            assertFalse(pkgA.isInternalVisibleTo(rootMod));
            assertFalse(pkgSub.isInternalVisibleTo(pkgA));
            assertFalse(pkgDeep.isInternalVisibleTo(pkgSub));
            assertFalse(pkgDeep.isInternalVisibleTo(rootMod));

            // Disjoint directories and prefix-sharing directory names
            assertFalse(pkgA.isInternalVisibleTo(siblingDir));
            assertFalse(siblingDir.isInternalVisibleTo(pkgA));
            assertFalse(pkgA.isInternalVisibleTo(prefixTrap));
            assertFalse(prefixTrap.isInternalVisibleTo(pkgA));
        }

        @Test
        @DisplayName("manglePrefix escapes non-ASCII characters safely")
        void manglePrefixSanitization() {
            ModuleId unicode = new ModuleId(List.of("módulo", "cálculo"), null);
            String prefix = unicode.manglePrefix();
            assertTrue(prefix.matches("[a-zA-Z0-9_]+"));
            assertTrue(prefix.endsWith("_"));
        }
    }

    // ==================== 2. Parser Tests (import, as, qualified types) ====================

    @Nested
    @DisplayName("Parser: import declarations, KW_AS, and qualified types")
    class ImportAndQualifiedTypeParserTests {

        @Test
        @DisplayName("Parses all valid forms of import declarations")
        void parsesAllImportForms() throws Exception {
            List<Statement> stmts = parseProgram("""
                    import util;
                    import math.vec;
                    import math.vec as v;
                    import math.geom.*;
                    import math.ops.sqrt as root;
                    int main() { return 0; }
                    """);

            assertEquals(6, stmts.size());

            ImportDeclarationStatement i0 = assertInstanceOf(ImportDeclarationStatement.class, stmts.getFirst());
            assertEquals("util", i0.qualifiedPath());
            assertEquals("util", i0.qualifierName());
            assertFalse(i0.wildcard());
            assertNull(i0.alias());

            ImportDeclarationStatement i1 = assertInstanceOf(ImportDeclarationStatement.class, stmts.get(1));
            assertEquals("math.vec", i1.qualifiedPath());
            assertEquals("vec", i1.qualifierName());
            assertFalse(i1.wildcard());
            assertNull(i1.alias());

            ImportDeclarationStatement i2 = assertInstanceOf(ImportDeclarationStatement.class, stmts.get(2));
            assertEquals("math.vec", i2.qualifiedPath());
            assertEquals("v", i2.qualifierName());
            assertFalse(i2.wildcard());
            assertNotNull(i2.alias());
            assertEquals("v", i2.alias().lexeme());

            ImportDeclarationStatement i3 = assertInstanceOf(ImportDeclarationStatement.class, stmts.get(3));
            assertEquals("math.geom", i3.qualifiedPath());
            assertTrue(i3.wildcard());
            assertNull(i3.alias());

            ImportDeclarationStatement i4 = assertInstanceOf(ImportDeclarationStatement.class, stmts.get(4));
            assertEquals("math.ops.sqrt", i4.qualifiedPath());
            assertEquals("root", i4.qualifierName());
            assertFalse(i4.wildcard());
        }

        @Test
        @DisplayName("Rejects malformed import statements")
        void rejectsMalformedImports() {
            assertThrows(SyntaxException.class, () -> parseProgram("import;"));
            assertThrows(SyntaxException.class, () -> parseProgram("import a.;"));
            assertThrows(SyntaxException.class, () -> parseProgram("import a.* as alias;"));
            assertThrows(SyntaxException.class, () -> parseProgram("import a.b as;"));
            assertThrows(SyntaxException.class, () -> parseProgram("import a.b"));
            assertThrows(SyntaxException.class, () -> parseProgram("import 123;"));
            assertThrows(SyntaxException.class, () -> parseProgram("import a.*.b;"));
        }

        @Test
        @DisplayName("'as' is a reserved keyword (KW_AS) and cannot be used as an identifier")
        void asIsReservedKeyword() throws Exception {
            try (Lexer lexer = new Lexer("as")) {
                List<Token> tokens = lexer.getTokens();
                assertEquals(TokenType.KW_AS, tokens.getFirst().type());
            }
            assertThrows(SyntaxException.class, () -> parseProgram("int as = 1;"));
            assertThrows(SyntaxException.class, () -> parseProgram("void as() {}"));
        }

        @Test
        @DisplayName("Parses qualified types in annotations, pointers, slices, managed refs, and function types")
        void parsesQualifiedTypes() throws Exception {
            SimpleType simple = assertInstanceOf(SimpleType.class, parseType("v.Point"));
            assertTrue(simple.isQualified());
            assertEquals("v", simple.qualifier().lexeme());
            assertEquals("Point", simple.type().lexeme());
            assertFalse(simple.isPrimitive());

            PointerType ptr = assertInstanceOf(PointerType.class, parseType("v.Point*"));
            assertTrue(ptr.simpleType().isQualified());
            assertEquals("v", ptr.simpleType().qualifier().lexeme());
            assertEquals("Point", ptr.simpleType().type().lexeme());

            ManagedReferenceType ref = assertInstanceOf(ManagedReferenceType.class, parseType("v.Point^"));
            assertTrue(ref.simpleType().isQualified());

            ArrayType slice = assertInstanceOf(ArrayType.class, parseType("v.Point[]"));
            assertTrue(slice.simpleType().isQualified());

            FunctionType fnType = assertInstanceOf(FunctionType.class, parseType("v.Point(v.Vec, int)"));
            assertTrue(fnType.simpleType().isQualified());

            List<Statement> stmts = parseProgram("""
                    void f() {
                        v.Point p = v.Point(1, 2);
                        v.Point^ hp = new v.Point(3, 4);
                        v.Point[] arr = v.Point[2];
                        ulong sz = sizeof(v.Point);
                    }
                    """);
            assertEquals(1, stmts.size());
        }

        @Test
        @DisplayName("Member access expressions starting with identifier.member are not misparsed as declarations")
        void memberAccessNotMisparsedAsDeclaration() throws Exception {
            List<Statement> stmts = parseProgram("""
                    void f() {
                        v.x = 10;
                        v.foo(1, 2);
                        v.Point p = v.Point();
                    }
                    """);
            assertEquals(1, stmts.size());
            // Verify third statement is a VariableDeclarationStatement with qualified SimpleType
            var fn = (com.mar.compiler.ast.concrete.statement.FunctionDeclarationStatement) stmts.getFirst();
            assertEquals(3, fn.body().statements().size());
            VariableDeclarationStatement decl = assertInstanceOf(VariableDeclarationStatement.class, fn.body().statements().get(2));
            SimpleType st = assertInstanceOf(SimpleType.class, decl.type());
            assertTrue(st.isQualified());
            assertEquals("v", st.qualifier().lexeme());
            assertEquals("Point", st.type().lexeme());
        }
    }

    // ==================== 3. Top-Level & Local Modifier Rules ====================

    @Nested
    @DisplayName("Top-Level & Local Modifier Rules (public/internal/private vs static)")
    class ModifierRulesTests {

        @Test
        @DisplayName("public, internal, and private are valid on top-level functions, globals, structs, and unions")
        void validTopLevelAccessModifiers() throws Exception {
            SemanticModel model = analyzeSingle("""
                    public int pubVar = 1;
                    internal int intVar = 2;
                    private int privVar = 3;

                    public struct PubS { int a; }
                    internal struct IntS { int a; }
                    private struct PrivS { int a; }

                    public union PubU { int a; }
                    internal union IntU { int a; }
                    private union PrivU { int a; }

                    public int pubFn() { return pubVar; }
                    internal int intFn() { return intVar; }
                    private int privFn() { return privVar; }
                    """);
            assertNoErrors(model);
        }

        @Test
        @DisplayName("protected and family are forbidden at top level (E2001)")
        void disallowedTopLevelAccessModifiers() throws Exception {
            assertHasError(analyzeSingle("protected int f() { return 1; }"), "E2001");
            assertHasError(analyzeSingle("family int f() { return 1; }"), "E2001");
            assertHasError(analyzeSingle("protected int g = 1;"), "E2001");
            assertHasError(analyzeSingle("family int g = 1;"), "E2001");
            assertHasError(analyzeSingle("protected struct S { int a; }"), "E2001");
            assertHasError(analyzeSingle("family union U { int a; }"), "E2001");
        }

        @Test
        @DisplayName("Multiple access modifiers on one top-level declaration fail with E2034")
        void multipleTopLevelAccessModifiers() throws Exception {
            assertHasError(analyzeSingle("public private int f() { return 1; }"), "E2034");
            assertHasError(analyzeSingle("public internal int g = 1;"), "E2034");
            assertHasError(analyzeSingle("internal private struct S { int a; }"), "E2034");
        }

        @Test
        @DisplayName("static is forbidden at top level and in local variables (E2004), allowed only on type members")
        void staticRestrictedToTypeMembers() throws Exception {
            assertHasError(analyzeSingle("static int f() { return 1; }"), "E2004");
            assertHasError(analyzeSingle("static int g = 1;"), "E2004");
            assertHasError(analyzeSingle("static struct S { int a; }"), "E2004");
            assertHasError(analyzeSingle("void f() { static int x = 1; }"), "E2004");
            assertHasError(analyzeSingle("extern private int puts(byte* s);"), "E2004");
            assertHasError(analyzeSingle("extern private int c_global;"), "E2004");

            assertNoErrors(analyzeSingle("""
                    struct Counter {
                        static int count = 0;
                        static int next() {
                            count++;
                            return count;
                        }
                    }
                    """));
        }

        @Test
        @DisplayName("Access modifiers remain forbidden on local variables (E3044)")
        void accessModifiersForbiddenOnLocals() throws Exception {
            assertHasError(analyzeSingle("void f() { public int x = 1; }"), "E3044");
            assertHasError(analyzeSingle("void f() { internal int x = 1; }"), "E3044");
            assertHasError(analyzeSingle("void f() { private int x = 1; }"), "E3044");
        }
    }

    // ==================== 4. Multi-Module Semantic & Import Resolution ====================

    @Nested
    @DisplayName("ImportBinder & Cross-Module Semantic Analysis")
    class ImportSemanticTests {

        @Test
        @DisplayName("Whole-module import allows both direct (C-style) and module-qualified access")
        void wholeModuleDirectAndQualified() throws Exception {
            var units = analyzeProject(modules(
                    "math.vec", """
                            int FACTOR = 2;
                            struct Vec2 {
                                static int created = 0;
                                int x;
                                int y;
                                Vec2(int x, int y) {
                                    this.x = x;
                                    this.y = y;
                                    created++;
                                }
                                int dot(Vec2 other) {
                                    return this.x * other.x + this.y * other.y;
                                }
                                static Vec2 zero() {
                                    return Vec2(0, 0);
                                }
                            }
                            int scale(int v) { return v * FACTOR; }
                            double scale(double v) { return v * 2.0; }
                            """,
                    "app.main", """
                            import math.vec;
                            int main() {
                                Vec2 a = Vec2(1, 2);
                                vec.Vec2 b = vec.Vec2(3, 4);
                                Vec2 z = Vec2.zero();
                                vec.Vec2 z2 = vec.Vec2.zero();
                                Vec2^ hp = new vec.Vec2(5, 6);
                                vec.Vec2[] arr = vec.Vec2[2];
                                arr[0] = a;
                                arr[1] = b;
                                int c = Vec2.created + vec.Vec2.created;
                                int s1 = scale(5) + vec.scale(5);
                                double s2 = scale(1.5) + vec.scale(2.5);
                                int f = FACTOR + vec.FACTOR;
                                vec.FACTOR = 10;
                                int* fp = &vec.FACTOR;
                                return a.dot(b) + z.x + z2.y + hp.x + c + s1 + f + *fp + (int) s2;
                            }
                            """
            ));

            assertNoErrors(units.get("math.vec").model());
            assertNoErrors(units.get("app.main").model());
        }

        @Test
        @DisplayName("Aliased module import isolates symbols behind alias and does not pollute direct scope")
        void aliasedModuleIsolation() throws Exception {
            var okUnits = analyzeProject(modules(
                    "math.vec", """
                            int VAL = 42;
                            struct Point { int x; Point(int x) { this.x = x; } }
                            int add(int a, int b) { return a + b; }
                            """,
                    "app.ok", """
                            import math.vec as v;
                            int main() {
                                v.Point p = v.Point(v.VAL);
                                int(int, int) fn = v.add;
                                return fn(p.x, v.add(1, 2));
                            }
                            """
            ));
            assertNoErrors(okUnits.get("app.ok").model());

            var badVar = analyzeProject(modules(
                    "math.vec", "int VAL = 42;",
                    "app.bad", "import math.vec as v; int main() { return VAL; }"
            ));
            assertHasError(badVar.get("app.bad").model(), "E3073");

            var badFn = analyzeProject(modules(
                    "math.vec", "int add(int a, int b) { return a + b; }",
                    "app.bad", "import math.vec as v; int main() { return add(1, 2); }"
            ));
            assertHasError(badFn.get("app.bad").model(), "E3073");

            var badType = analyzeProject(modules(
                    "math.vec", "struct Point { int x; }",
                    "app.bad", "import math.vec as v; int main() { Point p = null; return p.x; }"
            ));
            assertHasError(badType.get("app.bad").model(), "E1004");
        }

        @Test
        @DisplayName("Wildcard import brings all sibling modules in target directory and fails on empty dir")
        void wildcardImport() throws Exception {
            var units = analyzeProject(modules(
                    "ops.add", "int add(int a, int b) { return a + b; }",
                    "ops.mul", "int mul(int a, int b) { return a * b; }",
                    "ops.deep.ignored", "int deep_fn() { return 99; }",
                    "app.main", """
                            import ops.*;
                            int main() {
                                return add(2, 3) + mul(4, 5) + add.add(1, 1);
                            }
                            """
            ));
            assertNoErrors(units.get("app.main").model());

            // Non-direct subdirectory is NOT pulled by 'ops.*'
            var deepAccess = analyzeProject(modules(
                    "ops.add", "int add(int a, int b) { return a + b; }",
                    "ops.deep.sub", "int deep_fn() { return 99; }",
                    "app.main", "import ops.*; int main() { return deep_fn(); }"
            ));
            assertHasError(deepAccess.get("app.main").model(), "E3073");

            // Missing/empty wildcard directory -> E2101
            var missing = analyzeProject(modules(
                    "app.main", "import nope.*; int main() { return 0; }"
            ));
            assertHasError(missing.get("app.main").model(), "E2101");
        }

        @Test
        @DisplayName("Single-symbol import (import A.sqrt; import B;) enforces 3-layer priority and isolation")
        void singleSymbolImportPriorityAndIsolation() throws Exception {
            var units = analyzeProject(modules(
                    "lib.a", """
                            int sqrt(int x) { return x * 10; }
                            double sqrt(double x) { return x * 10.0; }
                            int other_a() { return 1; }
                            """,
                    "lib.b", """
                            int sqrt(int x) { return x * 2; }
                            int pow(int x) { return x * x; }
                            """,
                    "app.main", """
                            import lib.a.sqrt;
                            import lib.b;
                            int main() {
                                int r1 = sqrt(3);
                                double r2 = sqrt(2.5);
                                int r3 = b.sqrt(3);
                                int r4 = pow(4);
                                return r1 + (int) r2 + r3 + r4;
                            }
                            """
            ));
            assertNoErrors(units.get("app.main").model());

            // Symbols other than 'sqrt' from lib.a must NOT leak
            var leakFn = analyzeProject(modules(
                    "lib.a", "int sqrt(int x) { return x; } int other_a() { return 1; }",
                    "app.main", "import lib.a.sqrt; int main() { return other_a(); }"
            ));
            assertHasError(leakFn.get("app.main").model(), "E3073");

            // 'a' must NOT be registered as a module qualifier by 'import lib.a.sqrt;'
            var leakQual = analyzeProject(modules(
                    "lib.a", "int sqrt(int x) { return x; }",
                    "app.main", "import lib.a.sqrt; int main() { return a.sqrt(2); }"
            ));
            assertHasError(leakQual.get("app.main").model(), "E3073");
        }

        @Test
        @DisplayName("Local declaration shadows both explicit single-symbol import and whole-module import")
        void localShadowsImported() throws Exception {
            var units = analyzeProject(modules(
                    "lib.a", "int compute() { return 10; }",
                    "lib.b", "int compute() { return 20; }",
                    "app.main", """
                            import lib.a.compute;
                            import lib.b;
                            int compute() { return 99; }
                            int main() {
                                return compute() + b.compute();
                            }
                            """
            ));
            assertNoErrors(units.get("app.main").model());
        }

        @Test
        @DisplayName("Single-symbol import with 'as' alias works for functions, variables, and types")
        void singleSymbolWithAlias() throws Exception {
            var units = analyzeProject(modules(
                    "lib.a", """
                            int GLOBAL = 5;
                            struct Pair {
                                int x;
                                int y;
                                Pair(int x, int y) { this.x = x; this.y = y; }
                                static int tag() { return 7; }
                            }
                            int calc(int x) { return x + 1; }
                            """,
                    "app.main", """
                            import lib.a.GLOBAL as G;
                            import lib.a.Pair as P;
                            import lib.a.calc as f;
                            int main() {
                                P p = P(G, P.tag());
                                P[] arr = P[1];
                                arr[0] = p;
                                G += 1;
                                return f(arr[0].x + arr[0].y + G);
                            }
                            """
            ));
            assertNoErrors(units.get("app.main").model());
        }

        @Test
        @DisplayName("Conflicting explicit single-symbol imports fail with E2105 and resolve cleanly with 'as'")
        void conflictingExplicitImports() throws Exception {
            var conflictFn = analyzeProject(modules(
                    "lib.a", "int sqrt(int x) { return x; }",
                    "lib.b", "int sqrt(int x) { return x * 2; }",
                    "app.main", """
                            import lib.a.sqrt;
                            import lib.b.sqrt;
                            int main() { return sqrt(4); }
                            """
            ));
            assertHasError(conflictFn.get("app.main").model(), "E2105");

            var conflictVar = analyzeProject(modules(
                    "lib.a", "int X = 1;",
                    "lib.b", "int X = 2;",
                    "app.main", """
                            import lib.a.X;
                            import lib.b.X;
                            int main() { return X; }
                            """
            ));
            assertHasError(conflictVar.get("app.main").model(), "E2105");

            var conflictType = analyzeProject(modules(
                    "lib.a", "struct T { int v; }",
                    "lib.b", "struct T { int v; }",
                    "app.main", """
                            import lib.a.T;
                            import lib.b.T;
                            int main() { return 0; }
                            """
            ));
            assertHasError(conflictType.get("app.main").model(), "E2105");

            var resolved = analyzeProject(modules(
                    "lib.a", "int sqrt(int x) { return x; }",
                    "lib.b", "int sqrt(int x) { return x * 2; }",
                    "app.main", """
                            import lib.a.sqrt;
                            import lib.b.sqrt as b_sqrt;
                            int main() { return sqrt(4) + b_sqrt(4); }
                            """
            ));
            assertNoErrors(resolved.get("app.main").model());
        }

        @Test
        @DisplayName("Duplicate identical imports do not trigger false conflicts")
        void duplicateIdenticalImportsAreIdempotent() throws Exception {
            var units = analyzeProject(modules(
                    "lib.a", "int X = 1; struct S { int v; } int f() { return X; }",
                    "app.main", """
                            import lib.a;
                            import lib.a;
                            import lib.a.f;
                            import lib.a.f;
                            int main() { S s = S(); return f() + X + s.v; }
                            """
            ));
            assertNoErrors(units.get("app.main").model());
        }

        @Test
        @DisplayName("Ambiguities across two whole-module imports report E3077 (values/calls) and E1008 (types)")
        void ambiguityAcrossWholeModules() throws Exception {
            var ambFn = analyzeProject(modules(
                    "m1", "int foo() { return 1; }",
                    "m2", "int foo() { return 2; }",
                    "app", "import m1; import m2; int main() { return foo(); }"
            ));
            assertHasError(ambFn.get("app").model(), "E3077");

            var ambFnPtr = analyzeProject(modules(
                    "m1", "int foo() { return 1; }",
                    "m2", "int foo() { return 2; }",
                    "app", "import m1; import m2; int main() { var p = foo; return p(); }"
            ));
            assertHasError(ambFnPtr.get("app").model(), "E3077");

            var ambVar = analyzeProject(modules(
                    "m1", "int G = 1;",
                    "m2", "int G = 2;",
                    "app", "import m1; import m2; int main() { return G; }"
            ));
            assertHasError(ambVar.get("app").model(), "E3077");

            var ambCtor = analyzeProject(modules(
                    "m1", "struct Box { int x; }",
                    "m2", "struct Box { int x; }",
                    "app", "import m1; import m2; int main() { var b = Box(); return 0; }"
            ));
            assertHasError(ambCtor.get("app").model(), "E3077");

            var ambType = analyzeProject(modules(
                    "m1", "struct Box { int x; }",
                    "m2", "struct Box { int x; }",
                    "app", "import m1; import m2; int main() { Box b = null; return 0; }"
            ));
            assertHasError(ambType.get("app").model(), "E1008");

            // Disambiguating via qualifiers compiles cleanly
            var disambiguated = analyzeProject(modules(
                    "m1", "int G = 1; struct Box { int x; } int foo() { return G; }",
                    "m2", "int G = 2; struct Box { int x; } int foo() { return G; }",
                    "app", """
                            import m1;
                            import m2;
                            int main() {
                                m1.Box b1 = m1.Box();
                                m2.Box b2 = m2.Box();
                                return m1.foo() + m2.foo() + m1.G + m2.G + b1.x + b2.x;
                            }
                            """
            ));
            assertNoErrors(disambiguated.get("app").model());
        }

        @Test
        @DisplayName("Import errors: missing module (E2101), missing symbol (E2101), module-vs-symbol ambiguity (E2102), alias collision (E2104)")
        void importBindingErrorCases() throws Exception {
            var missingMod = analyzeProject(modules(
                    "app", "import does.not.exist; int main() { return 0; }"
            ));
            assertHasError(missingMod.get("app").model(), "E2101");

            var missingSym = analyzeProject(modules(
                    "lib.a", "int ok() { return 1; }",
                    "app", "import lib.a.nope; int main() { return 0; }"
            ));
            assertHasError(missingSym.get("app").model(), "E2101");

            var moduleVsSymbol = analyzeProject(modules(
                    "pkg.foo", "int bar() { return 1; }",
                    "pkg.foo.bar", "int other() { return 2; }",
                    "app", "import pkg.foo.bar; int main() { return 0; }"
            ));
            assertHasError(moduleVsSymbol.get("app").model(), "E2102");

            var aliasCollision = analyzeProject(modules(
                    "p1.util", "int f() { return 1; }",
                    "p2.util", "int g() { return 2; }",
                    "app", """
                            import p1.util as u;
                            import p2.util as u;
                            int main() { return 0; }
                            """
            ));
            assertHasError(aliasCollision.get("app").model(), "E2104");
        }

        @Test
        @DisplayName("private top-level declarations are inaccessible across modules (direct, single-symbol, qualified, and qualified type)")
        void privateVisibilityEnforcement() throws Exception {
            String libSrc = """
                    private int SECRET_VAR = 7;
                    private int secret_fn() { return 7; }
                    private struct SecretType { int x; }
                    public int public_fn() { return SECRET_VAR; }
                    """;

            // Whole-module import hides private symbols
            var whole = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod; int main() { return secret_fn(); }"
            ));
            assertHasError(whole.get("app").model(), "E3073");

            // Explicit single-symbol import reports E2103
            var singleFn = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod.secret_fn; int main() { return 0; }"
            ));
            assertHasError(singleFn.get("app").model(), "E2103");

            var singleVar = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod.SECRET_VAR; int main() { return 0; }"
            ));
            assertHasError(singleVar.get("app").model(), "E2103");

            var singleType = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod.SecretType; int main() { return 0; }"
            ));
            assertHasError(singleType.get("app").model(), "E2103");

            // Qualified expression and qualified type report E2103
            var qualFn = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod as m; int main() { return m.secret_fn(); }"
            ));
            assertHasError(qualFn.get("app").model(), "E2103");

            var qualVar = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod as m; int main() { return m.SECRET_VAR; }"
            ));
            assertHasError(qualVar.get("app").model(), "E2103");

            var qualType = analyzeProject(modules(
                    "lib.mod", libSrc,
                    "app", "import lib.mod as m; int main() { m.SecretType s = null; return 0; }"
            ));
            assertHasError(qualType.get("app").model(), "E2103");
        }

        @Test
        @DisplayName("internal top-level declarations follow strictly one-way top-down directory rules")
        void internalTopDownEnforcement() throws Exception {
            String internalOwner = """
                    internal int INT_VAR = 10;
                    internal struct IntBox { int v; IntBox(int v) { this.v = v; } }
                    internal int int_fn() { return INT_VAR; }
                    """;

            // Same directory -> OK
            var sameDir = analyzeProject(modules(
                    "core.owner", internalOwner,
                    "core.peer", """
                            import core.owner;
                            int main() { IntBox b = IntBox(INT_VAR); return b.v + int_fn(); }
                            """
            ));
            assertNoErrors(sameDir.get("core.peer").model());

            // Subdirectory & deep subdirectory -> OK
            var deepChild = analyzeProject(modules(
                    "core.owner", internalOwner,
                    "core.sub.deep.child", """
                            import core.owner as o;
                            int main() { o.IntBox b = o.IntBox(o.INT_VAR); return b.v + o.int_fn(); }
                            """
            ));
            assertNoErrors(deepChild.get("core.sub.deep.child").model());

            // Parent directory trying to access child's internal -> FORBIDDEN (E2103)
            var parentAccessingChild = analyzeProject(modules(
                    "core.sub.child", internalOwner,
                    "core.parent", """
                            import core.sub.child as c;
                            int main() { return c.int_fn(); }
                            """
            ));
            assertHasError(parentAccessingChild.get("core.parent").model(), "E2103");

            var parentSingleImport = analyzeProject(modules(
                    "core.sub.child", internalOwner,
                    "core.parent", """
                            import core.sub.child.IntBox;
                            int main() { return 0; }
                            """
            ));
            assertHasError(parentSingleImport.get("core.parent").model(), "E2103");

            // Sibling directory -> FORBIDDEN (E2103)
            var siblingDir = analyzeProject(modules(
                    "pkgA.owner", internalOwner,
                    "pkgB.consumer", """
                            import pkgA.owner as o;
                            int main() { o.IntBox b = null; return 0; }
                            """
            ));
            assertHasError(siblingDir.get("pkgB.consumer").model(), "E2103");
        }

        @Test
        @DisplayName("Imported module's main() is never exposed; safe nav on qualifier, const globals, and private members are enforced")
        void edgeCasesAndGuards() throws Exception {
            // main() never leaks
            var mainHidden = analyzeProject(modules(
                    "lib.other", "int main() { return 42; }",
                    "app", "import lib.other as o; int main() { return o.main(); }"
            ));
            assertHasError(mainHidden.get("app").model(), "E3066");

            var mainSingleImport = analyzeProject(modules(
                    "lib.other", "int main() { return 42; }",
                    "app", "import lib.other.main; int main() { return 0; }"
            ));
            assertHasError(mainSingleImport.get("app").model(), "E2101");

            // Safe navigation on module qualifier -> E3065
            var safeNav = analyzeProject(modules(
                    "lib.a", "int X = 1;",
                    "app", "import lib.a as a; int main() { return a?.X; }"
            ));
            assertHasError(safeNav.get("app").model(), "E3065");

            // const imported global cannot be modified (E3030) or addressed (E3014)
            var mutateConst = analyzeProject(modules(
                    "lib.a", "const int PI_INT = 3;",
                    "app", "import lib.a as a; int main() { a.PI_INT = 4; return a.PI_INT; }"
            ));
            assertHasError(mutateConst.get("app").model(), "E3030");

            var addrConst = analyzeProject(modules(
                    "lib.a", "const int PI_INT = 3;",
                    "app", "import lib.a as a; int main() { int* p = &a.PI_INT; return *p; }"
            ));
            assertHasError(addrConst.get("app").model(), "E3014");

            // Unknown qualifier / unknown type in qualified type annotation -> E1004
            var badQualType = analyzeProject(modules(
                    "lib.a", "struct Real { int x; }",
                    "app", "import lib.a as a; void f() { unknown.Real x = null; a.Fake y = null; }"
            ));
            assertHasError(badQualType.get("app").model(), "E1004");
            assertEquals(2, badQualType.get("app").model().diagnostics().errors().size());

            // Private field, method, and constructor of an imported struct stay private (E3084)
            var privMember = analyzeProject(modules(
                    "lib.a", """
                            struct Secret {
                                private int hidden = 5;
                                private Secret(int x) { hidden = x; }
                                public Secret() {}
                                private int peek() { return hidden; }
                            }
                            """,
                    "app", """
                            import lib.a;
                            int main() {
                                Secret s = Secret();
                                int a = s.hidden;
                                int b = s.peek();
                                Secret s2 = Secret(1);
                                return a + b + s2.hidden;
                            }
                            """
            ));
            assertHasError(privMember.get("app").model(), "E3084");
        }
    }

    // ==================== 5. NameMangler Multi-Module Tests ====================

    @Nested
    @DisplayName("NameMangler Multi-Module Prefixing")
    class NameManglerMultiModuleTests {

        @Test
        @DisplayName("Symbols in distinct modules get distinct mangled names while main and extern stay unprefixed")
        void distinctPrefixesAcrossModules() throws Exception {
            var units = analyzeProject(modules(
                    "alpha.mod", """
                            extern int puts(byte* s);
                            int G = 1;
                            struct Box {
                                static int count = 0;
                                int v = 1;
                                Box(int v) { this.v = v; }
                                int get() { return v; }
                                static int zero() { return 0; }
                            }
                            int work(int x) { return x; }
                            """,
                    "beta.mod", """
                            extern int puts(byte* s);
                            int G = 2;
                            struct Box {
                                static int count = 0;
                                int v = 2;
                                Box(int v) { this.v = v; }
                                int get() { return v; }
                                static int zero() { return 0; }
                            }
                            int work(int x) { return x * 2; }
                            int main() { return 0; }
                            """
            ));

            SemanticModel alpha = units.get("alpha.mod").model();
            SemanticModel beta = units.get("beta.mod").model();
            assertNoErrors(alpha);
            assertNoErrors(beta);

            FunctionSymbol alphaWork = alpha.moduleScope().resolveLocalFunctions("work").getFirst();
            FunctionSymbol betaWork = beta.moduleScope().resolveLocalFunctions("work").getFirst();
            assertNotEquals(NameMangler.mangleFunction(alphaWork, alpha), NameMangler.mangleFunction(betaWork, beta));
            assertEquals("mar_f_M2_5_alpha_3_mod_4_work__1F_pi", NameMangler.mangleFunction(alphaWork, alpha));
            assertEquals("mar_f_M2_4_beta_3_mod_4_work__1F_pi", NameMangler.mangleFunction(betaWork, beta));

            // extern and main remain unprefixed
            FunctionSymbol alphaPuts = alpha.moduleScope().resolveLocalFunctions("puts").getFirst();
            FunctionSymbol betaMain = beta.moduleScope().resolveLocalFunctions("main").getFirst();
            assertEquals("puts", NameMangler.mangleFunction(alphaPuts, alpha));
            assertEquals("main", NameMangler.mangleFunction(betaMain, beta));

            // globals
            VariableSymbol alphaG = alpha.moduleScope().resolveLocalVariable("G").orElseThrow();
            VariableSymbol betaG = beta.moduleScope().resolveLocalVariable("G").orElseThrow();
            assertEquals("mar_g_M2_5_alpha_3_mod_1_G", NameMangler.mangleGlobalVariable(alphaG, alpha));
            assertEquals("mar_g_M2_4_beta_3_mod_1_G", NameMangler.mangleGlobalVariable(betaG, beta));

            // composite types, field initializers, static fields, ctors, methods
            CompositeSemanticType alphaBox = alpha.moduleScope().resolveLocalType("Box").orElseThrow().type();
            CompositeSemanticType betaBox = beta.moduleScope().resolveLocalType("Box").orElseThrow().type();
            assertEquals("%struct.M2_5_alpha_3_mod_3_Box", alphaBox.llvmTypeName());
            assertEquals("%struct.M2_4_beta_3_mod_3_Box", betaBox.llvmTypeName());
            assertNotEquals(NameMangler.mangleFieldInitializer(alphaBox), NameMangler.mangleFieldInitializer(betaBox));

            FieldSymbol alphaCount = alphaBox.resolveField("count").orElseThrow();
            FieldSymbol betaCount = betaBox.resolveField("count").orElseThrow();
            assertNotEquals(
                    NameMangler.mangleStaticField(alphaBox, alphaCount),
                    NameMangler.mangleStaticField(betaBox, betaCount)
            );

            // module init functions
            assertEquals("__mar_init_M2_5_alpha_3_mod_globals", NameMangler.mangleModuleInit(alpha.moduleId()));
            assertEquals("__mar_init_M2_4_beta_3_mod_globals", NameMangler.mangleModuleInit(beta.moduleId()));
        }
    }

    // ==================== 6. Multi-Module Native LLVM 21 E2E Tests ====================

    @Nested
    @DisplayName("Multi-Module Native LLVM 21 + Clang E2E")
    class MultiModuleEndToEndTests {

        @Test
        @DisplayName("Dependency chain initializes globals & static fields in order before main")
        void dependencyGlobalInitOrder(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", """
                                    extern int printf(byte* fmt, object... args);
                                    """,
                            "layer.base", """
                                    int BASE_VAL = 10;
                                    int next_base() {
                                        BASE_VAL += 5;
                                        return BASE_VAL;
                                    }
                                    """,
                            "layer.mid", """
                                    import layer.base;
                                    int MID_VAL = BASE_VAL * 3;
                                    struct Config {
                                        static int offset = BASE_VAL + 1;
                                        int v = 7;
                                        Config() {}
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import layer.base;
                                    import layer.mid;
                                    int LOCAL_SUM = BASE_VAL + MID_VAL + Config.offset;
                                    int main() {
                                        Config c = Config();
                                        int after = next_base();
                                        printf(c"%d|%d|%d|%d|%d|%d\\n",
                                               BASE_VAL, MID_VAL, Config.offset, c.v, LOCAL_SUM, after);
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "init_order", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("15|30|11|7|51|15\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Same-named structs, functions, and private helpers in distinct modules link with zero collisions")
        void zeroCollisionAcrossSameNamedSymbols(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "pkg.a", """
                                    private int SECRET = 100;
                                    private int helper() { return SECRET + 1; }
                                    struct Box {
                                        static int tag = 10;
                                        int value = 2;
                                        Box(int v) { this.value += v; }
                                        int compute() { return this.value + helper(); }
                                    }
                                    """,
                            "pkg.b", """
                                    private int SECRET = 200;
                                    private int helper() { return SECRET + 2; }
                                    struct Box {
                                        static int tag = 20;
                                        long value = 5;
                                        Box(long v) { this.value += v; }
                                        long compute() { return this.value + (long) helper(); }
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import pkg.a as pa;
                                    import pkg.b as pb;
                                    int main() {
                                        pa.Box a = pa.Box(3);
                                        pb.Box b = pb.Box(4);
                                        pa.Box^ ha = new pa.Box(10);
                                        printf(c"%d|%lld|%d|%d|%d\\n",
                                               a.compute(), b.compute(), ha.compute(), pa.Box.tag, pb.Box.tag);
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "zero_collision", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("106|211|113|10|20\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Single-symbol import priority (import A.calc; import B;) and aliases execute expected targets")
        void singleSymbolPriorityAndAliasesE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "math.a", """
                                    int FACTOR = 10;
                                    int calc(int x) { return x * FACTOR; }
                                    double calc(double x) { return x * 10.0; }
                                    struct Vec { int x; Vec(int x) { this.x = x; } }
                                    """,
                            "math.b", """
                                    int calc(int x) { return x + 1; }
                                    int bonus(int x) { return x * 3; }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import math.a.calc;
                                    import math.a.Vec as V;
                                    import math.a.FACTOR as F;
                                    import math.b;
                                    int main() {
                                        V v = V(4);
                                        int fromA = calc(v.x);
                                        int fromADouble = (int) calc(2.5);
                                        int fromB = b.calc(v.x);
                                        int fromBBonus = bonus(v.x);
                                        F = 100;
                                        int afterMut = calc(2);
                                        printf(c"%d|%d|%d|%d|%d\\n",
                                               fromA, fromADouble, fromB, fromBBonus, afterMut);
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "single_symbol_e2e", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("40|25|5|12|200\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Wildcard import links multiple modules in directory")
        void wildcardImportE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "ops.add", "int add(int a, int b) { return a + b; }",
                            "ops.mul", "int mul(int a, int b) { return a * b; }",
                            "ops.sub", "int sub(int a, int b) { return a - b; }",
                            "app.main", """
                                    import ffi.stdio;
                                    import ops.*;
                                    int main() {
                                        printf(c"%d|%d|%d\\n", add(3, 4), mul(3, 4), sub(10, 4));
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "wildcard_e2e", LlvmNativeBackend.OptLevel.O1
            );

            assertEquals(0, run.exitCode());
            assertEquals("7|12|6\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Cross-module custom overrides of equals, hashCode, and toString work via operators and managed refs")
        void crossModuleStructOverridesE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "domain.id", """
                                    struct TokenId {
                                        int code;
                                        int salt;
                                        TokenId(int code, int salt) {
                                            this.code = code;
                                            this.salt = salt;
                                        }
                                        boolean equals(TokenId other) {
                                            return this.code == other.code;
                                        }
                                        long hashCode() {
                                            return (long) this.code * 1000;
                                        }
                                        string toString() {
                                            return "Tok#" + this.code.toString();
                                        }
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import domain.id as d;
                                    int main() {
                                        d.TokenId a = d.TokenId(9, 1);
                                        d.TokenId b = d.TokenId(9, 77);
                                        d.TokenId^ ra = new d.TokenId(9, 2);
                                        d.TokenId^ rb = new d.TokenId(9, 3);
                                        printf(c"%d|%d|%d|%lld|%s\\n",
                                               a == b, ra == rb, ra === rb, a.hashCode(), ra.toString().cString());
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "cross_overrides", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("1|1|0|9000|Tok#9\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Cross-module non-POD union works with constructor, method, equality, hashCode, toString, sizeof")
        void crossModuleUnionE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "low.bits", """
                                    union Raw64 {
                                        int lo;
                                        long full;
                                        Raw64(long v) { this.full = v; }
                                        int low() { return this.lo; }
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import low.bits;
                                    int main() {
                                        Raw64 a = Raw64(55);
                                        Raw64 b = Raw64(55);
                                        Raw64 c = Raw64(99);
                                        printf(c"%d|%d|%d|%d|%s|%llu\\n",
                                               a.low(), a == b, a.hashCode() == b.hashCode(),
                                               a != c, a.toString().cString(), sizeof(Raw64));
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "cross_union", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("55|1|1|1|union length: 8|8\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Cross-module Mar typed varargs (0 args, N args, direct slice) work cleanly")
        void crossModuleMarVarargsE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "math.agg", """
                                    int sum_all(int base, int... nums) {
                                        int acc = base;
                                        for (int i = 0; i < nums.intLength(); i++) {
                                            acc += nums[i];
                                        }
                                        return acc;
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import math.agg;
                                    int main() {
                                        int s0 = sum_all(5);
                                        int s3 = sum_all(5, 1, 2, 3);
                                        int[] arr = int[3];
                                        arr[0] = 10;
                                        arr[1] = 20;
                                        arr[2] = 30;
                                        int sSlice = sum_all(1, arr);
                                        printf(c"%d|%d|%d\\n", s0, s3, sSlice);
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "cross_varargs", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("5|11|61\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Transitive composite type metadata works without importing the intermediate type module")
        void transitiveCompositeMetadataE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "geo.point", """
                                    struct Point {
                                        int x;
                                        int y;
                                        Point(int x, int y) { this.x = x; this.y = y; }
                                        int sum() { return this.x + this.y; }
                                    }
                                    """,
                            "geo.rect", """
                                    import geo.point;
                                    struct Rect {
                                        Point origin;
                                        int w;
                                        int h;
                                        Rect(int x, int y, int w, int h) {
                                            this.origin = Point(x, y);
                                            this.w = w;
                                            this.h = h;
                                        }
                                        int area() { return this.w * this.h; }
                                    }
                                    """,
                            "app.main", """
                                    import ffi.stdio;
                                    import geo.rect;
                                    int main() {
                                        Rect r = Rect(3, 4, 5, 6);
                                        printf(c"%d|%d|%d|%d\\n",
                                               r.origin.x, r.origin.y, r.origin.sum(), r.area());
                                        return 0;
                                    }
                                    """
                    ),
                    "app.main", tempDir, "transitive_types", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("3|4|7|30\n", normalizeNewlines(run.output()));
        }

        @Test
        @DisplayName("Top-down internal declarations execute cleanly from a deeply nested child module")
        void internalTopDownE2E(@TempDir Path tempDir) throws Exception {
            ClangDriver.ProcessResult run = compileAndRunProject(
                    modules(
                            "ffi.stdio", "extern int printf(byte* fmt, object... args);",
                            "engine.core", """
                                    internal int MAGIC = 77;
                                    internal struct Handle {
                                        int id;
                                        Handle(int id) { this.id = id; }
                                        int value() { return this.id + MAGIC; }
                                    }
                                    internal int boost(int x) { return x * 2; }
                                    """,
                            "engine.render.gl.main", """
                                    import ffi.stdio;
                                    import engine.core;
                                    int main() {
                                        Handle h = Handle(3);
                                        printf(c"%d|%d\\n", h.value(), boost(MAGIC));
                                        return 0;
                                    }
                                    """
                    ),
                    "engine.render.gl.main", tempDir, "internal_topdown", LlvmNativeBackend.OptLevel.O2
            );

            assertEquals(0, run.exitCode());
            assertEquals("80|154\n", normalizeNewlines(run.output()));
        }
    }
}