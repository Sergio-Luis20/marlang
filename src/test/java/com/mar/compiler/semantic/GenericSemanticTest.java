package com.mar.compiler.semantic;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.model.SemanticModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GenericSemanticTest {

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
    @DisplayName("Generic Types, Inheritance, Records, Self-Recursion & Bounds")
    class GenericTypesAndBoundsTests {

        @Test
        @DisplayName("Monomorphizes generic struct, union, class, interface, record, inheritance, and self-referential Node<T>")
        void validGenericTypesAndInheritance() throws Exception {
            SemanticModel model = analyze("""
                    interface Comparable<T> {
                        int compareTo(T other);
                    }

                    interface List<T> {
                        T get(int index);
                        int size();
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

                    union Either<L, R> {
                        public L left;
                        public R right;
                    }

                    class Node<T> {
                        public T value;
                        public Node<T> next;
                        public Node(T value, Node<T> next) {
                            this.value = value;
                            this.next = next;
                        }
                    }

                    class ArrayList<T> implements List<T> {
                        private T item;
                        public ArrayList(T item) { this.item = item; }
                        @Override public T get(int index) { return this.item; }
                        @Override public int size() { return 1; }
                    }

                    class IntBox extends Node<int> {
                        public IntBox(int v) { super(v, null); }
                    }

                    int test() {
                        Pair<int, string> p = Pair<int, string>(10, "hi");
                        Entry<string, double> e = Entry<string, double>("pi", 3.14);
                        Node<int> n = new Node<int>(42, null);
                        List<int> list = new ArrayList<int>(99);
                        IntBox ib = new IntBox(7);
                        Either<int, double> ev = Either<int, double>();
                        ev.left = p.first + n.value + list.get(0) + ib.value + (int) e.value();
                        return ev.left;
                    }
                    """);
            assertNoErrors(model);
            assertTrue(model.typeSpecializations().size() >= 6);
        }

        @Test
        @DisplayName("Validates upper bounds ('extends A & B'), lower bounds ('super Sub'), and F-bounded polymorphism")
        void validatesBoundsAndFBounded() throws Exception {
            assertNoErrors(analyze("""
                    interface Named {
                        string label();
                    }

                    interface Comparable<T> {
                        int compareTo(T other);
                    }

                    class Animal implements Named {
                        @Override public string label() { return "animal"; }
                    }

                    class Dog extends Animal implements Comparable<Dog> {
                        @Override public int compareTo(Dog other) { return 0; }
                    }

                    class Kennel<T extends Animal & Comparable<T>> {
                        public T pet;
                        public Kennel(T pet) { this.pet = pet; }
                    }

                    class Sink<U super Dog> {
                        public void accept(U item) {}
                    }

                    void ok() {
                        Kennel<Dog> k = new Kennel<Dog>(new Dog());
                        Sink<Animal> s1 = new Sink<Animal>();
                        Sink<Dog> s2 = new Sink<Dog>();
                        Sink<object> s3 = new Sink<object>();
                        s1.accept(k.pet);
                        s2.accept(k.pet);
                        s3.accept(k.pet);
                    }
                    """));

            // Violating upper bound -> E1013
            assertHasError(analyze("""
                    class Animal {}
                    class Box<T extends Animal> { public T v; }
                    void bad() { Box<int> b = new Box<int>(); }
                    """), "E1013");

            // Violating second intersection bound (&) -> E1013
            assertHasError(analyze("""
                    interface A {}
                    interface B {}
                    class OnlyA implements A {}
                    class Holder<T extends A & B> {}
                    void bad() { Holder<OnlyA> h = new Holder<OnlyA>(); }
                    """), "E1013");

            // Violating lower bound (super Dog) with Cat -> E1014
            assertHasError(analyze("""
                    class Animal {}
                    class Dog extends Animal {}
                    class Cat extends Animal {}
                    class Sink<U super Dog> {}
                    void bad() { Sink<Cat> s = new Sink<Cat>(); }
                    """), "E1014");
        }

        @Test
        @DisplayName("Detects cyclic value inclusion through generic structs (E2034) and rejects void/wrong arity/non-generic args")
        void rejectsInvalidGenericTypeInstantiations() throws Exception {
            // Direct self-referential value struct -> E2034
            assertHasError(analyze("""
                    struct Bad<T> { public Bad<T> self; }
                    void f() { Bad<int> b = Bad<int>(); }
                    """), "E2033");

            // Mutual value cycle through generics -> E2034
            assertHasError(analyze("""
                    struct A<T> { public B<T> b; }
                    struct B<T> { public A<T> a; }
                    void f() { A<int> a = A<int>(); }
                    """), "E2033");

            // Wrong arity -> E1010
            assertHasError(analyze("""
                    struct Box<T> { public T v; }
                    void f() { Box<int, int> b = Box<int, int>(); }
                    """), "E1010");

            // Missing type arguments -> E1010
            assertHasError(analyze("""
                    struct Box<T> { public T v; }
                    void f() { Box b = null; }
                    """), "E1010");

            // void as type argument -> E1012
            assertHasError(analyze("""
                    struct Box<T> { public T v; }
                    void f() { Box<void> b = Box<void>(); }
                    """), "E1012");

            // Wildcard outside function/method parameters -> E1011
            assertHasError(analyze("""
                    class Box<T> { public T v; }
                    void f() { Box<?> b = null; }
                    """), "E1011");

            // Duplicate type parameter name -> E1017
            assertHasError(analyze("class Dup<T, T> {}"), "E1017");
        }
    }

    @Nested
    @DisplayName("Generic Functions, Methods, Wildcards, Diamond <>, 'is' and 'has'")
    class GenericFunctionsWildcardsDiamondTests {

        @Test
        @DisplayName("Supports prefix generic functions/methods, inference, explicit type args, static generic members, and T[n]")
        void genericFunctionsMethodsAndInference() throws Exception {
            assertNoErrors(analyze("""
                    class Box<T> {
                        public static int COUNT = 0;
                        public T value;
                        public Box(T value) { this.value = value; }

                        public <R> R map(R(T)^ fn) {
                            return fn(this.value);
                        }

                        public static <U> Box<U> of(U v) {
                            return new Box<U>(v);
                        }
                    }

                    <T> T identity(T x) {
                        T[] buf = T[4];
                        buf[0] = x;
                        return buf[0];
                    }

                    int toInt(double d) { return (int) d; }

                    int test() {
                        int a = identity(42);
                        double b = identity<double>(3.5);
                        Box<double> bd = Box<int>.of(2.5);
                        int mapped = bd.map(toInt);
                        int cnt = Box<int>.COUNT;
                        return a + (int) b + mapped + cnt;
                    }
                    """));
        }

        @Test
        @DisplayName("Supports diamond inference in 'new Box<>()', 'Map<string, int> m = new HashMap<>()', and 'Pair<>(1, \"a\")'")
        void diamondInferenceTests() throws Exception {
            assertNoErrors(analyze("""
                    interface Map<K, V> {
                        V get(K key);
                    }

                    class HashMap<K, V> implements Map<K, V> {
                        public HashMap() {}
                        @Override public V get(K key) { return null; }
                    }

                    struct Pair<A, B> {
                        public A first;
                        public B second;
                        public Pair(A first, B second) {
                            this.first = first;
                            this.second = second;
                        }
                    }

                    class Box<T> {
                        public T v;
                        public Box(T v) { this.v = v; }
                    }

                    void ok() {
                        Map<string, Box<int>> m = new HashMap<>();
                        var b = new Box<>(123);
                        var p = Pair<>(1, "hello");
                        int sum = b.v + p.first;
                        Box<int> got = m.get(p.second);
                    }
                    """));

            // Cannot infer diamond without context or args -> E1016
            assertHasError(analyze("""
                    class HashMap<K, V> { public HashMap() {} }
                    void bad() { var m = new HashMap<>(); }
                    """), "E1016");
        }

        @Test
        @DisplayName("Desugars wildcards (?, ? extends T, ? super T) in function and method parameters with PECS bound checks")
        void wildcardParametersTests() throws Exception {
            assertNoErrors(analyze("""
                    class Animal { public int legs = 4; }
                    class Dog extends Animal {}
                    class Box<T> {
                        public T item;
                        public Box(T item) { this.item = item; }
                    }

                    int countAny(Box<?> b) { return 1; }
                    int readLegs(Box<? extends Animal> b) { return b.item.legs; }
                    void putDog(Box<? super Dog> b, Dog d) { b.item = d; }

                    int test() {
                        Box<int> bi = new Box<int>(5);
                        Box<Dog> bd = new Box<Dog>(new Dog());
                        Box<Animal> ba = new Box<Animal>(new Animal());
                        putDog(ba, new Dog());
                        putDog(bd, new Dog());
                        return countAny(bi) + readLegs(bd) + readLegs(ba);
                    }
                    """));

            // Passing Box<int> to Box<? extends Animal> violates upper bound -> E1013
            assertHasError(analyze("""
                    class Animal {}
                    class Box<T> { public T item; }
                    void read(Box<? extends Animal> b) {}
                    void bad() { read(new Box<int>()); }
                    """), "E1013");

            // Passing Box<Cat> to Box<? super Dog> violates lower bound -> E1014
            assertHasError(analyze("""
                    class Animal {}
                    class Dog extends Animal {}
                    class Cat extends Animal {}
                    class Box<T> { public T item; }
                    void put(Box<? super Dog> b) {}
                    void bad() { put(new Box<Cat>()); }
                    """), "E1014");
        }

        @Test
        @DisplayName("Supports reified generic checks with 'is List<int> list' and 'has' / 'has set Box<int> b'")
        void reifiedIsAndHasWithGenerics() throws Exception {
            assertNoErrors(analyze("""
                    interface List<T> {
                        T first();
                    }

                    class ArrayList<T> implements List<T> {
                        public T head;
                        public ArrayList(T head) { this.head = head; }
                        @Override public T first() { return this.head; }
                    }

                    class Box<T> {
                        public T val;
                        public Box(T val) { this.val = val; }
                    }

                    class Holder {
                        public Box<int> box = new Box<int>(10);
                    }

                    int test(object o) {
                        int acc = 0;
                        if (o is List<int> list) {
                            acc += list.first();
                        }
                        if (o has set Box<int> b) {
                            acc += b.val;
                            o.b = new Box<int>(99);
                        }
                        return acc;
                    }
                    """));
        }
    }
}