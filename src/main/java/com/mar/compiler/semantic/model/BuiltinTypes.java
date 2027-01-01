package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.pass.DeclarationCollector;
import com.mar.compiler.semantic.pass.FlowValidator;
import com.mar.compiler.semantic.pass.SemanticAnalyzer;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.symbol.Symbol;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.type.*;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Shared singleton registry of the implicit {@code core} prelude loaded directly from
 * {@code /marstdlib/core/*.mar} via the real Mar lexer, parser, and semantic passes.
 */
public final class BuiltinTypes {

    private static final List<String> CORE_RESOURCE_FILES = List.of(
            "/marstdlib/core/annotations.mar",
            "/marstdlib/core/target.mar",
            "/marstdlib/core/numeric.mar",
            "/marstdlib/core/protocols.mar",
            "/marstdlib/core/functional.mar",
            "/marstdlib/core/throwable.mar",
            "/marstdlib/core/exceptions.mar",
            "/marstdlib/core/primitives.mar",
            "/marstdlib/core/strings.mar",
            "/marstdlib/core/maybe.mar",
            "/marstdlib/core/promises.mar",
            "/marstdlib/core/hashing.mar"
    );

    public static final Position SYNTHETIC_POS = createSyntheticPosition();

    private static final SemanticModel CORE_MODEL;
    private static final List<Statement> CORE_STATEMENTS;
    private static final Map<CompositeSemanticType, Statement> CORE_TYPE_ASTS;
    private static final Map<FunctionSymbol, FunctionDeclarationStatement> CORE_FUNCTION_ASTS;

    public static final CompositeSemanticType CLOSEABLE;
    public static final FunctionSymbol CLOSEABLE_CLOSE;

    public static final CompositeSemanticType RUNNABLE;
    public static final FunctionSymbol RUNNABLE_RUN;

    public static final CompositeSemanticType EXECUTOR;
    public static final CompositeSemanticType HASH_BUILDER;
    public static final CompositeSemanticType HASHABLE;
    public static final FunctionSymbol EXECUTOR_EXECUTE;

    public static final CompositeSemanticType TARGET_PLATFORM;
    public static final CompositeSemanticType COMPANION_STRING;
    private static final Map<PrimitiveType, CompositeSemanticType> PRIMITIVE_COMPANIONS;
    private static final Set<CompositeSemanticType> COMPANION_TYPE_SET;

    public static final CompositeSemanticType EMBEDDED_ENTRY;
    public static final CompositeSemanticType UNIT;
    public static final CompositeSemanticType WAKER;
    public static final FunctionSymbol WAKER_WAKE;
    public static final CompositeSemanticType TASK_CONTEXT;

    public static final CompositeSemanticType STACK_TRACE_ELEMENT;

    public static final CompositeSemanticType THROWABLE;
    public static final FieldSymbol THROWABLE_STACK_TRACE_FIELD;
    public static final FunctionSymbol THROWABLE_CTOR_MSG;
    public static final FunctionSymbol THROWABLE_ADD_SUPPRESSED;
    public static final FunctionSymbol THROWABLE_FILL_IN_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_FORMAT_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_PRINT_STACK_TRACE;

    public static final CompositeSemanticType ERROR;
    public static final CompositeSemanticType ASSERTION_ERROR;
    public static final CompositeSemanticType STACK_OVERFLOW_ERROR;
    public static final CompositeSemanticType OUT_OF_MEMORY_ERROR;

    public static final CompositeSemanticType EXCEPTION;
    public static final CompositeSemanticType NULL_POINTER_EXCEPTION;
    public static final CompositeSemanticType CAST_EXCEPTION;
    public static final CompositeSemanticType ILLEGAL_ARGUMENT_EXCEPTION;
    public static final CompositeSemanticType ILLEGAL_STATE_EXCEPTION;
    public static final CompositeSemanticType NO_SUCH_ELEMENT_EXCEPTION;
    public static final CompositeSemanticType UNSUPPORTED_OPERATION_EXCEPTION;
    public static final CompositeSemanticType ARITHMETIC_EXCEPTION;
    public static final CompositeSemanticType ALLOCATION_EXCEPTION;
    public static final CompositeSemanticType INDEX_OUT_OF_BOUNDS_EXCEPTION;

    public static final CompositeSemanticType NUMBER;
    public static final CompositeSemanticType INTEGER;
    public static final CompositeSemanticType SIGNED_NUMBER;
    public static final CompositeSemanticType SIGNED;
    public static final CompositeSemanticType UNSIGNED;
    public static final CompositeSemanticType FLOATING_POINT;

    public static final GenericTypeTemplate COMPARABLE_TEMPLATE;
    public static final GenericTypeTemplate ENUM_TEMPLATE;
    public static final GenericTypeTemplate COMPARATOR_TEMPLATE;
    public static final GenericTypeTemplate INDEXABLE_TEMPLATE;
    public static final GenericTypeTemplate WRITABLE_INDEXABLE_TEMPLATE;
    public static final GenericTypeTemplate SLICEABLE_TEMPLATE;
    public static final GenericTypeTemplate WRITABLE_SLICEABLE_TEMPLATE;
    public static final GenericTypeTemplate READ_ONLY_ITERATOR_TEMPLATE;
    public static final GenericTypeTemplate READ_ONLY_ITERABLE_TEMPLATE;
    public static final GenericTypeTemplate CONSUMER_TEMPLATE;
    public static final GenericTypeTemplate BI_CONSUMER_TEMPLATE;
    public static final GenericTypeTemplate PREDICATE_TEMPLATE;
    public static final GenericTypeTemplate BI_PREDICATE_TEMPLATE;
    public static final GenericTypeTemplate FUNCTION_TEMPLATE;
    public static final GenericTypeTemplate BI_FUNCTION_TEMPLATE;
    public static final GenericTypeTemplate SUPPLIER_TEMPLATE;
    public static final GenericTypeTemplate MAYBE_TEMPLATE;
    public static final GenericTypeTemplate POLL_TEMPLATE;
    public static final GenericTypeTemplate PROMISE_TEMPLATE;

    private static final List<CompositeSemanticType> ALL_BUILTIN_TYPES;
    private static final List<GenericTypeTemplate> ALL_BUILTIN_GENERIC_TYPES;
    private static final List<GenericFunctionTemplate> ALL_BUILTIN_GENERIC_FUNCTIONS;
    private static final List<FunctionSymbol> ALL_BUILTIN_FUNCTIONS;

    public static final ModuleId CORE_MODULE_ID = new ModuleId(List.of("core"), null);

    static {
        SemanticModel coreModel = SemanticModel.createBootstrapModel(TargetLayout.DEFAULT_64BIT, CORE_MODULE_ID);
        List<Statement> mergedStatements = new ArrayList<>();

        for (String resourcePath : CORE_RESOURCE_FILES) {
            try (InputStream in = BuiltinTypes.class.getResourceAsStream(resourcePath)) {
                if (in == null) {
                    throw new IllegalStateException("Missing embedded core prelude resource: " + resourcePath);
                }
                try (Lexer lexer = new Lexer(new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    Parser parser = new Parser(
                            lexer.getTokens(),
                            lexer.getLeadingDocComments(),
                            lexer.getModuleDocComments()
                    );
                    List<Statement> stmts = parser.parseStatements(t -> !t.isAtEnd());
                    coreModel.registerAstDocComments(parser.getDocCommentsByNode());
                    String coreDisplayFile = resourcePath.startsWith("/marstdlib/")
                            ? resourcePath.substring("/marstdlib/".length())
                            : resourcePath;
                    coreModel.registerSourceFileStatements(coreDisplayFile, stmts);
                    for (Statement stmt : stmts) {
                        if (!(stmt instanceof ImportDeclarationStatement imp && imp.isStructural())) {
                            mergedStatements.add(stmt);
                        }
                    }
                }
            } catch (IllegalStateException ise) {
                throw ise;
            } catch (Exception e) {
                throw new IllegalStateException("Failed to parse core prelude resource '" + resourcePath + "'", e);
            }
        }

        new DeclarationCollector(coreModel).collect(mergedStatements);
        for (CompositeSemanticType type : coreModel.declaredTypes()) {
            type.markBuiltin();
        }
        for (GenericSpecialization.TypeSpecialization spec : coreModel.typeSpecializations()) {
            spec.concreteType().markBuiltin();
        }
        for (GenericTypeTemplate tpl : coreModel.localGenericTypes()) {
            tpl.markBuiltin();
        }

        // Validate and bind compile-time TargetPlatform & primitive/string companions BEFORE analyzing core bodies
        TARGET_PLATFORM = requireType(coreModel, "TargetPlatform", CompositeSemanticType.Kind.STRUCT);
        COMPANION_STRING = requireType(coreModel, "String", CompositeSemanticType.Kind.STRUCT);

        EnumMap<PrimitiveType, CompositeSemanticType> companionMap = new EnumMap<>(PrimitiveType.class);
        companionMap.put(PrimitiveType.BYTE, requireType(coreModel, "Byte", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.UBYTE, requireType(coreModel, "UByte", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.SHORT, requireType(coreModel, "Short", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.USHORT, requireType(coreModel, "UShort", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.INT, requireType(coreModel, "Int", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.UINT, requireType(coreModel, "UInt", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.LONG, requireType(coreModel, "Long", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.ULONG, requireType(coreModel, "ULong", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.CENT, requireType(coreModel, "Cent", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.UCENT, requireType(coreModel, "UCent", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.HALF, requireType(coreModel, "Half", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.FLOAT, requireType(coreModel, "Float", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.DOUBLE, requireType(coreModel, "Double", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.DECIMAL, requireType(coreModel, "Decimal", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.CHAR, requireType(coreModel, "Char", CompositeSemanticType.Kind.STRUCT));
        companionMap.put(PrimitiveType.BOOLEAN, requireType(coreModel, "Boolean", CompositeSemanticType.Kind.STRUCT));
        PRIMITIVE_COMPANIONS = Collections.unmodifiableMap(companionMap);
        Set<CompositeSemanticType> compSet = Collections.newSetFromMap(new IdentityHashMap<>());
        compSet.add(COMPANION_STRING);
        compSet.addAll(companionMap.values());
        COMPANION_TYPE_SET = Collections.unmodifiableSet(compSet);

        // Validate and bind required core contracts
        CLOSEABLE = requireType(coreModel, "Closeable", CompositeSemanticType.Kind.INTERFACE);
        CLOSEABLE_CLOSE = requireMethod(CLOSEABLE, "close", List.of());

        RUNNABLE = requireType(coreModel, "Runnable", CompositeSemanticType.Kind.INTERFACE);
        RUNNABLE_RUN = requireMethod(RUNNABLE, "run", List.of());

        EXECUTOR = requireType(coreModel, "Executor", CompositeSemanticType.Kind.INTERFACE);
        HASH_BUILDER = requireType(coreModel, "HashBuilder", CompositeSemanticType.Kind.INTERFACE);
        HASHABLE = requireType(coreModel, "Hashable", CompositeSemanticType.Kind.INTERFACE);
        EXECUTOR_EXECUTE = requireMethod(EXECUTOR, "execute", List.of(RUNNABLE));

        EMBEDDED_ENTRY = requireType(coreModel, "EmbeddedEntry", CompositeSemanticType.Kind.STRUCT);
        UNIT = requireType(coreModel, "Unit", CompositeSemanticType.Kind.STRUCT);
        WAKER = requireType(coreModel, "Waker", CompositeSemanticType.Kind.INTERFACE);
        WAKER_WAKE = requireMethod(WAKER, "wake", List.of());
        TASK_CONTEXT = requireType(coreModel, "TaskContext", CompositeSemanticType.Kind.CLASS);
        requireConstructor(TASK_CONTEXT, List.of(WAKER));
        requireMethod(TASK_CONTEXT, "wake", List.of());

        STACK_TRACE_ELEMENT = requireType(coreModel, "StackTraceElement", CompositeSemanticType.Kind.CLASS);

        THROWABLE = requireType(coreModel, "Throwable", CompositeSemanticType.Kind.CLASS);
        THROWABLE_STACK_TRACE_FIELD = requireField(THROWABLE, "_stackTrace");
        THROWABLE_CTOR_MSG = requireConstructor(THROWABLE, List.of(StringSemanticType.INSTANCE));
        THROWABLE_ADD_SUPPRESSED = requireMethod(THROWABLE, "addSuppressed", List.of(THROWABLE));
        THROWABLE_FILL_IN_STACK_TRACE = requireMethod(THROWABLE, "fillInStackTrace", List.of());
        THROWABLE_FORMAT_STACK_TRACE = requireMethod(THROWABLE, "formatStackTrace", List.of());
        THROWABLE_PRINT_STACK_TRACE = requireMethod(THROWABLE, "printStackTrace", List.of());

        ERROR = requireExceptionSubtype(coreModel, "Error", THROWABLE);
        ASSERTION_ERROR = requireExceptionSubtype(coreModel, "AssertionError", ERROR);
        STACK_OVERFLOW_ERROR = requireExceptionSubtype(coreModel, "StackOverflowError", ERROR);
        OUT_OF_MEMORY_ERROR = requireExceptionSubtype(coreModel, "OutOfMemoryError", ERROR);

        EXCEPTION = requireExceptionSubtype(coreModel, "Exception", THROWABLE);
        NULL_POINTER_EXCEPTION = requireExceptionSubtype(coreModel, "NullPointerException", EXCEPTION);
        CAST_EXCEPTION = requireExceptionSubtype(coreModel, "CastException", EXCEPTION);
        ILLEGAL_ARGUMENT_EXCEPTION = requireExceptionSubtype(coreModel, "IllegalArgumentException", EXCEPTION);
        ILLEGAL_STATE_EXCEPTION = requireExceptionSubtype(coreModel, "IllegalStateException", EXCEPTION);
        NO_SUCH_ELEMENT_EXCEPTION = requireExceptionSubtype(coreModel, "NoSuchElementException", EXCEPTION);
        UNSUPPORTED_OPERATION_EXCEPTION = requireExceptionSubtype(coreModel, "UnsupportedOperationException", EXCEPTION);
        ARITHMETIC_EXCEPTION = requireExceptionSubtype(coreModel, "ArithmeticException", EXCEPTION);
        ALLOCATION_EXCEPTION = requireExceptionSubtype(coreModel, "AllocationException", EXCEPTION);
        INDEX_OUT_OF_BOUNDS_EXCEPTION = requireExceptionSubtype(coreModel, "IndexOutOfBoundsException", EXCEPTION);

        NUMBER = requireType(coreModel, "Number", CompositeSemanticType.Kind.INTERFACE);
        INTEGER = requireType(coreModel, "Integer", CompositeSemanticType.Kind.INTERFACE);
        SIGNED_NUMBER = requireType(coreModel, "SignedNumber", CompositeSemanticType.Kind.INTERFACE);
        SIGNED = requireType(coreModel, "Signed", CompositeSemanticType.Kind.INTERFACE);
        UNSIGNED = requireType(coreModel, "Unsigned", CompositeSemanticType.Kind.INTERFACE);
        FLOATING_POINT = requireType(coreModel, "FloatingPoint", CompositeSemanticType.Kind.INTERFACE);

        Map<String, GenericTypeTemplate> builtinGenMap = new LinkedHashMap<>();
        for (GenericTypeTemplate tpl : coreModel.localGenericTypes()) {
            tpl.markBuiltin();
            builtinGenMap.put(tpl.name(), tpl);
        }

        COMPARABLE_TEMPLATE = requireGenericType(builtinGenMap, "Comparable", 1);
        ENUM_TEMPLATE = requireGenericType(builtinGenMap, "Enum", 1);
        COMPARATOR_TEMPLATE = requireGenericType(builtinGenMap, "Comparator", 1);
        INDEXABLE_TEMPLATE = requireGenericType(builtinGenMap, "Indexable", 2);
        WRITABLE_INDEXABLE_TEMPLATE = requireGenericType(builtinGenMap, "WritableIndexable", 2);
        SLICEABLE_TEMPLATE = requireGenericType(builtinGenMap, "Sliceable", 1);
        WRITABLE_SLICEABLE_TEMPLATE = requireGenericType(builtinGenMap, "WritableSliceable", 1);
        READ_ONLY_ITERATOR_TEMPLATE = requireGenericType(builtinGenMap, "ReadOnlyIterator", 1);
        READ_ONLY_ITERABLE_TEMPLATE = requireGenericType(builtinGenMap, "ReadOnlyIterable", 1);
        CONSUMER_TEMPLATE = requireGenericType(builtinGenMap, "Consumer", 1);
        BI_CONSUMER_TEMPLATE = requireGenericType(builtinGenMap, "BiConsumer", 2);
        PREDICATE_TEMPLATE = requireGenericType(builtinGenMap, "Predicate", 1);
        BI_PREDICATE_TEMPLATE = requireGenericType(builtinGenMap, "BiPredicate", 2);
        FUNCTION_TEMPLATE = requireGenericType(builtinGenMap, "Function", 2);
        BI_FUNCTION_TEMPLATE = requireGenericType(builtinGenMap, "BiFunction", 3);
        SUPPLIER_TEMPLATE = requireGenericType(builtinGenMap, "Supplier", 1);
        MAYBE_TEMPLATE = requireGenericType(builtinGenMap, "Maybe", 1);
        POLL_TEMPLATE = requireGenericType(builtinGenMap, "Poll", 1);
        PROMISE_TEMPLATE = requireGenericType(builtinGenMap, "Promise", 1);

        new SemanticAnalyzer(coreModel).analyze(mergedStatements);
        new FlowValidator(coreModel).validate(mergedStatements);

        if (coreModel.hasErrors()) {
            throw new IllegalStateException(
                    "Core prelude semantic errors: " + coreModel.diagnostics().errors()
            );
        }

        Map<CompositeSemanticType, Statement> astMap = new IdentityHashMap<>();
        Map<FunctionSymbol, FunctionDeclarationStatement> fnAstMap = new IdentityHashMap<>();
        for (Statement stmt : mergedStatements) {
            Optional<Symbol> sym = coreModel.getSymbol(stmt);
            if (sym.isPresent() && sym.get() instanceof TypeSymbol(CompositeSemanticType comp)) {
                astMap.put(comp, stmt);
            } else if (stmt instanceof FunctionDeclarationStatement fnDecl
                    && fnDecl.body() != null
                    && sym.isPresent()
                    && sym.get() instanceof FunctionSymbol fnSym) {
                fnAstMap.put(fnSym, fnDecl);
            }
        }

        for (GenericSpecialization.TypeSpecialization spec : coreModel.typeSpecializations()) {
            spec.concreteType().markBuiltin();
            astMap.putIfAbsent(spec.concreteType(), spec.clonedAst());
        }

        CORE_MODEL = coreModel;
        CORE_STATEMENTS = List.copyOf(mergedStatements);
        CORE_TYPE_ASTS = Collections.unmodifiableMap(astMap);
        CORE_FUNCTION_ASTS = Collections.unmodifiableMap(fnAstMap);

        ALL_BUILTIN_TYPES = List.copyOf(coreModel.declaredTypes());
        ALL_BUILTIN_GENERIC_TYPES = List.copyOf(builtinGenMap.values());
        ALL_BUILTIN_GENERIC_FUNCTIONS = List.copyOf(coreModel.localGenericFunctions());
        ALL_BUILTIN_FUNCTIONS = coreModel.moduleScope().localFunctions().stream()
                .filter(fn -> !fn.modifiers().contains(TokenType.KW_PRIVATE) && !fn.isExtern())
                .toList();
    }

    private BuiltinTypes() {
    }

    private static CompositeSemanticType requireType(
            SemanticModel coreModel,
            String name,
            CompositeSemanticType.Kind expectedKind
    ) {
        TypeSymbol ts = coreModel.moduleScope().resolveLocalType(name).orElseThrow(
                () -> new IllegalStateException("Core prelude is missing required type '" + name + "'.")
        );
        CompositeSemanticType comp = ts.type();
        if (comp.kind() != expectedKind) {
            throw new IllegalStateException(
                    "Core prelude type '" + name + "' must be " + expectedKind + ", found " + comp.kind()
            );
        }
        return comp;
    }

    private static CompositeSemanticType requireExceptionSubtype(
            SemanticModel coreModel,
            String name,
            CompositeSemanticType expectedSuper
    ) {
        CompositeSemanticType cls = requireType(coreModel, name, CompositeSemanticType.Kind.CLASS);
        if (!cls.isSubtypeOf(expectedSuper)) {
            throw new IllegalStateException(
                    "Core prelude exception '" + name + "' must extend '" + expectedSuper.name() + "'."
            );
        }
        return cls;
    }

    private static FieldSymbol requireField(CompositeSemanticType owner, String fieldName) {
        return owner.resolveField(fieldName).orElseThrow(
                () -> new IllegalStateException(
                        "Core prelude type '" + owner.name() + "' is missing required field '" + fieldName + "'."
                )
        );
    }

    private static FunctionSymbol requireConstructor(CompositeSemanticType owner, List<SemanticType> paramTypes) {
        for (FunctionSymbol ctor : owner.constructors()) {
            if (!ctor.isVariadic() && ctor.signature().parameterTypes().equals(paramTypes)) {
                return ctor;
            }
        }
        throw new IllegalStateException(
                "Core prelude type '" + owner.name() + "' is missing required constructor with params " + paramTypes
        );
    }

    private static FunctionSymbol requireMethod(
            CompositeSemanticType owner,
            String methodName,
            List<SemanticType> paramTypes
    ) {
        return owner.findExactInstanceMethod(methodName, paramTypes).orElseThrow(
                () -> new IllegalStateException(
                        "Core prelude type '" + owner.name() + "' is missing required method '"
                                + methodName + "' with params " + paramTypes
                )
        );
    }

    private static GenericTypeTemplate requireGenericType(
            Map<String, GenericTypeTemplate> map,
            String name,
            int expectedArity
    ) {
        GenericTypeTemplate tpl = map.get(name);
        if (tpl == null) {
            throw new IllegalStateException("Core prelude is missing required generic type '" + name + "'.");
        }
        if (tpl.arity() != expectedArity) {
            throw new IllegalStateException(
                    "Core prelude generic type '" + name + "' must have arity " + expectedArity + ", found " + tpl.arity()
            );
        }
        return tpl;
    }

    public static SemanticModel coreModel() {
        return CORE_MODEL;
    }

    public static List<Statement> coreStatements() {
        return CORE_STATEMENTS;
    }

    public static Optional<Statement> declarationAstOf(CompositeSemanticType type) {
        return Optional.ofNullable(CORE_TYPE_ASTS.get(type));
    }

    public static Optional<FunctionDeclarationStatement> declarationAstOf(FunctionSymbol fn) {
        return Optional.ofNullable(CORE_FUNCTION_ASTS.get(fn));
    }

    public static List<CompositeSemanticType> allBuiltinTypes() {
        return ALL_BUILTIN_TYPES;
    }

    /**
     * Returns the compiler-bound Mar companion struct in {@code core} for a built-in
     * primitive type or {@code string}, or {@code null} for non-companion types.
     */
    public static CompositeSemanticType primitiveCompanionOf(SemanticType type) {
        if (type == null) {
            return null;
        }
        SemanticType u = QualifiedSemanticType.unwrap(type);
        if (u == StringSemanticType.INSTANCE) {
            return COMPANION_STRING;
        }
        if (u instanceof PrimitiveType pt && !pt.isVoid()) {
            return PRIMITIVE_COMPANIONS.get(pt);
        }
        return null;
    }

    public static boolean isPrimitiveCompanion(CompositeSemanticType type) {
        return type != null && COMPANION_TYPE_SET.contains(type);
    }

    /**
     * Returns {@code true} when {@code source} is a built-in primitive or {@code string}
     * whose Mar companion struct in {@code core} implements {@code targetIface}
     * (for example, {@code string} -> {@code ReadOnlyIterable<char>}).
     */
    public static boolean satisfiesCompanionInterface(SemanticType source, CompositeSemanticType targetIface) {
        if (source == null || targetIface == null || !targetIface.isInterface()) {
            return false;
        }
        CompositeSemanticType companion = primitiveCompanionOf(source);
        return companion != null && companion.isSubtypeOf(targetIface);
    }

    public static List<GenericTypeTemplate> allBuiltinGenericTypes() {
        return ALL_BUILTIN_GENERIC_TYPES;
    }

    public static List<GenericFunctionTemplate> allBuiltinGenericFunctions() {
        return ALL_BUILTIN_GENERIC_FUNCTIONS;
    }

    public static boolean isProtocolTemplate(GenericTypeTemplate tpl) {
        return tpl == INDEXABLE_TEMPLATE
                || tpl == WRITABLE_INDEXABLE_TEMPLATE
                || tpl == SLICEABLE_TEMPLATE
                || tpl == WRITABLE_SLICEABLE_TEMPLATE;
    }

    public static List<CompositeSemanticType> findProtocolSpecializations(
            CompositeSemanticType type,
            GenericTypeTemplate protocolTemplate
    ) {
        List<CompositeSemanticType> matches = new ArrayList<>();
        if (type.genericTemplate().map(t -> t == protocolTemplate).orElse(false)) {
            matches.add(type);
        }
        for (CompositeSemanticType iface : type.allSuperInterfaces()) {
            if (iface.genericTemplate().map(t -> t == protocolTemplate).orElse(false)) {
                if (!matches.contains(iface)) {
                    matches.add(iface);
                }
            }
        }
        return matches;
    }

    public static Optional<SemanticType> builtInArrayElementType(SemanticType type) {
        return switch (type) {
            case SliceSemanticType(SemanticType e) -> Optional.of(e);
            case SliceViewSemanticType(SemanticType e) -> Optional.of(e);
            case FixedArraySemanticType(SemanticType e, long _) -> Optional.of(e);
            default -> Optional.empty();
        };
    }

    public static boolean isNumericProtocol(SemanticType type) {
        return type == NUMBER
                || type == INTEGER
                || type == SIGNED_NUMBER
                || type == SIGNED
                || type == UNSIGNED
                || type == FLOATING_POINT;
    }

    public static boolean satisfiesNumericProtocol(SemanticType type, CompositeSemanticType protocol) {
        if (!(type instanceof PrimitiveType) || !isNumericProtocol(protocol)) {
            return false;
        }
        CompositeSemanticType companion = primitiveCompanionOf(type);
        return companion != null && companion.isSubtypeOf(protocol);
    }

    public static boolean satisfiesBuiltInArrayProtocol(SemanticType source, CompositeSemanticType targetIface) {
        Optional<SemanticType> elemOpt = builtInArrayElementType(source);
        if (elemOpt.isEmpty() || !targetIface.isInterface()) {
            return false;
        }
        Optional<GenericTypeTemplate> tplOpt = targetIface.genericTemplate();
        if (tplOpt.isEmpty()) {
            return false;
        }
        GenericTypeTemplate tpl = tplOpt.get();
        List<SemanticType> args = targetIface.genericTypeArguments();
        SemanticType elem = elemOpt.get();
        if ((tpl == INDEXABLE_TEMPLATE || tpl == WRITABLE_INDEXABLE_TEMPLATE) && args.size() == 2) {
            return args.get(0) == PrimitiveType.ULONG && args.get(1).equals(elem);
        }
        if ((tpl == SLICEABLE_TEMPLATE || tpl == WRITABLE_SLICEABLE_TEMPLATE) && args.size() == 1) {
            return args.get(0).equals(elem);
        }
        return false;
    }

    /**
     * Returns {@code true} for built-in types that natively implement {@code Comparable<T>}:
     * all 14 numeric primitives ({@code byte}..{@code ucent}, {@code half}..{@code decimal}),
     * {@code char}, {@code boolean}, and {@code string}.
     */
    public static boolean isBuiltInComparable(SemanticType type) {
        if (type == null) {
            return false;
        }
        SemanticType u = QualifiedSemanticType.unwrap(type);
        if (u == StringSemanticType.INSTANCE) {
            return true;
        }
        return u instanceof PrimitiveType p && !p.isVoid();
    }

    /**
     * Returns {@code true} when {@code source} is a built-in comparable type and
     * {@code targetIface} is {@code Comparable<source>}.
     */
    public static boolean satisfiesBuiltInComparableProtocol(SemanticType source, CompositeSemanticType targetIface) {
        if (!isBuiltInComparable(source) || targetIface == null || !targetIface.isInterface()) {
            return false;
        }
        Optional<GenericTypeTemplate> tplOpt = targetIface.genericTemplate();
        if (tplOpt.isEmpty() || tplOpt.get() != COMPARABLE_TEMPLATE) {
            return false;
        }
        List<SemanticType> args = targetIface.genericTypeArguments();
        if (args.size() != 1) {
            return false;
        }
        return QualifiedSemanticType.unwrap(args.get(0)).equals(QualifiedSemanticType.unwrap(source));
    }

    /**
     * Returns {@code true} when {@code source} is an {@code enum} type and
     * {@code targetIface} is {@code Enum<source>} (or {@code Comparable<source>}).
     */
    public static boolean satisfiesBuiltInEnumProtocol(SemanticType source, CompositeSemanticType targetIface) {
        if (source == null || targetIface == null || !targetIface.isInterface()) {
            return false;
        }
        SemanticType u = QualifiedSemanticType.unwrap(source);
        if (!(u instanceof CompositeSemanticType sc) || !sc.isEnum()) {
            return false;
        }
        Optional<GenericTypeTemplate> tplOpt = targetIface.genericTemplate();
        if (tplOpt.isEmpty()) {
            return false;
        }
        GenericTypeTemplate tpl = tplOpt.get();
        boolean isEnumTpl = (ENUM_TEMPLATE != null)
                ? (tpl == ENUM_TEMPLATE)
                : ("Enum".equals(tpl.name()) && CORE_MODULE_ID.equals(tpl.ownerModule()));
        boolean isCompTpl = (COMPARABLE_TEMPLATE != null)
                ? (tpl == COMPARABLE_TEMPLATE)
                : ("Comparable".equals(tpl.name()) && CORE_MODULE_ID.equals(tpl.ownerModule()));
        if (!isEnumTpl && !isCompTpl) {
            return false;
        }
        List<SemanticType> args = targetIface.genericTypeArguments();
        return args.size() == 1 && QualifiedSemanticType.unwrap(args.get(0)).equals(sc);
    }

    public static Optional<FunctionSymbol> findSamMethod(CompositeSemanticType iface) {
        if (iface == null || !iface.isInterface()) {
            return Optional.empty();
        }
        List<FunctionSymbol> allMethods = new ArrayList<>();
        for (FunctionSymbol m : iface.allDeclaredInstanceMethods()) {
            if (!m.modifiers().contains(TokenType.KW_PRIVATE)) {
                addUniqueSignature(allMethods, m);
            }
        }
        for (CompositeSemanticType sup : iface.allSuperInterfaces()) {
            for (FunctionSymbol m : sup.allDeclaredInstanceMethods()) {
                if (!m.modifiers().contains(TokenType.KW_PRIVATE)) {
                    addUniqueSignature(allMethods, m);
                }
            }
        }
        List<FunctionSymbol> abstracts = new ArrayList<>();
        for (FunctionSymbol sig : allMethods) {
            boolean ownConcrete = iface.resolveInstanceMethods(sig.name()).stream()
                    .anyMatch(m -> !m.modifiers().contains(TokenType.KW_PRIVATE)
                            && !m.modifiers().contains(TokenType.KW_ABSTRACT)
                            && m.hasSameParameterSignature(sig));
            if (ownConcrete) {
                continue;
            }
            boolean superConcrete = iface.findMaximallySpecificInterfaceMethods(sig).stream()
                    .anyMatch(c -> !c.method().modifiers().contains(TokenType.KW_ABSTRACT));
            if (superConcrete) {
                continue;
            }
            FunctionSymbol mostSpecific = iface.resolveInstanceMethods(sig.name()).stream()
                    .filter(m -> !m.modifiers().contains(TokenType.KW_PRIVATE) && m.hasSameParameterSignature(sig))
                    .findFirst()
                    .orElseGet(() -> iface.findMaximallySpecificInterfaceMethods(sig).stream()
                            .findFirst()
                            .map(CompositeSemanticType.InterfaceMethodCandidate::method)
                            .orElse(sig));
            abstracts.add(mostSpecific);
        }
        if (abstracts.size() != 1) {
            return Optional.empty();
        }
        FunctionSymbol sam = abstracts.getFirst();
        return sam.isVariadic() ? Optional.empty() : Optional.of(sam);
    }

    private static void addUniqueSignature(List<FunctionSymbol> list, FunctionSymbol cand) {
        for (FunctionSymbol existing : list) {
            if (existing.name().equals(cand.name()) && existing.hasSameParameterSignature(cand)) {
                return;
            }
        }
        list.add(cand);
    }

    public static boolean isSamConvertible(CompositeSemanticType targetIface, SemanticType source) {
        if (targetIface == null || !targetIface.isInterface() || source == null || source.isError()) {
            return false;
        }
        FunctionSemanticType srcSig = null;
        if (source instanceof FunctionSemanticType fn) {
            srcSig = fn;
        } else if (source instanceof ManagedRefSemanticType(SemanticType refT)
                && refT instanceof FunctionSemanticType fn) {
            srcSig = fn;
        }
        if (srcSig == null || srcSig.variadic()) {
            return false;
        }
        Optional<FunctionSymbol> samOpt = findSamMethod(targetIface);
        return samOpt.isPresent() && samOpt.get().signature().equals(srcSig);
    }

    public static boolean isThrowable(SemanticType type) {
        if (!(type instanceof CompositeSemanticType comp) || !comp.isClass()) {
            return false;
        }
        if (THROWABLE != null && comp.isSubtypeOf(THROWABLE)) {
            return true;
        }
        if (comp.ownerModule() != null && CORE_MODULE_ID.segments().equals(comp.ownerModule().segments())) {
            for (CompositeSemanticType cur = comp; cur != null; cur = cur.superClass().orElse(null)) {
                if ("Throwable".equals(cur.name())
                        && cur.ownerModule() != null
                        && CORE_MODULE_ID.segments().equals(cur.ownerModule().segments())) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isCloseable(SemanticType type) {
        if (CLOSEABLE == null) {
            return false;
        }
        if (type instanceof CompositeSemanticType comp) {
            return !comp.isAnnotation() && comp.isSubtypeOf(CLOSEABLE);
        }
        if (type instanceof ManagedRefSemanticType(SemanticType target)
                && target instanceof CompositeSemanticType comp) {
            return !comp.isAnnotation() && comp.isSubtypeOf(CLOSEABLE);
        }
        if (type instanceof PointerSemanticType(SemanticType pointee)
                && pointee instanceof CompositeSemanticType comp) {
            return !comp.isAnnotation() && comp.isSubtypeOf(CLOSEABLE);
        }
        return false;
    }

    public static void populateBuiltins(Scope builtinScope, SemanticModel model) {
        for (GenericSpecialization.TypeSpecialization spec : CORE_MODEL.typeSpecializations()) {
            CompositeSemanticType specType = spec.concreteType();
            for (FunctionSymbol ctor : specType.constructors()) {
                model.recordConstructorOwner(ctor, specType);
            }
            for (FunctionSymbol m : specType.allDeclaredInstanceMethods()) {
                model.recordMethodOwner(m, specType, false);
                CORE_MODEL.getDocComment(m).ifPresent(doc -> model.recordDocComment(m, doc));
            }
            for (FunctionSymbol m : specType.allDeclaredStaticMethods()) {
                model.recordMethodOwner(m, specType, true);
                CORE_MODEL.getDocComment(m).ifPresent(doc -> model.recordDocComment(m, doc));
            }
        }
        for (GenericTypeTemplate tpl : ALL_BUILTIN_GENERIC_TYPES) {
            model.registerBuiltinGenericType(tpl);
            CORE_MODEL.getDocComment(tpl).ifPresent(doc -> model.recordDocComment(tpl, doc));
        }
        for (GenericFunctionTemplate fnTpl : ALL_BUILTIN_GENERIC_FUNCTIONS) {
            model.registerBuiltinGenericFunction(fnTpl);
            CORE_MODEL.getDocComment(fnTpl).ifPresent(doc -> model.recordDocComment(fnTpl, doc));
        }
        for (FunctionSymbol fn : ALL_BUILTIN_FUNCTIONS) {
            builtinScope.declareFunction(fn);
            model.registerExternalSymbol(fn, CORE_MODULE_ID);
            CORE_MODEL.getDocComment(fn).ifPresent(doc -> model.recordDocComment(fn, doc));
        }
        for (CompositeSemanticType type : ALL_BUILTIN_TYPES) {
            TypeSymbol ts = new TypeSymbol(type);
            if (!type.modifiers().contains(TokenType.KW_PRIVATE) && !isPrimitiveCompanion(type)) {
                builtinScope.declareType(ts);
            }
            CORE_MODEL.getDocComment(type).ifPresent(doc -> {
                model.recordDocComment(type, doc);
                model.recordDocComment(ts, doc);
            });
            for (FieldSymbol field : type.instanceFields()) {
                if (CORE_MODEL.hasFieldDefault(field)) {
                    model.markFieldHasDefault(field);
                }
                CORE_MODEL.getDocComment(field).ifPresent(doc -> model.recordDocComment(field, doc));
            }
            for (FieldSymbol field : type.staticFields()) {
                if (CORE_MODEL.hasFieldDefault(field)) {
                    model.markFieldHasDefault(field);
                }
                CORE_MODEL.getDocComment(field).ifPresent(doc -> model.recordDocComment(field, doc));
                if (type != TARGET_PLATFORM) {
                    CORE_MODEL.getConstValue(field).ifPresent(cv -> model.recordConstValue(field, cv));
                }
            }
            for (CompositeSemanticType.PropertyInfo prop : type.allDeclaredProperties()) {
                CORE_MODEL.getDocComment(prop).ifPresent(doc -> model.recordDocComment(prop, doc));
            }
            for (CompositeSemanticType.EnumVariantInfo variant : type.enumVariants()) {
                CORE_MODEL.getDocComment(variant).ifPresent(doc -> model.recordDocComment(variant, doc));
            }
            for (FunctionSymbol ctor : type.constructors()) {
                model.recordConstructorOwner(ctor, type);
                CORE_MODEL.getDocComment(ctor).ifPresent(doc -> model.recordDocComment(ctor, doc));
            }
            for (FunctionSymbol m : type.allDeclaredInstanceMethods()) {
                model.recordMethodOwner(m, type, false);
                CORE_MODEL.getDocComment(m).ifPresent(doc -> model.recordDocComment(m, doc));
            }
            for (FunctionSymbol m : type.allDeclaredStaticMethods()) {
                model.recordMethodOwner(m, type, true);
                CORE_MODEL.getDocComment(m).ifPresent(doc -> model.recordDocComment(m, doc));
            }
        }
    }

    private static Position createSyntheticPosition() {
        try {
            Constructor<?>[] ctors = Position.class.getDeclaredConstructors();
            Constructor<?> chosen = ctors[0];
            for (Constructor<?> c : ctors) {
                if (c.getParameterCount() < chosen.getParameterCount()) {
                    chosen = c;
                }
            }
            chosen.setAccessible(true);
            Class<?>[] pts = chosen.getParameterTypes();
            Object[] args = new Object[pts.length];
            for (int i = 0; i < pts.length; i++) {
                Class<?> pt = pts[i];
                if (pt == int.class) args[i] = 0;
                else if (pt == long.class) args[i] = 0L;
                else if (pt == boolean.class) args[i] = false;
                else if (pt == String.class) args[i] = "<builtin>";
                else args[i] = null;
            }
            return (Position) chosen.newInstance(args);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to construct synthetic Position for built-in types", e);
        }
    }

    public static Optional<String> resolveSourceFileName(Position pos) {
        return CORE_MODEL.resolveSourceFileName(pos);
    }

    /**
     * If {@code type} is {@code core.Promise<T>} or implements {@code core.Promise<T>},
     * returns the resolved element type {@code T}.
     */
    public static Optional<SemanticType> extractPromiseElementType(SemanticType type) {
        SemanticType unwrapped = QualifiedSemanticType.unwrap(type);
        if (!(unwrapped instanceof CompositeSemanticType comp)) {
            return Optional.empty();
        }
        List<CompositeSemanticType> matches = findProtocolSpecializations(comp, PROMISE_TEMPLATE);
        if (matches.size() == 1 && matches.getFirst().genericTypeArguments().size() == 1) {
            return Optional.of(matches.getFirst().genericTypeArguments().getFirst());
        }
        return Optional.empty();
    }
}
