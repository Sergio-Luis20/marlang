package com.mar.compiler.parser;

import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.*;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.TypeParameter;
import com.mar.compiler.ast.concrete.type.ParameterizedType;
import com.mar.compiler.ast.concrete.type.WildcardType;
import com.mar.compiler.lexer.Lexer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GenericParserTest {

    private static List<Statement> parse(String source) throws Exception {
        try (Lexer lexer = new Lexer(source)) {
            return new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
        }
    }

    @Test
    @DisplayName("Parses generic struct, union, class, interface with extends, multi-bounds, super, and F-bounded polymorphism")
    void parsesGenericTypeDeclarations() throws Exception {
        List<Statement> stmts = parse("""
                interface Comparable<T> {
                    int compareTo(T other);
                }

                interface Enum<T extends Enum<T>> extends Comparable<T> {}

                struct Pair<K, V> {
                    public K first;
                    public V second;
                }

                union Either<L, R> {
                    public L left;
                    public R right;
                }

                class Repository<T extends Animal & Comparable<T>, U super Dog> implements Iterable<T> {
                    public <R> R map(R(T)^ fn) {
                        return null;
                    }
                }
                """);

        InterfaceDeclarationStatement comp = assertInstanceOf(InterfaceDeclarationStatement.class, stmts.get(0));
        assertEquals(1, comp.typeParameters().size());
        assertEquals("T", comp.typeParameters().getFirst().name().lexeme());
        assertEquals(TypeParameter.BoundKind.NONE, comp.typeParameters().getFirst().boundKind());

        InterfaceDeclarationStatement enumIface = assertInstanceOf(InterfaceDeclarationStatement.class, stmts.get(1));
        assertEquals(1, enumIface.typeParameters().size());
        TypeParameter enumTp = enumIface.typeParameters().getFirst();
        assertEquals("T", enumTp.name().lexeme());
        assertEquals(TypeParameter.BoundKind.EXTENDS, enumTp.boundKind());
        assertEquals(1, enumTp.bounds().size());
        assertInstanceOf(ParameterizedType.class, enumTp.bounds().getFirst());

        StructDeclarationStatement pair = assertInstanceOf(StructDeclarationStatement.class, stmts.get(2));
        assertEquals(2, pair.typeParameters().size());

        UnionDeclarationStatement either = assertInstanceOf(UnionDeclarationStatement.class, stmts.get(3));
        assertEquals(2, either.typeParameters().size());

        ClassDeclarationStatement repo = assertInstanceOf(ClassDeclarationStatement.class, stmts.get(4));
        assertEquals(2, repo.typeParameters().size());
        TypeParameter tp0 = repo.typeParameters().get(0);
        assertEquals("T", tp0.name().lexeme());
        assertEquals(TypeParameter.BoundKind.EXTENDS, tp0.boundKind());
        assertEquals(2, tp0.bounds().size());
        TypeParameter tp1 = repo.typeParameters().get(1);
        assertEquals("U", tp1.name().lexeme());
        assertEquals(TypeParameter.BoundKind.SUPER, tp1.boundKind());
        assertEquals(1, tp1.bounds().size());

        FunctionDeclarationStatement mapFn = assertInstanceOf(FunctionDeclarationStatement.class, repo.members().getFirst());
        assertEquals(1, mapFn.typeParameters().size());
        assertEquals("R", mapFn.typeParameters().getFirst().name().lexeme());
    }

    @Test
    @DisplayName("Parses prefix generic free functions, wildcards (?, ? extends T, ? super T), nested >>, and diamond <>")
    void parsesGenericFunctionsWildcardsAndDiamond() throws Exception {
        List<Statement> stmts = parse("""
                public <T extends A, U super B> T doSomething(T t, List<U> list, List<?> any, Map<string, List<? extends Animal>> nested, Box<? super Dog> sink) {
                    var m = new HashMap<>();
                    var p = Pair<>(1, "ok");
                    var x = identity<List<Box<int>>>(null);
                    var y = obj.convert<string, List<int>>(x);
                    var z = Box<int>.create<double>(3.14);
                    var c = Box<int>.COUNT;
                    if (any is List<int> ints && p has Pair<int, string> pr) {
                        return t;
                    }
                    return t;
                }
                """);

        FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmts.getFirst());
        assertEquals(2, fn.typeParameters().size());
        assertEquals("doSomething", fn.name().lexeme());

        ParameterizedType anyList = assertInstanceOf(ParameterizedType.class, fn.parameters().get(2).type());
        WildcardType w0 = assertInstanceOf(WildcardType.class, anyList.parameterTypes().getFirst());
        assertEquals(WildcardType.BoundKind.UNBOUNDED, w0.boundKind());

        ParameterizedType nestedMap = assertInstanceOf(ParameterizedType.class, fn.parameters().get(3).type());
        ParameterizedType innerList = assertInstanceOf(ParameterizedType.class, nestedMap.parameterTypes().get(1));
        WildcardType w1 = assertInstanceOf(WildcardType.class, innerList.parameterTypes().getFirst());
        assertEquals(WildcardType.BoundKind.EXTENDS, w1.boundKind());
        assertEquals("Animal", w1.bound().simpleType().type().lexeme());

        ParameterizedType sinkBox = assertInstanceOf(ParameterizedType.class, fn.parameters().get(4).type());
        WildcardType w2 = assertInstanceOf(WildcardType.class, sinkBox.parameterTypes().getFirst());
        assertEquals(WildcardType.BoundKind.SUPER, w2.boundKind());
        assertEquals("Dog", w2.bound().simpleType().type().lexeme());

        List<Statement> body = fn.body().statements();

        // new HashMap<>()
        var mDecl = (VariableDeclarationStatement) body.get(0);
        NewObjectExpression newMap = assertInstanceOf(NewObjectExpression.class, mDecl.declarators().getFirst().initializer());
        ParameterizedType mapType = assertInstanceOf(ParameterizedType.class, newMap.targetType());
        assertTrue(mapType.isDiamond());

        // Pair<>(1, "ok")
        var pDecl = (VariableDeclarationStatement) body.get(1);
        CallExpression pairCall = assertInstanceOf(CallExpression.class, pDecl.declarators().getFirst().initializer());
        assertTrue(pairCall.diamond());
        assertTrue(pairCall.typeArguments().isEmpty());
        assertEquals(2, pairCall.arguments().size());

        // identity<List<Box<int>>>(null)
        var xDecl = (VariableDeclarationStatement) body.get(2);
        CallExpression idCall = assertInstanceOf(CallExpression.class, xDecl.declarators().getFirst().initializer());
        assertEquals(1, idCall.typeArguments().size());
        assertFalse(idCall.diamond());

        // obj.convert<string, List<int>>(x)
        var yDecl = (VariableDeclarationStatement) body.get(3);
        CallExpression convCall = assertInstanceOf(CallExpression.class, yDecl.declarators().getFirst().initializer());
        assertEquals(2, convCall.typeArguments().size());
        assertInstanceOf(MemberAccessExpression.class, convCall.callee());

        // Box<int>.create<double>(3.14)
        var zDecl = (VariableDeclarationStatement) body.get(4);
        CallExpression staticGenCall = assertInstanceOf(CallExpression.class, zDecl.declarators().getFirst().initializer());
        assertEquals(1, staticGenCall.typeArguments().size());
        MemberAccessExpression createMem = assertInstanceOf(MemberAccessExpression.class, staticGenCall.callee());
        assertEquals(1, createMem.objectTypeArguments().size());
        assertEquals("create", createMem.identifier().lexeme());

        // Box<int>.COUNT
        var cDecl = (VariableDeclarationStatement) body.get(5);
        MemberAccessExpression countMem = assertInstanceOf(MemberAccessExpression.class, cDecl.declarators().getFirst().initializer());
        assertEquals(1, countMem.objectTypeArguments().size());
        assertEquals("COUNT", countMem.identifier().lexeme());
    }

    @Test
    @DisplayName("Does not misparse relational '<' and '>' comparisons as generic type arguments")
    void preservesRelationalComparisons() throws Exception {
        List<Statement> stmts = parse("""
                void f(int a, int b, int c, int d) {
                    boolean r1 = a < b && c > d;
                    boolean r2 = foo(a < b, c > d);
                    int r3 = a < b ? 1 : 2;
                }
                """);
        FunctionDeclarationStatement fn = assertInstanceOf(FunctionDeclarationStatement.class, stmts.getFirst());
        List<Statement> body = fn.body().statements();

        var d1 = (VariableDeclarationStatement) body.get(0);
        assertInstanceOf(BinaryExpression.class, d1.declarators().getFirst().initializer());

        var d2 = (VariableDeclarationStatement) body.get(1);
        CallExpression fooCall = assertInstanceOf(CallExpression.class, d2.declarators().getFirst().initializer());
        assertEquals(2, fooCall.arguments().size());
        assertInstanceOf(BinaryExpression.class, fooCall.arguments().get(0));
        assertInstanceOf(BinaryExpression.class, fooCall.arguments().get(1));

        var d3 = (VariableDeclarationStatement) body.get(2);
        assertInstanceOf(TernaryExpression.class, d3.declarators().getFirst().initializer());
    }
}