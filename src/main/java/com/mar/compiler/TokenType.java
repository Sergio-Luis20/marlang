package com.mar.compiler;

import java.util.*;

import lombok.Getter;

public enum TokenType {

    KW_BYTE("byte"), KW_UBYTE("ubyte"),
    KW_SHORT("short"), KW_USHORT("ushort"),
    KW_INT("int"), KW_UINT("uint"),
    KW_LONG("long"), KW_ULONG("ulong"),
    KW_CENT("cent"), KW_UCENT("ucent"),
    KW_HALF("half"), KW_BHALF("bhalf"), KW_FLOAT("float"),
    KW_DOUBLE("double"), KW_DECIMAL("decimal"),
    KW_CHAR("char"),
    KW_BOOLEAN("boolean"),
    KW_STRING("string"),
    KW_DUMMY("dummy"),
    KW_OBJECT("object"),
    KW_TYPE("type"),
    KW_VAR("var"),

    KW_VOID("void"), KW_NULL("null"), KW_RETURN("return"), KW_NEW("new"),
    KW_WEAK("weak"), KW_UNSAFE("unsafe"), KW_SAFE("safe"), KW_CONST("const"), KW_STATIC("static"), KW_EXTERN("extern"),
    KW_SIZEOF("sizeof"), KW_TYPEOF("typeof"),
    KW_CONTINUE("continue"), KW_BREAK("break"),
    KW_IF("if"), KW_ELSE("else"),
    KW_SWITCH("switch"), KW_CASE("case"), KW_DEFAULT("default"), KW_YIELD("yield"),
    KW_DO("do"), KW_WHILE("while"), KW_FOR("for"),
    KW_TRY("try"), KW_CATCH("catch"), KW_FINALLY("finally"),
    KW_WITH("with"),
    KW_THROW("throw"), KW_THROWS("throws"),
    KW_SYNCHRONIZED("synchronized"), KW_SWAP("swap"), KW_ASYNC("async"), KW_AWAIT("await"),
    KW_IS("is"), KW_HAS("has"), KW_DEFER("defer"),
    KW_STRUCT("struct"), KW_UNION("union"),
    KW_CLASS("class"), KW_INTERFACE("interface"), KW_ENUM("enum"), KW_RECORD("record"), KW_ANNOTATION("annotation"),
    KW_EXTENDS("extends"), KW_IMPLEMENTS("implements"),
    KW_ABSTRACT("abstract"), KW_PACK("pack"), KW_VOLATILE("volatile"), KW_INLINE("inline"),
    KW_THIS("this"), KW_SUPER("super"),
    KW_SEALED("sealed"), KW_NONSEALED("nonsealed"), KW_PERMITS("permits"),
    KW_PRIVATE("private"), KW_PROTECTED("protected"), KW_PUBLIC("public"), KW_INTERNAL("internal"), KW_FAMILY("family"),
    KW_IMPORT("import"), KW_AS("as"), KW_ASM("asm"),

    INT_LIT, // 123
    INT_BIN_LIT, // 0b101
    INT_OCTAL_LIT, // 0123
    INT_HEX_LIT, // 0x1ab2
    FLOAT_LIT, // 1.2
    FLOAT_HEX_LIT, // 0x1.4p2
    CHAR_LIT, // 'a'
    CHAR_UNICODE_LIT, // '\\u61F5'
    BOOLEAN_LIT, // true
    STRING_LIT, // "a", c"a", r"a", cr"a"
    STRING_INTERP_START, // "hi \{  or  """hi \{
    STRING_INTERP_MID,   // } mid \{
    STRING_INTERP_END,   // } end"  or  } end"""

