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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GenericsEndToEndTest {

    private final ClangDriver clang = new ClangDriver();
    private final LlvmNativeBackend nativeBackend = new LlvmNativeBackend();

    private static String normalizeNewlines(String s) {
        return s.replace("\r\n", "\n");
    }

    private ClangDriver.ProcessResult compileAndRun(String source, Path tempDir, String name) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");
        List<Statement> stmts;
        try (Lexer lexer = new Lexer(source)) {
            stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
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
    @DisplayName("E2E: Generic struct, union, record, self-referential class, interface dispatch & inheritance")
    void genericTypesAndDispatchE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Container<T> {
                    T get();
                    int weight();
                }

                struct Pair<K, V> {
                    public K first;
                    public V second;
                    public Pair(K first, V second) {
                        this.first = first;
                        this.second = second;
                    }
                }

                record struct Entry<K, V> {
                    K key;
                    V value;
                }

                class Node<T> implements Container<T> {
                    public T val;
                    public Node<T> next;
                    public Node(T val, Node<T> next) {
                        this.val = val;
                        this.next = next;
                    }
                    @Override public T get() { return this.val; }
                    @Override public int weight() { return 1; }
                }

                class IntLeaf extends Node<int> {
                    public IntLeaf(int v, Node<int> next) { super(v, next); }
                    @Override public int weight() { return 10; }
                }

                int main() {
                    Pair<int, double> p = Pair<int, double>(7, 2.5);
                    Entry<string, int> e1 = Entry<string, int>("hp", 99);
                    Entry<string, int> e2 = Entry<string, int>("hp", 99);
                    int eq = e1 == e2 ? 1 : 0;

                    Node<int> n2 = new Node<int>(20, null);
                    Node<int> n1 = new IntLeaf(10, n2);
                    Container<int> c1 = n1;
                    Container<int> c2 = n2;

                    int sum = p.first + (int) (p.second * 2.0) + e1.value() + c1.get() + c1.next_sum_dummy();
                    printf(c"%d|%d|%d|%d|%d\\n",
                            p.first + (int)(p.second * 2.0),
                            e1.value(),
                            eq,
                            c1.get() + c2.get(),
                            c1.weight() + c2.weight());
                    return 0;
                }
                """;
        // Remove unused dummy line cleanly
        src = src.replace("int sum = p.first + (int) (p.second * 2.0) + e1.value() + c1.get() + c1.next_sum_dummy();\n", "");

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "gen_types");
        assertEquals(0, run.exitCode());
        assertEquals("12|99|1|30|11\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("E2E: Generic functions/methods, inference, T[n] stack arrays, diamond <> and PECS wildcards")
    void genericFunctionsDiamondAndWildcardsE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface Store<T> {
                    T read();
                }

                class Animal {
                    public int legs;
                    public Animal(int legs) { this.legs = legs; }
                }

                class Dog extends Animal {
                    public int barkLevel;
                    public Dog(int barkLevel) {
                        super(4);
                        this.barkLevel = barkLevel;
                    }
                }

                class Box<T> implements Store<T> {
                    public T item;
                    public Box(T item) { this.item = item; }

                    @Override public T read() { return this.item; }

                    public <R> R map(R(T)^ fn) {
                        return fn(this.item);
                    }

                    public static <U> Box<U> wrap(U value) {
                        return new Box<U>(value);
                    }
                }

                struct Pair<A, B> {
                    public A first;
                    public B second;
                    public Pair(A first, B second) {
                        this.first = first;
                        this.second = second;
                    }
                }

                <T> T bounce(T x) {
                    T[] tmp = T[2];
                    tmp[0] = x;
                    tmp[1] = x;
                    return tmp[1];
                }

                int doubleToScaledInt(double d) {
                    return (int) (d * 10.0);
                }

                int boxTag(Box<?> b) { return 1; }
                int sumLegs(Box<? extends Animal> b) { return b.item.legs; }
                void writeDog(Box<? super Dog> b, Dog d) { b.item = d; }

                int main() {
                    int i = bounce(42);
                    double d = bounce<double>(3.5);
                    var bAuto = new Box<>(100);
                    var pAuto = Pair<>(5, "ok");
                    Store<int> sDiamond = new Box<>(77);

                    Box<double> bd = Box<int>.wrap(2.5);
                    int mapped = bd.map(doubleToScaledInt); // 25

                    Box<Dog> bDog = new Box<>(new Dog(9));
                    Box<Animal> bAni = new Box<Animal>(new Animal(2));
                    writeDog(bAni, new Dog(3));

                    int wild = boxTag(bAuto) + sumLegs(bDog) + sumLegs(bAni); // 1 + 4 + 4 = 9

                    printf(c"%d|%d|%d|%d|%d|%d|%d\\n",
                            i, (int)(d * 2.0), bAuto.item, pAuto.first, sDiamond.read(), mapped, wild);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "gen_fn_wild_diamond");
        assertEquals(0, run.exitCode());
        assertEquals("42|7|100|5|77|25|9\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("E2E: Reified 'is List<int> list' and 'has' / 'has set Box<int> b' distinguish distinct specializations")
    void reifiedIsAndHasWithGenericsE2E(@TempDir Path tempDir) throws Exception {
        String src = """
                extern int printf(byte* fmt, object... args);

                interface List<T> {
                    T head();
                }

                class SingleList<T> implements List<T> {
                    public T elem;
                    public SingleList(T elem) { this.elem = elem; }
                    @Override public T head() { return this.elem; }
                }

                class Box<T> {
                    public T val;
                    public Box(T val) { this.val = val; }
                }

                class Entity {
                    public Box<int> scoreBox = new Box<int>(15);
                    public Box<string> nameBox = new Box<string>("hero");
                }

                int inspectList(object o) {
                    if (o is List<int> li) {
                        return li.head();
                    }
                    if (o is List<string> ls) {
                        return ls.head().intLength();
                    }
                    return -1;
                }

                int main() {
                    object o1 = new SingleList<int>(42);
                    object o2 = new SingleList<string>("hello");
                    object o3 = new Entity();

                    int r1 = inspectList(o1); // 42
                    int r2 = inspectList(o2); // 5
                    int r3 = inspectList(o3); // -1

                    int before = 0;
                    int after = 0;
                    int hasDoubleBox = (o3 has Box<double>) ? 1 : 0; // 0
                    if (o3 has set Box<int> b) {
                        before = b.val; // 15
                        o3.b = new Box<int>(88);
                    }
                    if (o3 has Box<int> b2) {
                        after = b2.val; // 88
                    }

                    printf(c"%d|%d|%d|%d|%d|%d\\n", r1, r2, r3, hasDoubleBox, before, after);
                    return 0;
                }
                """;

        ClangDriver.ProcessResult run = compileAndRun(src, tempDir, "gen_reified_is_has");
        assertEquals(0, run.exitCode());
        assertEquals("42|5|-1|0|15|88\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("E2E Multi-module: Diamond imports of generic types/functions deduplicate via linkonce_odr + comdat and preserve TypeInfo & static field identity")
    void multiModuleDiamondGenericsE2E(@TempDir Path tempDir) throws Exception {
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path libFile = tempDir.resolve("lib.mar");
        Path modAFile = tempDir.resolve("mod_a.mar");
        Path modBFile = tempDir.resolve("mod_b.mar");
        Path mainFile = tempDir.resolve("main.mar");

        Files.writeString(libFile, """
                public interface Getter<T> {
                    T get();
                }

                public class Box<T> implements Getter<T> {
                    public static int CREATED = 10;
                    public T value;
                    public Box(T value) {
                        this.value = value;
                        CREATED += 1;
                    }
                    @Override public T get() { return this.value; }
                    public <R> R apply(R(T)^ fn) { return fn(this.value); }
                }

                public <T> T pick_second(T a, T b) {
                    return b;
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(modAFile, """
                import lib;

                public object make_int_box_from_a(int v) {
                    return new Box<int>(pick_second(0, v));
                }

                public int read_count_a() {
                    return Box<int>.CREATED;
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(modBFile, """
                import lib;

                public int inspect_from_b(object o) {
                    if (o is Getter<int> g) {
                        return g.get() + 1;
                    }
                    return -1;
                }

                public Box<int> make_int_box_from_b(int v) {
                    return new Box<int>(pick_second(999, v));
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(mainFile, """
                import lib;
                import mod_a;
                import mod_b;

                extern int printf(byte* fmt, object... args);

                int triple(int x) { return x * 3; }

                int main() {
                    object fromA = make_int_box_from_a(20);
                    int viaB = inspect_from_b(fromA); // 21 (cross-module Getter<int> TypeInfo/IfaceId identity!)

                    int isBoxFromMain = 0;
                    if (fromA is Box<int> ba) {
                        isBoxFromMain = ba.apply(triple); // 60
                    }

                    Box<int> fromB = make_int_box_from_b(7);
                    int countShared = read_count_a(); // 10 + 1 (fromA) + 1 (fromB) = 12

                    printf(c"%d|%d|%d|%d\\n", viaB, isBoxFromMain, fromB.get(), countShared);
                    return 0;
                }
                """, StandardCharsets.UTF_8);

        Path exe = tempDir.resolve("multi_generics");
        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult res =
                compiler.buildExecutable(mainFile, tempDir, exe, LlvmNativeBackend.OptLevel.O0);
        assertTrue(res.succeeded(), () -> "Multi-module build failed:\n" + String.join("\n", res.errors()));

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("21|60|7|12\n", normalizeNewlines(run.output()));
    }

    @Test
    @DisplayName("E2E: Overridden generic method from interface resolves to concrete subclass without E3071")
    void overriddenGenericInterfaceMethodResolvesToSubclass(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path mainFile = tempDir.resolve("main.mar");
        Files.writeString(mainFile, """
                extern int printf(byte* fmt, object... args);

                interface Printer {
                    void emit(string text);

                    default <T> void emitAny(T value) {
                        emit("iface:\\{value}");
                    }
                }

                class CustomPrinter implements Printer {
                    public int calls;

                    public CustomPrinter() {
                        this.calls = 0;
                    }

                    @Override
                    public void emit(string text) {
                        this.calls++;
                        printf(c"%s|", text.cString());
                    }

                    @Override
                    public <T> void emitAny(T value) {
                        emit("cls:\\{value}");
                    }
                }

                int main() {
                    CustomPrinter p = new CustomPrinter();
                    p.emitAny(1);
                    p.emitAny(true);
                    p.emitAny("ok");
                    printf(c"%d\\n", p.calls);
                    return 0;
                }
                """, StandardCharsets.UTF_8);

        Path exe = tempDir.resolve("generic_override_iface");
        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.CompilationResult res =
                compiler.buildExecutable(mainFile, tempDir, exe, LlvmNativeBackend.OptLevel.O0);
        assertTrue(res.succeeded(), () -> "Build failed:\n" + String.join("\n", res.errors()));

        ClangDriver.ProcessResult run = clang.runExecutable(res.outputExecutable());
        assertEquals(0, run.exitCode());
        assertEquals("cls:1|cls:true|cls:ok|3\n", normalizeNewlines(run.output()));
    }
}
