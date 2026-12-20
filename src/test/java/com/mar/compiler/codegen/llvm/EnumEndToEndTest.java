package com.mar.compiler.codegen.llvm;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.SemanticChecker;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EnumEndToEndTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        return compileAndRun(source, tempDir, name, LlvmNativeBackend.OptLevel.O2);
    }

    private ClangDriver.ProcessResult compileAndRun(
            String source,
            Path tempDir,
            String name,
            LlvmNativeBackend.OptLevel optLevel
    ) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(source)) {
            stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path obj = tempDir.resolve(name + objExt);
        Path exe = tempDir.resolve(name);

        nativeBackend.emitObjectFile(ir, obj, optLevel);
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

    @Test
    @DisplayName("Backing types, explicit/auto-increment values, built-in methods, values(), valueOf(), and exhaustive switch")
    void backingTypesBuiltInsAndSwitchE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                enum Color { RED, GREEN, BLUE }
                enum Code : short { NEG = -10, NEXT, JUMP = 300, AFTER }
                enum Tiny : ubyte { ZERO = 0, MAX = 255 }

                int colorWeight(Color c) {
                    switch (c) {
                        case RED -> return 1;
                        case Color.GREEN -> return 2;
                        case BLUE -> return 3;
                    }
                }

                int main() {
                    Color[] colors = Color.values();
                    int sumWeights = 0;
                    for (int i = 0; i < colors.intLength(); i++) {
                        sumWeights += colorWeight(colors[i]);
                    }

                    Color g = Color.valueOf("GREEN");
                    Code j = Code.valueOf("JUMP");
                    Code n = Code.NEXT;
                    Tiny m = Tiny.MAX;

                    int cmp1 = Color.RED.compareTo(Color.BLUE);
                    int cmp2 = Code.AFTER.compareTo(Code.NEG);
                    int eqOk = (g == Color.GREEN && g.equals(Color.GREEN) && g != Color.RED) ? 1 : 0;
                    int hashOk = (g.hashCode() == Color.GREEN.hashCode()) ? 1 : 0;

                    printf(c"%llu|%llu|%llu|%d|%s|%d|%d|%d|%d|%d|%d|%d|%d|%s|%d\\n",
                            sizeof(Color), sizeof(Code), sizeof(Tiny),
                            sumWeights,
                            g.name().cString(), g.ordinal(), g.value(),
                            j.ordinal(), (int) j.value(),
                            n.ordinal(), (int) n.value(),
                            cmp1, cmp2,
                            m.toString().cString(),
                            eqOk + hashOk + (int) m.value());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_basics");
        assertEquals(0, run.exitCode());
        assertEquals("4|2|1|6|GREEN|1|1|2|300|1|-9|-2|3|MAX|257\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Rich enum with const fields, field initializers, overloaded private ctors, static members, and record integration")
    void richEnumFieldsConstructorsAndRecordsE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                enum Http : ushort {
                    OK("OK") = 200,
                    CREATED("Created", 1) = 201,
                    NOT_FOUND("Not Found") = 404;

                    static int defaultTag = 7;
                    public string reason;
                    public int tier = 10;

                    Http(string reason) {
                        this.reason = reason;
                        this.tier = (int) this.value() >= 400 ? 2 : 1;
                    }

                    Http(string reason, int customTier) {
                        this.reason = reason;
                        this.tier = customTier + defaultTag;
                    }

                    public boolean isError() {
                        return this.value() >= 400;
                    }

                    public string summary() {
                        return this.name() + ":" + reason + ":" + this.value().toString() + ":" + this.tier.toString();
                    }
                }

                record struct Response {
                    Http status;
                    int bytes;
                }

                int main() {
                    Response r1 = Response(Http.OK, 128);
                    Response r2 = Response(Http.OK, 128);
                    Response r3 = Response(Http.NOT_FOUND, 0);

                    printf(c"%s|%s|%s|%d|%d|%s\\n",
                            Http.OK.summary().cString(),
                            Http.CREATED.summary().cString(),
                            Http.NOT_FOUND.summary().cString(),
                            Http.NOT_FOUND.isError() ? 1 : 0,
                            (r1 == r2 && r1 != r3 && r1.hashCode() == r2.hashCode()) ? 1 : 0,
                            r1.toString().cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_rich");
        assertEquals(0, run.exitCode());
        assertEquals(
                "OK:OK:200:1|CREATED:Created:201:8|NOT_FOUND:Not Found:404:2|1|1|Response{status=OK, bytes=128}\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("Per-variant method overrides: abstract methods, selective default overrides, and toString() overrides")
    void perVariantMethodOverridesAndToStringE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                enum Op {
                    ADD("+") {
                        @Override
                        public int apply(int a, int b) { return a + b; }
                    },
                    SUB("-") {
                        @Override
                        public int apply(int a, int b) { return a - b; }
                        @Override
                        public string describe() { return "minus"; }
                    },
                    MUL("*") {
                        @Override
                        public int apply(int a, int b) { return a * b; }
                        @Override
                        public string toString() { return "TIMES"; }
                    };

                    public string sym;

                    Op(string sym) {
                        this.sym = sym;
                    }

                    public abstract int apply(int a, int b);

                    public string describe() {
                        return "op(" + this.sym + ")";
                    }
                }

                enum Label {
                    PLAIN,
                    FANCY {
                        @Override
                        public string toString() { return "*FANCY*"; }
                    };

                    @Override
                    public string toString() {
                        return "[" + this.name() + "]";
                    }
                }

                int main() {
                    Op[] ops = Op.values();
                    printf(c"%d|%d|%d|%s|%s|%s|%s|%s|%s|%s\\n",
                            ops[0].apply(6, 2),
                            ops[1].apply(6, 2),
                            ops[2].apply(6, 2),
                            ops[0].describe().cString(),
                            ops[1].describe().cString(),
                            ops[0].toString().cString(),
                            ops[2].toString().cString(),
                            ops[2].name().cString(),
                            Label.PLAIN.toString().cString(),
                            Label.FANCY.toString().cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_variant_overrides");
        assertEquals(0, run.exitCode());
        assertEquals("8|4|12|op(+)|minus|ADD|TIMES|MUL|[PLAIN]|*FANCY*\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Interfaces on enums: zero-malloc boxing, per-variant interface impl, default methods, and unboxing")
    void enumInterfacesAndUnboxingE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Named {
                    string name();
                }

                sealed interface Command permits Action {
                    int execute(int x);
                    string banner() {
                        return "<" + this.execute(10).toString() + ">";
                    }
                }

                enum Action : ubyte implements Named, Command {
                    INC = 1 {
                        @Override
                        public int execute(int x) { return x + 1; }
                    },
                    DOUBLE = 5 {
                        @Override
                        public int execute(int x) { return x * 2; }
                        @Override
                        public string banner() { return "<<" + this.name() + ">>"; }
                    };
                }

                int main() {
                    Action a1 = Action.INC;
                    Action a2 = Action.DOUBLE;

                    Command c1 = a1;
                    Command c2 = a2;
                    Named n1 = a1;
                    Named n2 = (Named) c2;

                    // Unbox back from interface to enum value
                    Action back = (Action) c2;

                    printf(c"%d|%d|%s|%s|%s|%s|%s|%s|%d\\n",
                            a1.execute(4),
                            c2.execute(4),
                            a1.banner().cString(),
                            c1.banner().cString(),
                            a2.banner().cString(),
                            c2.banner().cString(),
                            n1.name().cString(),
                            n2.name().cString(),
                            (int) back.value());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_interfaces");
        assertEquals(0, run.exitCode());
        assertEquals("5|8|<11>|<11>|<<DOUBLE>>|<<DOUBLE>>|INC|DOUBLE|5\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Multi-module enum: cross-file data initialization, fields, variant overrides, interfaces, and switch")
    void multiModuleEnumE2E(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcDir = tempDir.resolve("src");
        writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
        writeFile(srcDir, "api/fmt.mar", """
                public interface Printable {
                    string toString();
                    string format() {
                        return "P[" + this.toString() + "]";
                    }
                }
                """);
        writeFile(srcDir, "domain/status.mar", """
                import api.fmt;

                public enum Status : ushort implements Printable {
                    OK("ok") = 200,
                    FAIL("fail") = 500 {
                        @Override
                        public string toString() { return "ERR-500"; }
                    };

                    public string msg;
                    Status(string msg) { this.msg = msg; }
                }
                """);
        Path entry = writeFile(srcDir, "app/main.mar", """
                import ffi.stdio;
                import api.fmt;
                import domain.status;

                int classify(Status s) {
                    switch (s) {
                        case OK -> return 1;
                        case Status.FAIL -> return 2;
                    }
                }

                int main() {
                    Status ok = Status.valueOf("OK");
                    Status fail = Status.FAIL;
                    Printable p1 = ok;
                    Printable p2 = fail;
                    Status unboxed = (Status) p2;

                    printf(c"%s|%s|%d|%d|%s|%s|%d|%d\\n",
                            ok.msg.cString(),
                            fail.msg.cString(),
                            (int) ok.value(),
                            fail.ordinal(),
                            p1.format().cString(),
                            p2.format().cString(),
                            classify(unboxed),
                            Status.values().intLength());
                    return 0;
                }
                """);

        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult res = compiler.buildExecutable(
                entry, srcDir, tempDir.resolve("enum_multi"), LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("ok|fail|200|1|P[OK]|P[ERR-500]|2|2\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("valueOf() traps cleanly on unknown variant name")
    void valueOfUnknownTraps(@TempDir Path tempDir) throws Exception {
        String src = """
                enum Color { RED, BLUE }
                int main() {
                    Color c = Color.valueOf("GREEN");
                    return c.ordinal();
                }
                """;
        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_bad_valueof", LlvmNativeBackend.OptLevel.O1);
        assertNotEquals(0, run.exitCode(), "Expected runtime abort on unknown enum valueOf");
    }

    @Test
    @DisplayName("Invalid interface unbox to wrong enum type traps cleanly")
    void invalidEnumUnboxTraps(@TempDir Path tempDir) throws Exception {
        String src = """
                interface Tag { string name(); }
                enum A implements Tag { X }
                enum B implements Tag { Y }

                int main() {
                    Tag t = A.X;
                    B bad = (B) t;
                    return bad.ordinal();
                }
                """;
        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "enum_bad_unbox", LlvmNativeBackend.OptLevel.O1);
        assertNotEquals(0, run.exitCode(), "Expected runtime abort on invalid enum unbox");
    }
}