    PLUS("+"), DASH("-"), STAR("*"), SLASH("/"), PERCENT("%"),
    AMPERSAND("&"), BAR("|"),
    BANG("!"), DOUBLE_BANG("!!"),
    QUESTION("?"), DOUBLE_QUESTION("??"), QUESTION_DOT("?."),
    EQ("=="), DIFF("!="), LT("<"), GT(">"), LE("<="), GE(">="),
    STRICT_EQ("==="), STRICT_DIFF("!=="),
    AND("&&"), OR("||"), XOR("^"),
    BIT_NOT("~"), BIT_LSHIFT("<<"), BIT_RSHIFT(">>"),
    OPEN_PAREN("("), CLOSE_PAREN(")"), OPEN_BRACKET("["), CLOSE_BRACKET("]"), OPEN_BRACE("{"), CLOSE_BRACE("}"),
    DOT("."), DOT_DOT(".."), COMMA(","), COLON(":"), SEMICOLON(";"),
    DOUBLE_COLON("::"),
    ASSIGN("="),
    ARROW("->"), THICK_ARROW("=>"),
    PIPE("|>"),
    AT("@"),
    ELLIPSIS("..."),
    INC("++"), DEC("--"),

    PLUS_EQ("+="), DASH_EQ("-="), STAR_EQ("*="), SLASH_EQ("/="), PERCENT_EQ("%="),
    AMPERSAND_EQ("&="), BAR_EQ("|="), AND_EQ("&&="), OR_EQ("||="),
    XOR_EQ("^="), NOT_EQ("~="),
    BIT_LSHIFT_EQ("<<="), BIT_RSHIFT_EQ(">>="),
    DOUBLE_QUESTION_EQ("??="),

    IDENTIFIER,
    EOF("\0"),
    UNKNOWN;

    private static final Map<String, TokenType> fromLexemes;

    @Getter
    private static final Set<TokenType> typeKeywords;

    @Getter
    private static final Set<TokenType> modifierKeywords;

    @Getter
    private static final Set<TokenType> literals;

    @Getter
    private static final Set<TokenType> unaryOperators;

    @Getter
    private static final Set<TokenType> binaryOperators;

    @Getter
    private static final Set<TokenType> assignmentOperators;

    private static final List<Set<TokenType>> PRECEDENCE_TABLE = Arrays.asList(
            Collections.unmodifiableSet(EnumSet.of(OR)),                               // Level 0: Logical OR (||)
            Collections.unmodifiableSet(EnumSet.of(AND)),                              // Level 1: Logical AND (&&)
            Collections.unmodifiableSet(EnumSet.of(BAR)),                              // Level 2: Bitwise OR (|)
            Collections.unmodifiableSet(EnumSet.of(XOR)),                              // Level 3: Bitwise XOR (^)
            Collections.unmodifiableSet(EnumSet.of(AMPERSAND)),                        // Level 4: Bitwise AND (&)
            Collections.unmodifiableSet(EnumSet.of(EQ, DIFF, STRICT_EQ, STRICT_DIFF)), // Level 5: Equality (==, !=, ===, !==)
            Collections.unmodifiableSet(EnumSet.of(LT, GT, LE, GE, KW_IS, KW_HAS)),    // Level 6: Relational & Type checks (<, >, <=, >=, is, has)
            Collections.unmodifiableSet(EnumSet.of(BIT_LSHIFT, BIT_RSHIFT)),           // Level 7: Shifts (<<, >>)
            Collections.unmodifiableSet(EnumSet.of(DASH, PLUS)),                       // Level 8: Additive (+, -)
            Collections.unmodifiableSet(EnumSet.of(STAR, SLASH, PERCENT))              // Level 9: Multiplicative (*, /, %)
    );

    public final String lexeme;

    TokenType() {
        this.lexeme = null;
    }

    TokenType(String lexeme) {
        this.lexeme = lexeme;
    }

    public Token at(Position pos) {
        if (lexeme == null) {
            throw new UnsupportedOperationException("This TokenType has no predefined lexeme.");
        }
        return new Token(this, pos);
    }

    public static int getPrecedenceLevelsCount() {
        return PRECEDENCE_TABLE.size();
    }

