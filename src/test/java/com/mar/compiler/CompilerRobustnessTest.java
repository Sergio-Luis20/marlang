package com.mar.compiler;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmCodeGenerator;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.codegen.llvm.NameMangler;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.MangleCodec;
import com.mar.compiler.semantic.model.ModuleId;
import com.mar.compiler.semantic.model.SemanticModel;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.type.*;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class CompilerRobustnessTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();
    private final MarProjectCompiler projectCompiler = new MarProjectCompiler();

    private static Path writeFile(Path root, String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    private static SemanticModel analyze(String source) throws Exception {
        return new SemanticChecker().analyze(parse(source));
    }

    private static void assertNoErrors(SemanticModel model) {
        assertFalse(model.hasErrors(), () -> "Expected no errors, got: " + model.diagnostics().errors());
    }

    private static void assertHasError(SemanticModel model, String code) {
        assertTrue(
                model.diagnostics().errors().stream().anyMatch(d -> code.equals(d.code())),
                () -> "Expected [" + code + "], got: " + model.diagnostics().errors()
        );
    }

    private ClangDriver.ProcessResult compileAndRunSingle(String source, Path tempDir, String name) throws Exception {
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
        assertTrue(link.succeeded(), () -> "Link failed:\n" + link.output() + "\n--- IR ---\n" + ir);
        return clang.runExecutable(exe);
    }

    private static synchronized String[] invokeCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            int code = Main.run(args);
            return new String[]{
                    Integer.toString(code),
                    out.toString(StandardCharsets.UTF_8).replace("\r\n", "\n"),
                    err.toString(StandardCharsets.UTF_8).replace("\r\n", "\n")
            };
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
    }

    // ==================== 1. Injective Name Mangling ====================

    @Nested
    @DisplayName("Injective Name Mangling")
    class InjectiveManglingTests {

        @Test
        @DisplayName("ModuleId.manglePrefix distinguishes underscore segments from directory separators")
        void modulePrefixInjectivity() {
            List<ModuleId> ids = List.of(
                    ModuleId.ANONYMOUS,
                    new ModuleId(List.of("foo_bar"), null),
                    new ModuleId(List.of("foo", "bar"), null),
                    new ModuleId(List.of("foo_bar", "baz"), null),
                    new ModuleId(List.of("foo", "bar_baz"), null),
                    new ModuleId(List.of("foo", "mar", "bar"), null),
                    new ModuleId(List.of("foo_mar_bar"), null),
                    new ModuleId(List.of("M1_3_foo"), null),
                    new ModuleId(List.of("é"), null),
                    new ModuleId(List.of("u00e9"), null),
                    new ModuleId(List.of("ue9"), null),
                    new ModuleId(List.of("_ue9_"), null)
            );

            Set<String> seen = new HashSet<>();
            for (ModuleId id : ids) {
                String prefix = id.manglePrefix();
                assertTrue(prefix.matches("[a-zA-Z0-9_]*"), "Non-ASCII prefix: " + prefix);
                assertTrue(seen.add(prefix), "Collision detected for module " + id.segments() + ": " + prefix);
            }
        }

        @Test
        @DisplayName("MangleCodec and CompositeSemanticType.llvmTypeName prevent Unicode and delimiter collisions")
        void unicodeAndDelimiterInjectivity() {
            List<String> trickyNames = List.of(
                    "é", "u00e9", "ue9", "_ue9_", "__ue9__",
                    "a_b", "a__b", "1_a", "3_foo", "😀", "u1f600", "_u1f600_"
            );

            Set<String> encodedAtoms = new HashSet<>();
            Set<String> encodedIdents = new HashSet<>();
            Set<String> llvmTypes = new HashSet<>();
            Position pos = new Position(1, 1);

            for (String name : trickyNames) {
                String atom = MangleCodec.escapeAtom(name);
                String ident = MangleCodec.encodeIdent(name);
                CompositeSemanticType type = new CompositeSemanticType(name, CompositeSemanticType.Kind.STRUCT, Set.of(), pos);
                String llvm = type.llvmTypeName();

                assertTrue(atom.matches("[a-zA-Z0-9_]*"));
                assertTrue(encodedAtoms.add(atom), "escapeAtom collision for: " + name + " -> " + atom);
                assertTrue(encodedIdents.add(ident), "encodeIdent collision for: " + name + " -> " + ident);
                assertTrue(llvmTypes.add(llvm), "llvmTypeName collision for: " + name + " -> " + llvm);
            }
        }

        @Test
        @DisplayName("NameMangler prevents collisions across static fields, free vs member functions, and param signatures")
        void symbolAndSignatureInjectivity() {
            Position pos = new Position(1, 1);
            ModuleId modFlat = new ModuleId(List.of("foo_bar"), null);
            ModuleId modDir = new ModuleId(List.of("foo", "bar"), null);

            // Static fields: (A_B, c) vs (A, B_c)
            CompositeSemanticType typeAB = new CompositeSemanticType("A_B", CompositeSemanticType.Kind.STRUCT, Set.of(), pos);
            CompositeSemanticType typeA = new CompositeSemanticType("A", CompositeSemanticType.Kind.STRUCT, Set.of(), pos);
            FieldSymbol fieldC = new FieldSymbol("c", PrimitiveType.INT, Set.of(TokenType.KW_STATIC), pos, typeAB, true);
            FieldSymbol fieldBc = new FieldSymbol("B_c", PrimitiveType.INT, Set.of(TokenType.KW_STATIC), pos, typeA, true);
            assertNotEquals(
                    NameMangler.mangleStaticField(typeAB, fieldC),
                    NameMangler.mangleStaticField(typeA, fieldBc)
            );

            // Free function vs instance method vs static method vs constructor
            FunctionSemanticType voidSig = new FunctionSemanticType(PrimitiveType.VOID, List.of());
            FunctionSymbol freeFn = new FunctionSymbol("Foo__m_bar", voidSig, List.of(), Set.of(), pos, true);
            FunctionSymbol memberFn = new FunctionSymbol("bar", voidSig, List.of(), Set.of(), pos, true);
            CompositeSemanticType fooType = new CompositeSemanticType("Foo", CompositeSemanticType.Kind.CLASS, Set.of(), pos);

            Set<String> callables = Set.of(
                    NameMangler.mangleFunction(freeFn, ModuleId.ANONYMOUS, false),
                    NameMangler.mangleMemberFunction(fooType, memberFn, false, false),
                    NameMangler.mangleMemberFunction(fooType, memberFn, false, true),
                    NameMangler.mangleMemberFunction(fooType, memberFn, true, false)
            );
            assertEquals(4, callables.size());

            // Same function name in foo_bar.mar vs foo/bar.mar
            FunctionSymbol f1 = new FunctionSymbol("calc", voidSig, List.of(), Set.of(), pos, true);
            assertNotEquals(
                    NameMangler.mangleFunction(f1, modFlat, false),
                    NameMangler.mangleFunction(f1, modDir, false)
            );

            // Parameter types: (Foo_bar) vs (Foo, bar)
            CompositeSemanticType fooBar = new CompositeSemanticType("Foo_bar", CompositeSemanticType.Kind.STRUCT, Set.of(), pos);
            CompositeSemanticType bar = new CompositeSemanticType("bar", CompositeSemanticType.Kind.STRUCT, Set.of(), pos);
            FunctionSymbol sigSingle = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.VOID, List.of(fooBar)), List.of("a"), Set.of(), pos, true);
            FunctionSymbol sigPair = new FunctionSymbol("f", new FunctionSemanticType(PrimitiveType.VOID, List.of(fooType, bar)), List.of("a", "b"), Set.of(), pos, true);
            assertNotEquals(
                    NameMangler.mangleFunction(sigSingle, ModuleId.ANONYMOUS, false),
                    NameMangler.mangleFunction(sigPair, ModuleId.ANONYMOUS, false)
            );
        }

        @Test
        @DisplayName("E2E: foo_bar.mar and foo/bar.mar with identical symbols and Unicode types link cleanly")
        void collidingModuleNamesLinkCleanlyE2E(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
            writeFile(srcDir, "foo_bar.mar", """
                    int VAL = 10;
                    struct é { int x; é(int x) { this.x = x; } }
                    struct u00e9 { int x; u00e9(int x) { this.x = x; } }
                    int get() { return VAL; }
                    """);
            writeFile(srcDir, "foo/bar.mar", """
                    int VAL = 20;
                    struct é { int x; é(int x) { this.x = x; } }
                    int get() { return VAL; }
                    """);
            Path entry = writeFile(srcDir, "main.mar", """
                    import ffi.stdio;
                    import foo_bar as fb;
                    import foo.bar as fdir;
                    int main() {
                        fb.é a = fb.é(1);
                        fb.u00e9 b = fb.u00e9(2);
                        fdir.é c = fdir.é(3);
                        printf(c"%d|%d|%d|%d|%d\\n", fb.get(), fdir.get(), a.x, b.x, c.x);
                        return 0;
                    }
                    """);

            MarProjectCompiler.CompilationResult res = projectCompiler.buildExecutable(
                    entry, srcDir, tempDir.resolve("mangle_e2e"), LlvmNativeBackend.OptLevel.O2
            );
            assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());
            ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
            assertEquals(0, run.exitCode());
            assertEquals("10|20|1|2|3\n", run.output().replace("\r\n", "\n"));
        }
    }

    // ==================== 2. Multiple main() Functions & --entry ====================

    @Nested
    @DisplayName("Multi-Module Entry Point ('main') Validation")
    class MultipleMainTests {

        @Test
        @DisplayName("Fails when multiple modules declare main() without --entry, and builds/runs selected module with --entry")
        void multipleMainRequiresEntryAndLinksCleanly(@TempDir Path tempDir) throws Exception {
            Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

            Path srcDir = tempDir.resolve("src");
            writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
            writeFile(srcDir, "lib/tool.mar", """
                    import ffi.stdio;
                    int SEED = 50;
                    int helper() { return SEED + 7; }
                    void main() {
                        printf(c"from-tool:%d\\n", helper());
                    }
                    """);
            Path entry = writeFile(srcDir, "app/main.mar", """
                    import ffi.stdio;
                    import lib.tool;
                    int main() {
                        printf(c"from-app:%d\\n", helper());
                        return 0;
                    }
                    """);

            // 1. Without --entry -> compilation error listing both modules
            var ambiguous = projectCompiler.emitIr(entry, srcDir);
            assertFalse(ambiguous.succeeded());
            assertTrue(
                    ambiguous.errors().stream().anyMatch(e -> e.contains("Multiple 'main' functions found")),
                    () -> "Unexpected errors: " + ambiguous.errors()
            );

            // 2. Selecting app.main -> runs app.main and mangles lib.tool's main cleanly
            var resApp = projectCompiler.buildExecutable(
                    entry, srcDir, tempDir.resolve("exe_app"), LlvmNativeBackend.OptLevel.O2, "app.main"
            );
            assertTrue(resApp.succeeded(), () -> "Build failed: " + resApp.errors());
            var runApp = clang.runExecutable(resApp.outputExecutable());
            assertEquals(0, runApp.exitCode());
            assertEquals("from-app:57\n", runApp.output().replace("\r\n", "\n"));

            // 3. Selecting lib.tool (void main()) -> runs lib.tool's main via wrapper with zero collision
            var resTool = projectCompiler.buildExecutable(
                    entry, srcDir, tempDir.resolve("exe_tool"), LlvmNativeBackend.OptLevel.O2, "lib.tool"
            );
            assertTrue(resTool.succeeded(), () -> "Build failed: " + resTool.errors());
            var runTool = clang.runExecutable(resTool.outputExecutable());
            assertEquals(0, runTool.exitCode());
            assertEquals("from-tool:57\n", runTool.output().replace("\r\n", "\n"));

            // 4. Invalid --entry (nonexistent module or module without main)
            var badMissing = projectCompiler.emitIr(entry, srcDir, "no.such.mod");
            assertFalse(badMissing.succeeded());
            assertTrue(badMissing.errors().stream().anyMatch(e -> e.contains("not found")));

            var badNoMain = projectCompiler.emitIr(entry, srcDir, "ffi.stdio");
            assertFalse(badNoMain.succeeded());
            assertTrue(badNoMain.errors().stream().anyMatch(e -> e.contains("does not declare a 'main'")));

            // 5. CLI --entry flag end-to-end
            String[] cliRun = invokeCli(
                    "run", entry.toString(), "--src", srcDir.toString(), "--entry", "lib.tool"
            );
            assertEquals("0", cliRun[0], () -> "stderr: " + cliRun[2]);
            assertEquals("from-tool:57\n", cliRun[1]);
        }
    }

    // ==================== 3. Interface Default Conflicts & Multi-Extends ====================

    @Nested
    @DisplayName("Interface Default Method Conflicts & Multi-Interface Inheritance")
    class InterfaceConflictAndHierarchyTests {

        @Test
        @DisplayName("Rejects conflicting default methods from unrelated interfaces with E2058 across classes, interfaces, structs, and transitive hierarchies")
        void rejectsConflictingInterfaceDefaults() throws Exception {
            // Class implementing two unrelated interfaces with default value()
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    class C implements A, B {}
                    """), "E2058");

            // Interface extending two unrelated interfaces with default value()
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    interface D extends A, B {}
                    """), "E2058");

            // Abstract class implementing two conflicting defaults
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    abstract class AC implements A, B {}
                    """), "E2058");

            // Struct implementing two conflicting defaults
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    struct S implements A, B { int x; }
                    """), "E2058");

            // Default vs abstract from unrelated interfaces
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value(); }
                    class C implements A, B {}
                    """), "E2058");

            // Transitive conflict via superclass that only inherited A's default
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    class Base implements A {}
                    class Sub extends Base implements B {}
                    """), "E2058");

            // Re-abstraction in subinterface requires concrete class to implement (E2048) regardless of order
            assertHasError(analyze("""
                    interface A { public int value() { return 10; } }
                    interface Sub extends A { public int value(); }
                    class C implements A, Sub {}
                    """), "E2048");
        }

        @Test
        @DisplayName("Allows diamond single-source default, class-wins, explicit override, and subinterface override")
        void allowsValidInterfaceResolutions() throws Exception {
            assertNoErrors(analyze("""
                    interface Root { public int value() { return 1; } }
                    interface Left extends Root {}
                    interface Right extends Root {}
                    class Diamond implements Left, Right {}

                    interface A { public int value() { return 10; } }
                    interface B { public int value() { return 20; } }
                    class Base { public int value() { return 5; } }
                    class ClassWins extends Base implements A, B {}

                    class ExplicitOverride implements A, B {
                        @Override
                        public int value() { return 99; }
                    }

                    interface ResolvedIface extends A, B {
                        @Override
                        public int value() { return 30; }
                    }
                    class UsesResolved implements ResolvedIface {}
                    """));
        }

        @Test
        @DisplayName("E2E: Subinterface default override is order-independent (implements A, Sub vs Sub, A) and multi-extends (B, C, D) works natively")
        void orderIndependentSubinterfaceAndMultiExtendsE2E(@TempDir Path tempDir) throws Exception {
            String src = """
                    extern int printf(byte* fmt, object... args);

                    interface A {
                        public int value() { return 10; }
                    }

                    interface Sub extends A {
                        @Override
                        public int value() { return 20; }
                    }

                    class Order1 implements A, Sub {}
                    class Order2 implements Sub, A {}
                    class BaseA implements A {}
                    class ChildSub extends BaseA implements Sub {}

                    interface I1 { int m1(); }
                    interface I2 { int m2(); }
                    interface I3 { int m3(); }
                    interface Combined extends I1, I2, I3 {
                        int total() { return this.m1() + this.m2() + this.m3(); }
                    }

                    class Impl implements Combined {
                        @Override public int m1() { return 1; }
                        @Override public int m2() { return 2; }
                        @Override public int m3() { return 3; }
                    }

                    int main() {
                        Order1 o1 = new Order1();
                        Order2 o2 = new Order2();
                        ChildSub cs = new ChildSub();
                        A a1 = o1;
                        A a2 = o2;
                        A a3 = cs;

                        Combined comb = new Impl();
                        I1 i1 = comb;
                        I2 i2 = comb;
                        I3 i3 = comb;

                        printf(c"%d|%d|%d|%d|%d|%d|%d|%d|%d|%d\\n",
                                o1.value(), o2.value(), cs.value(),
                                a1.value(), a2.value(), a3.value(),
                                comb.total(), i1.m1(), i2.m2(), i3.m3());
                        return 0;
                    }
                    """;

            ClangDriver.ProcessResult run = compileAndRunSingle(src, tempDir, "iface_robust");
            assertEquals(0, run.exitCode());
            assertEquals("20|20|20|20|20|20|6|1|2|3\n", run.output().replace("\r\n", "\n"));
        }
    }
}