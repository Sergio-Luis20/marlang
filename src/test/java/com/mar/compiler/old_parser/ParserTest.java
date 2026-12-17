package com.mar.compiler.old_parser;

import com.mar.compiler.parser.SyntaxException;
import com.mar.compiler.TokenType;
import com.mar.compiler.old_ast.*;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.lexer.LexicalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class ParserTest {

    private CompilationUnit parseCode(String source) throws LexicalException, SyntaxException {
        Lexer lexer = new Lexer(source);
        Parser parser = new Parser(lexer.getTokens());
        return parser.parseCompilationUnit();
    }

    @Test
    @DisplayName("Missing semicolon should throw syntax exception")
    void test1() {
        String invalidCode = "void main() { int x = 10 }";

        SyntaxException ex = assertThrows(SyntaxException.class, () -> parseCode(invalidCode));

        assertTrue(ex.getMessage().contains("Expected ';'"));
    }

    @Test
    @DisplayName("Sizeof expression parsing")
    void test2() throws LexicalException, SyntaxException {
        String code = "void main() { int x = sizeof(int); }";
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varX = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        assertInstanceOf(SizeofExpression.class, varX.declarators().getFirst().initializer());
        SizeofExpression sizeofExpr = (SizeofExpression) varX.declarators().getFirst().initializer();

        BaseType baseType = (BaseType) sizeofExpr.targetType();
        assertEquals(TokenType.KW_INT, baseType.typeName().type());
    }

    @Test
    @DisplayName("Pattern matching parsing")
    void test3() throws LexicalException, SyntaxException {
        String code = "void main() { if (obj is Nodo* meuNodo) {} }";
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        IfStatement ifStmt = (IfStatement) mainFunc.body().statements().getFirst();

        assertInstanceOf(IsExpression.class, ifStmt.condition());
        IsExpression isExpr = (IsExpression) ifStmt.condition();

        PointerType pointerType = (PointerType) isExpr.type();
        assertEquals(1, pointerType.pointerLevel());
        assertEquals("Nodo", ((BaseType) pointerType.baseType()).typeName().lexeme());
        assertTrue(isExpr.hasVariable());
        assertEquals("meuNodo", isExpr.matchedVariable().lexeme());
    }

    @Test
    @DisplayName("Operator precedence")
    void test4() throws LexicalException, SyntaxException {
        String code = "void main() { int resultado = a * b + c; }";
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varResult = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        BinaryExpression rootExpr = (BinaryExpression) varResult.declarators().getFirst().initializer();

        assertEquals(TokenType.PLUS, rootExpr.operator().type());

        BinaryExpression leftChild = (BinaryExpression) rootExpr.left();
        assertEquals(TokenType.STAR, leftChild.operator().type());
    }

    @Test
    @DisplayName("Switch expression parsing with arrows and multiple case values")
    void test5() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            int resultado = switch(a) {
                case 1, 2, 3 -> 10;
                case 4 -> 20;
                default -> 0;
            };
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varResult = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        assertInstanceOf(SwitchExpression.class, varResult.declarators().getFirst().initializer());
        SwitchExpression switchExpr = (SwitchExpression) varResult.declarators().getFirst().initializer();

        var firstCase = switchExpr.cases().getFirst();
        assertEquals(3, firstCase.expressions().size());
        assertTrue(firstCase.isArrow());

        var defaultCase = switchExpr.cases().getLast();
        assertTrue(defaultCase.expressions().isEmpty());
    }

    @Test
    @DisplayName("While loop with labels, break, and continue")
    void test6() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            mainLoop:
            while (a < 100) {
                if (a == 50) {
                    continue mainLoop;
                }
                break;
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        WhileStatement whileStmt = (WhileStatement) mainFunc.body().statements().getFirst();

        assertNotNull(whileStmt.label());
        assertEquals("mainLoop", whileStmt.label().lexeme());

        BlockStatement whileBody = (BlockStatement) whileStmt.body();
        IfStatement ifStmt = (IfStatement) whileBody.statements().getFirst();
        BlockStatement ifBody = (BlockStatement) ifStmt.thenBranch();

        ContinueStatement continueStmt = (ContinueStatement) ifBody.statements().getFirst();
        assertNotNull(continueStmt.label());
        assertEquals("mainLoop", continueStmt.label().lexeme());

        BreakStatement breakStmt = (BreakStatement) whileBody.statements().get(1);
        assertNull(breakStmt.label());
    }

    @Test
    @DisplayName("Stack array declaration")
    void test7() throws LexicalException, SyntaxException {
        String code = "void main() { int[] arrayStack = int[5]; }";
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varDecl = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        assertInstanceOf(ArrayType.class, varDecl.type());
        ArrayType arrayType = (ArrayType) varDecl.type();
        BaseType baseType = (BaseType) arrayType.elementType();

        assertEquals(TokenType.KW_INT, baseType.typeName().type());
    }

    @Test
    @DisplayName("Annotation parsing with named arguments")
    void test8() throws LexicalException, SyntaxException {
        String code = """
        @Foo(x = "a", y = 8)
        class Nodo {}
        """;
        CompilationUnit unit = parseCode(code);

        ClassDeclarationStatement classDecl = (ClassDeclarationStatement) unit.declarations().getFirst();

        assertFalse(classDecl.annotations().isEmpty());
        Annotation annotation = classDecl.annotations().getFirst();
        assertEquals("Foo", annotation.name().lexeme());

        assertEquals(2, annotation.arguments().size());

        AnnotationArgument firstArg = annotation.arguments().get(0);
        assertEquals("x", firstArg.name().lexeme());

        AnnotationArgument secondArg = annotation.arguments().get(1);
        assertEquals("y", secondArg.name().lexeme());
    }

    // --- NOVOS TESTES PARA COBERTURA MÁXIMA ---

    @Test
    @DisplayName("Complex lookahead validation for complex types with annotations")
    void test9() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            @ReadOnly @NotNull Map<int, Nodo**> localMap = getMap();
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        Statement firstStmt = mainFunc.body().statements().getFirst();

        // Garante que o isTypeSpecifier decifrou corretamente como uma declaração de variável
        assertInstanceOf(VariableDeclarationStatement.class, firstStmt);
        VariableDeclarationStatement varDecl = (VariableDeclarationStatement) firstStmt;
        assertEquals("localMap", varDecl.declarators().getFirst().name().lexeme());
    }

    @Test
    @DisplayName("Try-with-resources and advanced catch block annotations parsing")
    void test10() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            try (File res = open()) {
                res.read();
            } catch (@Severe @Logged Exception e) {
                panic();
            } finally {
                cleanup();
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        TryStatement tryStmt = (TryStatement) mainFunc.body().statements().getFirst();

        // Valida recursos (Resources)
        assertEquals(1, tryStmt.resources().size());
        VariableDeclarationStatement resource = (VariableDeclarationStatement) tryStmt.resources().getFirst();
        assertEquals("res", resource.declarators().getFirst().name().lexeme());

        // Valida Cláusulas de Catch e Anotações em Parâmetros
        assertEquals(1, tryStmt.catchClauses().size());
        CatchClause catchClause = tryStmt.catchClauses().getFirst();
        assertEquals("e", catchClause.parameter().name().lexeme());

        // Verifica se capturou as 2 anotações do parâmetro do catch
        assertEquals(2, catchClause.parameter().annotations().size());
        assertEquals("Severe", catchClause.parameter().annotations().get(0).name().lexeme());
        assertEquals("Logged", catchClause.parameter().annotations().get(1).name().lexeme());

        // Valida bloco Finally
        assertNotNull(tryStmt.finallyBlock());
        assertFalse(tryStmt.finallyBlock().statements().isEmpty());
    }

    @Test
    @DisplayName("Traditional switch statement with fallthrough and colons")
    void test11() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            switch (estado) {
                case 1:
                case 2:
                    process();
                    break;
                default:
                    close();
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        SwitchStatement switchStmt = (SwitchStatement) mainFunc.body().statements().getFirst();

        // There must be 3 branches in traditional Switch statement collected by parseSwitchBranches
        List<SwitchCaseBranch> branches = switchStmt.cases();
        assertEquals(3, branches.size());

        // First branch: case 1: (empty / fallthrough)
        assertFalse(branches.getFirst().isArrow());
        assertEquals(1, branches.getFirst().expressions().size());
        assertInstanceOf(SwitchNoBlockBody.class, branches.getFirst().body());
        SwitchNoBlockBody body1 = (SwitchNoBlockBody) branches.getFirst().body();
        assertTrue(body1.body().isEmpty());

        // Second branch: case 2: (has statements)
        assertInstanceOf(SwitchNoBlockBody.class, branches.get(1).body());
        SwitchNoBlockBody body2 = (SwitchNoBlockBody) branches.get(1).body();
        assertEquals(2, body2.body().size()); // process(); and break;
        assertInstanceOf(BreakStatement.class, body2.body().get(1));

        // Third branch: default:
        assertEquals(TokenType.KW_DEFAULT, branches.get(2).branchType().type());
        assertTrue(branches.get(2).expressions().isEmpty());
    }

    @Test
    @DisplayName("For loop with multiple complex inline initializers")
    void test12() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            for (x = 0, y = 10; x < y; x++, y--) {
                print(x);
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        ForStatement forStmt = (ForStatement) mainFunc.body().statements().getFirst();

        // Testa inicializadores separados por vírgula (quando não é Type Specifier)
        assertEquals(2, forStmt.initializers().size());

        // Testa atualizações (updates) pós-iteração
        assertEquals(2, forStmt.updates().size());
        assertNotNull(forStmt.condition());
    }

    @Test
    @DisplayName("Synchronized statement parsing block layout")
    void test13() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            synchronized(this.mutador) {
                executarCritico();
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        SynchronizedStatement syncStmt = (SynchronizedStatement) mainFunc.body().statements().getFirst();

        assertNotNull(syncStmt.lockExpression());
        assertNotNull(syncStmt.body());
        assertEquals(1, syncStmt.body().statements().size());
    }

    @Test
    @DisplayName("Do-while loop trailing semicolon structure tracking")
    void test14() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            do {
                incrementar();
            } while (ativo);
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        DoWhileStatement doWhile = (DoWhileStatement) mainFunc.body().statements().getFirst();

        assertNotNull(doWhile.body());
        assertNotNull(doWhile.condition());
    }

    // --- TESTES DE ESTRUTURAS EXÓTICAS E GENERICS ---

    @Test
    @DisplayName("Exotic For loop with multi-variable declaration, complex condition and custom updates")
    void test15() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            for (int i = foo(), j = -5; i < j && (j < 3 || i % 9 == 4); --i, j *= getSomeNumber(8)) {
                doSomething();
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        ForStatement forStmt = (ForStatement) mainFunc.body().statements().getFirst();

        // Como o 'isTypeSpecifier()' detecta 'int', ele delega para variableDeclaration()
        assertEquals(1, forStmt.initializers().size());
        assertInstanceOf(VariableDeclarationStatement.class, forStmt.initializers().getFirst());

        // Valida que a condição complexa foi unificada em uma árvore de expressões binárias
        assertInstanceOf(BinaryExpression.class, forStmt.condition());

        // Duas atualizações na calda: --i e j *= ...
        assertEquals(2, forStmt.updates().size());
        assertInstanceOf(UnaryExpression.class, forStmt.updates().get(0)); // --i
        assertInstanceOf(AssignmentExpression.class, forStmt.updates().get(1)); // j *= ...
    }

    @Test
    @DisplayName("Advanced Generics with wildcards, bounds, and nested diamond operators")
    void test16() throws LexicalException, SyntaxException {
        String code = """
        public class DataManager<T extends Serializable, K super Map<string, ? extends List<T>>> {
            private KeyValuePair<K, ? super T>** pointerToBuffer;
        }
        """;
        CompilationUnit unit = parseCode(code);

        IO.println(unit);

        ClassDeclarationStatement classDecl = (ClassDeclarationStatement) unit.declarations().getFirst();
        GenericType type = (GenericType) classDecl.type();
        BaseType baseType = (BaseType) type.type();
        assertEquals("DataManager", baseType.typeName().lexeme());

        // Valida o campo de ponteiro genérico duplo interno
        VariableDeclarationStatement field = (VariableDeclarationStatement) classDecl.members().getFirst();
        assertEquals("pointerToBuffer", field.declarators().getFirst().name().lexeme());

        // O tipo deve conter a representação textual ou estrutural correta com os asteriscos
        PointerType pointerType = (PointerType) field.type();
        assertEquals(2, pointerType.pointerLevel());
    }

    // --- TESTES DE DECLARAÇÕES E MODIFICADORES ---

    @Test
    @DisplayName("Interface declaration with complex modifiers and nested annotations")
    void test17() throws LexicalException, SyntaxException {
        String code = """
        @ThreadSafe
        public abstract interface Repository<T> {
            @ReadOnly
            public abstract T findById(int id);
        }
        """;
        CompilationUnit unit = parseCode(code);

        InterfaceDeclarationStatement interfaceDecl = (InterfaceDeclarationStatement) unit.declarations().getFirst();
        GenericType type = (GenericType) interfaceDecl.type();
        BaseType baseType = (BaseType) type.type();
        assertEquals("Repository", baseType.typeName().lexeme());
        assertEquals("ThreadSafe", interfaceDecl.annotations().getFirst().name().lexeme());

        // Valida assinaturas de métodos dentro da interface
        MethodDeclarationStatement method = (MethodDeclarationStatement) interfaceDecl.members().getFirst();
        assertEquals("findById", method.name().lexeme());
        assertEquals("ReadOnly", method.annotations().getFirst().name().lexeme());
    }

    @Test
    @DisplayName("Enum declaration with custom fields, constructors, and annotations")
    void test18() throws LexicalException, SyntaxException {
        String code = """
        enum Status {
            @Deprecated PENDING(1),
            RUNNING(2),
            SUCCESS(3);

            private const int code;
            private Status(int code) {
                this.code = code;
            }
        }
        """;
        CompilationUnit unit = parseCode(code);

        EnumDeclarationStatement enumDecl = (EnumDeclarationStatement) unit.declarations().getFirst();
        BaseType baseType = (BaseType) enumDecl.type();
        assertEquals("Status", baseType.typeName().lexeme());

        // Verifica as constantes do Enum
        assertEquals(3, enumDecl.constants().size());
        assertEquals("PENDING", enumDecl.constants().getFirst().name().lexeme());
        assertFalse(enumDecl.constants().getFirst().annotations().isEmpty());

        // Verifica os membros internos do corpo do enum (campo e construtor)
        assertEquals(2, enumDecl.members().size());
    }

    @Test
    @DisplayName("Annotation definition declaration using assignment operator for defaults")
    void test19() throws LexicalException, SyntaxException {
        String code = """
        @Target("METHOD")
        annotation WebRoute {
            string path;
            int timeout = 5000;
        }
        """;
        CompilationUnit unit = parseCode(code);

        assertInstanceOf(AnnotationDeclarationStatement.class, unit.declarations().getFirst());
        AnnotationDeclarationStatement annDef = (AnnotationDeclarationStatement) unit.declarations().getFirst();
        assertEquals("WebRoute", annDef.name().lexeme());

        assertEquals(2, annDef.fields().size());

        VariableDeclarationStatement pathField = annDef.fields().getFirst();
        assertEquals("path", pathField.declarators().getFirst().name().lexeme());
        assertNull(pathField.declarators().getFirst().initializer());

        VariableDeclarationStatement timeoutField = annDef.fields().get(1);
        assertEquals("timeout", timeoutField.declarators().getFirst().name().lexeme());

        assertNotNull(timeoutField.declarators().getFirst().initializer());
        assertInstanceOf(LiteralExpression.class, timeoutField.declarators().getFirst().initializer());

        LiteralExpression defaultVal = (LiteralExpression) timeoutField.declarators().getFirst().initializer();
        assertEquals("5000", defaultVal.token().lexeme());
    }

    @Test
    @DisplayName("Low-level Struct and Union definitions with varied members")
    void test20() throws LexicalException, SyntaxException {
        String code = """
        public struct Vector3 {
            public float x;
            public float y;
            public float z;
        }

        private union DataPayload {
            int integerData;
            char[] rawBytes = char[4];
            void* customPointer;
        }
        """;
        CompilationUnit unit = parseCode(code);

        // 1. Valida Struct
        StructDeclarationStatement structDecl = (StructDeclarationStatement) unit.declarations().getFirst();
        BaseType structBaseType = (BaseType) structDecl.type();
        assertEquals("Vector3", structBaseType.typeName().lexeme());
        assertEquals(3, structDecl.members().size());

        // 2. Valida Union
        UnionDeclarationStatement unionDecl = (UnionDeclarationStatement) unit.declarations().get(1);
        BaseType unionBaseType = (BaseType) unionDecl.type();
        assertEquals("DataPayload", unionBaseType.typeName().lexeme());
        assertEquals(3, unionDecl.members().size());

        // Garante que o segundo membro da union foi transformado em ArrayType pelo modificador pós-fixado C-style
        VariableDeclarationStatement arrayField = (VariableDeclarationStatement) unionDecl.members().get(1);
        assertInstanceOf(ArrayType.class, arrayField.type());
    }

    // --- NOVOS TESTES DE EXPRESSÕES COMPLEXAS E ERROS ---

    @Test
    @DisplayName("Complex pointer arithmetic and dereferencing precedence")
    void test21() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            int value = *(ptr + index).field[2];
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varDecl = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        Expression initializer = varDecl.declarators().getFirst().initializer();
        assertNotNull(initializer);

        // 1. O nó raiz da inicialização DEVE ser a derreferenciação (UnaryExpression com o token '*')
        assertInstanceOf(UnaryExpression.class, initializer);
        UnaryExpression derefExpr = (UnaryExpression) initializer;
        assertEquals(TokenType.STAR, derefExpr.operator().type());

        // 2. O operando do '*' deve ser a indexação de array '[2]' (IndexExpression)
        assertInstanceOf(IndexExpression.class, derefExpr.expression());
        IndexExpression indexExpr = (IndexExpression) derefExpr.expression();

        // Valida o índice dentro de '[2]'
        assertInstanceOf(LiteralExpression.class, indexExpr.index());
        assertEquals("2", ((LiteralExpression) indexExpr.index()).token().lexeme());

        // 3. A base da indexação deve ser o acesso ao membro '.field' (MemberAccessExpression)
        assertInstanceOf(MemberAccessExpression.class, indexExpr.expression());
        MemberAccessExpression memberExpr = (MemberAccessExpression) indexExpr.expression();
        assertEquals("field", memberExpr.name().lexeme());

        // 4. A base do membro deve ser o agrupamento '(ptr + index)' (GroupExpression)
        assertInstanceOf(GroupExpression.class, memberExpr.expression());
        GroupExpression groupExpr = (GroupExpression) memberExpr.expression();

        // 5. Dentro do agrupamento, deve haver a operação binária '+' (BinaryExpression)
        assertInstanceOf(BinaryExpression.class, groupExpr.expression());
        BinaryExpression binExpr = (BinaryExpression) groupExpr.expression();
        assertEquals(TokenType.PLUS, binExpr.operator().type());
        assertEquals("ptr", ((IdentifierExpression) binExpr.left()).variable().lexeme());
        assertEquals("index", ((IdentifierExpression) binExpr.right()).variable().lexeme());
    }

    @Test
    @DisplayName("Chained method calls and fluent API syntax patterns")
    void test22() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            builder.setStage(1).setPayload(obj).build();
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        ExpressionStatement exprStmt = (ExpressionStatement) mainFunc.body().statements().getFirst();

        // Deve mapear como chamadas consecutivas (CallExpression ou semelhante)
        assertInstanceOf(Expression.class, exprStmt.expression());
    }

    @Test
    @DisplayName("Ternary operator nested inside short-circuit binary operators")
    void test23() throws LexicalException, SyntaxException {
        String code = """
        void main() {
            boolean res = (a && b) ? c || d : e == f;
        }
        """;
        CompilationUnit unit = parseCode(code);

        FunctionDeclarationStatement mainFunc = (FunctionDeclarationStatement) unit.declarations().getFirst();
        VariableDeclarationStatement varDecl = (VariableDeclarationStatement) mainFunc.body().statements().getFirst();

        // Se o seu ExpressionParser suportar operador ternário condicional:
        assertNotNull(varDecl.declarators().getFirst().initializer());
    }

    @Test
    @DisplayName("Malformed code in if condition should throw SyntaxException")
    void test24() {
        String invalidCode = """
        void main() {
            if (a > ) {
                doSomething();
            }
        }
        """;

        assertThrows(SyntaxException.class, () -> parseCode(invalidCode));
    }

    @Test
    @DisplayName("Unclosed block brace inside a function should throw SyntaxException")
    void test25() {
        String invalidCode = """
        void main() {
            if (condition) {
                print("Incompleto");
        }
        """; // Falta fechar a chave da função main

        assertThrows(SyntaxException.class, () -> parseCode(invalidCode));
    }

    @Test
    @DisplayName("Empty compilation unit parsing handles safely")
    void test26() throws LexicalException, SyntaxException {
        String code = "   \n  // Apenas comentários e espaços ";
        CompilationUnit unit = parseCode(code);

        assertTrue(unit.declarations().isEmpty());
    }

}