    public static Set<TokenType> getOperatorsAtLevel(int level) {
        return level < 0 || level >= getPrecedenceLevelsCount() ? Collections.emptySet() : PRECEDENCE_TABLE.get(level);
    }

    public boolean isEof() {
        return this == EOF;
    }

    public boolean isTypeKeyword() {
        return typeKeywords.contains(this);
    }

    public boolean isModifierKeyword() {
        return modifierKeywords.contains(this);
    }

    public boolean isLiteral() {
        return literals.contains(this);
    }

    public boolean isUnaryOperator() {
        return unaryOperators.contains(this);
    }

    public boolean isBinaryOperator() {
        return binaryOperators.contains(this);
    }

    public boolean isAssignmentOperator() {
        return assignmentOperators.contains(this);
    }

    public int getPrecedence() {
        for (int i = 0; i < getPrecedenceLevelsCount(); i++) {
            if (PRECEDENCE_TABLE.get(i).contains(this)) {
                return i;
            }
        }
        return -1;
    }

    public static TokenType fromLexeme(String lexeme) {
        if ("true".equals(lexeme) || "false".equals(lexeme)) {
            return BOOLEAN_LIT;
        }
        TokenType type = fromLexemes.get(lexeme);
        return type == null ? IDENTIFIER : type;
    }

    static {
        fromLexemes = new HashMap<>();
        Arrays.stream(values())
                .filter(type -> type.lexeme != null)
                .forEach(type -> fromLexemes.put(type.lexeme, type));
        typeKeywords = Collections.unmodifiableSet(EnumSet.of(
                KW_BYTE, KW_UBYTE, KW_SHORT, KW_USHORT, KW_INT, KW_UINT, KW_LONG, KW_ULONG,
                KW_CENT, KW_UCENT, KW_HALF, KW_BHALF, KW_FLOAT, KW_DOUBLE, KW_DECIMAL,
                KW_CHAR, KW_BOOLEAN, KW_STRING, KW_DUMMY, KW_OBJECT, KW_TYPE, KW_VAR, KW_VOID
        ));
        modifierKeywords = Collections.unmodifiableSet(EnumSet.of(
                KW_PUBLIC, KW_PROTECTED, KW_INTERNAL, KW_FAMILY, KW_PRIVATE, KW_PACK,
                KW_STATIC, KW_WEAK, KW_CONST, KW_ABSTRACT, KW_DEFAULT, KW_SEALED, KW_NONSEALED, KW_EXTERN,
                KW_SYNCHRONIZED, KW_UNSAFE, KW_VOLATILE, KW_INLINE, KW_RECORD
        ));
        literals = Collections.unmodifiableSet(EnumSet.of(
                INT_LIT, INT_BIN_LIT, INT_HEX_LIT, INT_OCTAL_LIT, FLOAT_LIT, FLOAT_HEX_LIT, CHAR_LIT,
                CHAR_UNICODE_LIT, BOOLEAN_LIT, STRING_LIT
        ));
        unaryOperators = Collections.unmodifiableSet(EnumSet.of(
                PLUS, DASH, STAR, AMPERSAND, BANG, BIT_NOT, INC, DEC, KW_DEFER
        ));
        binaryOperators = Collections.unmodifiableSet(EnumSet.of(
                PLUS, DASH, STAR, SLASH, PERCENT, AMPERSAND, BAR, EQ, DIFF, STRICT_EQ, STRICT_DIFF,
                LT, GT, LE, GE, AND, OR, XOR, BIT_LSHIFT, BIT_RSHIFT, KW_IS, KW_HAS, PIPE
        ));
        assignmentOperators = Collections.unmodifiableSet(EnumSet.of(
                ASSIGN, PLUS_EQ, DASH_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ,
                AMPERSAND_EQ, BAR_EQ, AND_EQ, OR_EQ, XOR_EQ, NOT_EQ,
                BIT_LSHIFT_EQ, BIT_RSHIFT_EQ, DOUBLE_QUESTION_EQ
        ));
    }

}