package com.mar.compiler.codegen.llvm;

import com.mar.compiler.Token;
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

class OoEndToEndTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private ClangDriver.ProcessResult compileAndRun(String marSource, Path tempDir, String name) throws Exception {
        return compileAndRun(marSource, tempDir, name, LlvmNativeBackend.OptLevel.O2);
    }

    private ClangDriver.ProcessResult compileAndRun(
            String marSource,
            Path tempDir,
            String name,
            LlvmNativeBackend.OptLevel optLevel
    ) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        List<Statement> stmts;
        try (Lexer lexer = new Lexer(marSource)) {
            List<Token> tokens = lexer.getTokens();
            stmts = new Parser(tokens).parseStatements(t -> !t.isAtEnd());
        }

        SemanticModel model = new SemanticChecker().analyze(stmts);
        assertFalse(model.hasErrors(), () -> "Semantic errors: " + model.diagnostics().errors());

        String ir = new LlvmCodeGenerator(model).generate(stmts);
        String objExt = ClangDriver.isWindows() ? ".obj" : ".o";
        Path objFile = tempDir.resolve(name + objExt);
        Path exeFile = tempDir.resolve(name);

        nativeBackend.emitObjectFile(ir, objFile, optLevel);
        ClangDriver.ProcessResult link = clang.linkObjectFile(objFile, exeFile);
        assertTrue(link.succeeded(), () -> "clang link failed:\n" + link.output() + "\n--- IR ---\n" + ir);

        return clang.runExecutable(exeFile);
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
    @DisplayName("3-level class inheritance, field initializers, super(...) chaining, and virtual dispatch")
    void inheritanceConstructorsAndVirtualDispatch(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                abstract class Animal {
                    protected int legs = 4;
                    protected string name;

                    protected Animal(string name) {
                        this.name = name;
                    }

                    private string secretTag() {
                        return "A";
                    }

                    public string describe() {
                        return this.secretTag() + ":" + this.name + ":" + this.sound() + ":" + this.legs.toString();
                    }

                    public abstract string sound();
                }

                class Dog extends Animal {
                    int bonus = this.legs + 10;

                    public Dog(string name) {
                        super(name);
                    }

                    private string secretTag() {
                        return "D";
                    }

                    @Override
                    public string sound() {
                        return "woof";
                    }

                    @Override
                    public string describe() {
                        return super.describe() + "|bonus=" + this.bonus.toString() + "|priv=" + this.secretTag();
                    }
                }

                class Cat extends Animal {
                    public Cat(string name) {
                        super(name);
                    }

                    @Override
                    public string sound() {
                        return "meow";
                    }
                }

                class Puppy extends Dog {
                    int age;

                    public Puppy(string name, int age) {
                        super(name);
                        this.age = age;
                    }

                    @Override
                    public string sound() {
                        return "yip";
                    }
                }

                int main() {
                    Animal[] zoo = Animal[3];
                    zoo[0] = new Dog("Rex");
                    zoo[1] = new Cat("Mimi");
                    zoo[2] = new Puppy("Toby", 1);

                    for (int i = 0; i < zoo.intLength(); i++) {
                        printf(c"%s\\n", zoo[i].describe().cString());
                    }
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_inherit");
        assertEquals(0, run.exitCode());
        assertEquals(
                "A:Rex:woof:4|bonus=14|priv=D\n"
                        + "A:Mimi:meow:4\n"
                        + "A:Toby:yip:4|bonus=14|priv=D\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("Implicit default constructor chain runs ancestor field initializers and 0-arg super constructors")
    void implicitConstructorChainAndSuperField(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                class Root {
                    public int a = 10;
                }

                class Mid extends Root {
                    public int b = a + 5;
                    public Mid() {
                        a += 1;
                    }
                }

                class Leaf extends Mid {
                    public int c = a + b;
                    public int readSuperA() {
                        return super.a;
                    }
                }

                int main() {
                    Leaf leaf = new Leaf();
                    printf(c"%d|%d|%d|%d\\n", leaf.a, leaf.b, leaf.c, leaf.readSuperA());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_implicit_ctor");
        assertEquals(0, run.exitCode());
        assertEquals("11|15|26|11\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Interfaces, multiple interface inheritance, default methods, and struct/struct^ implementation")
    void interfacesDefaultMethodsAndStructBoxing(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Named {
                    static const int VERSION = 7;
                    string getName();
                    string bracketed() {
                        return "[" + this.getName() + "]";
                    }
                }

                interface Measurable {
                    int score();
                }

                interface Reportable extends Named, Measurable {
                    string report() {
                        return this.bracketed() + "=" + this.score().toString();
                    }
                }

                class Player implements Reportable {
                    string title;
                    int pts;

                    public Player(string title, int pts) {
                        this.title = title;
                        this.pts = pts;
                    }

                    @Override
                    public string getName() { return this.title; }

                    @Override
                    public int score() { return this.pts; }
                }

                class VipPlayer extends Player {
                    public VipPlayer(string title, int pts) {
                        super(title, pts);
                    }

                    @Override
                    public int score() { return super.score() * 2; }
                }

                struct Metric implements Reportable {
                    int value;

                    public Metric(int value) { this.value = value; }

                    @Override
                    public string getName() { return "M"; }

                    @Override
                    public int score() { return this.value; }
                }

                int main() {
                    Player p = new Player("Ana", 10);
                    VipPlayer vip = new VipPlayer("Bia", 15);
                    Metric stackM = Metric(42);
                    Metric^ heapM = new Metric(99);

                    Reportable r1 = p;
                    Reportable r2 = vip;
                    Reportable r3 = stackM;
                    Reportable r4 = heapM;

                    // Upcast sub-interface to both primary (Named) and secondary (Measurable) super-interfaces
                    Named n1 = r1;
                    Measurable m2 = r2;
                    Measurable m3 = r3;

                    // Unbox struct back from interface
                    Metric unboxed = (Metric) r3;

                    printf(c"%d|%s|%s|%s|%s|%s|%d|%d|%d|%s\\n",
                            Named.VERSION,
                            r1.report().cString(),
                            r2.report().cString(),
                            r3.report().cString(),
                            r4.report().cString(),
                            n1.bracketed().cString(),
                            m2.score(),
                            m3.score(),
                            unboxed.value,
                            stackM.report().cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_interfaces");
        assertEquals(0, run.exitCode());
        assertEquals(
                "7|[Ana]=10|[Bia]=30|[M]=42|[M]=99|[Ana]|30|42|42|[M]=42\n",
                normalizeNewlines(run.output())
        );
    }

    @Test
    @DisplayName("Covariant return types: Class->SubClass and Interface->Class thunks")
    void covariantReturnTypes(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Speaker {
                    string speak();
                }

                class Base {
                    public Base cloneSelf() { return new Base(); }
                    public Speaker makeSpeaker() { return null; }
                    public string tag() { return "Base"; }
                }

                class Bot extends Base implements Speaker {
                    int id;
                    public Bot(int id) { this.id = id; }

                    @Override
                    public Bot cloneSelf() { return new Bot(this.id + 1); }

                    @Override
                    public Bot makeSpeaker() { return new Bot(this.id * 10); }

                    @Override
                    public string tag() { return "Bot#" + this.id.toString(); }

                    @Override
                    public string speak() { return "beep-" + this.id.toString(); }
                }

                int main() {
                    Bot b = new Bot(3);
                    Base asBase = b;

                    Base c1 = asBase.cloneSelf();
                    Bot c2 = b.cloneSelf();
                    Speaker s1 = asBase.makeSpeaker();
                    Bot b2 = b.makeSpeaker();

                    printf(c"%s|%s|%s|%s\\n",
                            c1.tag().cString(),
                            c2.tag().cString(),
                            s1.speak().cString(),
                            b2.speak().cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_covariant");
        assertEquals(0, run.exitCode());
        assertEquals("Bot#4|Bot#4|beep-30|beep-30\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Dynamic casts (class, interface, object, null-safe), nullable ops, and custom equals/hashCode/toString")
    void dynamicCastsNullableOpsAndBuiltIns(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface A { int aVal(); }
                interface B { int bVal(); }

                class Node implements A, B {
                    public int id;
                    public Node next;

                    public Node(int id, Node next) {
                        this.id = id;
                        this.next = next;
                    }

                    @Override
                    public int aVal() { return this.id + 1; }

                    @Override
                    public int bVal() { return this.id + 2; }

                    @Override
                    public boolean equals(Node other) {
                        return this.id == other.id;
                    }

                    @Override
                    public long hashCode() {
                        return (long) this.id * 100;
                    }

                    @Override
                    public string toString() {
                        return "Node(" + this.id.toString() + ")";
                    }
                }

                int main() {
                    Node tail = new Node(20, null);
                    Node head = new Node(10, tail);
                    Node sameId = new Node(10, null);
                    Node nul = null;

                    // Safe nav, coalescing, non-null assertion, raw pointer 1-level auto-deref
                    Node nextViaSafe = head?.next;
                    Node nullNext = nul?.next;
                    Node picked = (nullNext ?? head)!!;
                    Node* rawPtr = &picked;
                    int viaPtr = rawPtr.id;

                    // Dynamic casts through object and cross-interface A -> B -> Node
                    object obj = head;
                    A asA = (A) obj;
                    B asB = (B) asA;
                    Node back = (Node) asB;

                    // Null-safe casts
                    A nullA = (A) nul;
                    B nullB = (B) nullA;
                    Node nullBack = (Node) nullB;

                    // Identity vs custom value equality, hashCode, toString
                    int eqVal = head == sameId ? 1 : 0;
                    int eqId = head === sameId ? 1 : 0;
                    int eqIfaceId = head === asA ? 1 : 0;
                    int nullChecks = (nullBack == null && nullA == null && nullB === null) ? 1 : 0;

                    printf(c"%d|%d|%d|%d|%d|%d|%d|%d|%d|%lld|%s|%s\\n",
                            nextViaSafe.id, viaPtr, asA.aVal(), asB.bVal(), back.id,
                            eqVal, eqId, eqIfaceId, nullChecks,
                            head.hashCode(), head.toString().cString(), nul.toString().cString());
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_casts_ops");
        assertEquals(0, run.exitCode());
        assertEquals("20|10|11|12|10|1|0|1|1|1000|Node(10)|null\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("Invalid runtime downcast traps cleanly with non-zero exit code")
    void invalidDowncastTraps(@TempDir Path tempDir) throws Exception {
        String src = """
                class Base {}
                class Left extends Base {}
                class Right extends Base {}

                int main() {
                    Base b = new Left();
                    Right r = (Right) b;
                    return r == null ? 0 : 1;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "oo_bad_cast", LlvmNativeBackend.OptLevel.O1);
        assertNotEquals(0, run.exitCode(), "Expected runtime abort on invalid downcast");
    }

    @Test
    @DisplayName("Multi-module OO project: cross-file inheritance, vtables, itables, default methods, and annotations")
    void multiModuleOoProject(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcDir = tempDir.resolve("src");
        writeFile(srcDir, "ffi/stdio.mar", "extern int printf(byte* fmt, object... args);");
        writeFile(srcDir, "meta/tags.mar", """
                public annotation Component {
                    string layer;
                    int priority = 1;
                }
                """);
        writeFile(srcDir, "domain/api.mar", """
                public interface Printable {
                    string label();
                    string banner() {
                        return "<" + this.label() + ">";
                    }
                }

                public abstract class Entity implements Printable {
                    protected int id = 100;
                    protected string kind;

                    protected Entity(string kind) {
                        this.kind = kind;
                    }

                    public abstract string title();

                    @Override
                    public string label() {
                        return this.kind + "#" + this.id.toString() + ":" + this.title();
                    }
                }
                """);
        writeFile(srcDir, "domain/impl.mar", """
                import meta.tags;
                import domain.api;

                @Component(layer = "domain")
                public class User extends Entity {
                    string name;

                    public User(string name, int extraId) {
                        super("User");
                        this.id += extraId;
                        this.name = name;
                    }

                    @Override
                    public string title() {
                        return this.name;
                    }
                }

                @Component(layer = "domain", priority = 2)
                public struct Badge implements Printable {
                    string code;

                    public Badge(string code) {
                        this.code = code;
                    }

                    @Override
                    public string label() {
                        return "Badge:" + this.code;
                    }
                }
                """);
        Path entry = writeFile(srcDir, "app/main.mar", """
                import ffi.stdio;
                import domain.api;
                import domain.impl;

                int main() {
                    Entity e = new User("Sergio", 7);
                    Printable p1 = e;
                    Badge b = Badge("PRO");
                    Printable p2 = b;

                    User back = (User) p1;
                    printf(c"%s|%s|%s\\n",
                            p1.banner().cString(),
                            p2.banner().cString(),
                            back.title().cString());
                    return 0;
                }
                """);

        MarProjectCompiler projectCompiler = new MarProjectCompiler();
        Path outExe = tempDir.resolve("oo_multi_app");
        MarProjectCompiler.CompilationResult res = projectCompiler.buildExecutable(
                entry, srcDir, outExe, LlvmNativeBackend.OptLevel.O2
        );
        assertTrue(res.succeeded(), () -> "Build failed: " + res.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("<User#107:Sergio>|<Badge:PRO>|Sergio\n", normalizeNewlines(run.output()));
    }
}