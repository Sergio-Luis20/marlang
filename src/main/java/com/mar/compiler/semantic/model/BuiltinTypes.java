package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.statement.InterfaceDeclarationStatement;
import com.mar.compiler.lexer.Lexer;
import com.mar.compiler.parser.Parser;
import com.mar.compiler.semantic.symbol.FieldSymbol;
import com.mar.compiler.semantic.symbol.FunctionSymbol;
import com.mar.compiler.semantic.symbol.Scope;
import com.mar.compiler.semantic.symbol.TypeSymbol;
import com.mar.compiler.semantic.type.*;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Shared singleton registry of built-in OO types available implicitly in every Mar module:
 * {@code Closeable}, {@code Throwable}, {@code Error}, {@code Exception}, and standard
 * runtime exception subclasses.
 */
public final class BuiltinTypes {

    public static final Position SYNTHETIC_POS = createSyntheticPosition();

    public static final CompositeSemanticType CLOSEABLE;
    public static final FunctionSymbol CLOSEABLE_CLOSE;

    public static final CompositeSemanticType RUNNABLE;
    public static final FunctionSymbol RUNNABLE_RUN;

    public static final CompositeSemanticType EXECUTOR;
    public static final FunctionSymbol EXECUTOR_EXECUTE;

    public static final CompositeSemanticType STACK_TRACE_ELEMENT;
    public static final FieldSymbol STE_FUNCTION_FIELD;
    public static final FieldSymbol STE_MODULE_FIELD;
    public static final FieldSymbol STE_LINE_FIELD;
    public static final FunctionSymbol STE_TO_STRING;

    public static final CompositeSemanticType THROWABLE;
    public static final FieldSymbol THROWABLE_MESSAGE_FIELD;
    public static final FieldSymbol THROWABLE_CAUSE_FIELD;
    public static final FieldSymbol THROWABLE_SUPPRESSED_FIELD;
    public static final FieldSymbol THROWABLE_STACK_TRACE_FIELD;
    public static final FunctionSymbol THROWABLE_CTOR_0;
    public static final FunctionSymbol THROWABLE_CTOR_MSG;
    public static final FunctionSymbol THROWABLE_CTOR_CAUSE;
    public static final FunctionSymbol THROWABLE_CTOR_MSG_CAUSE;
    public static final FunctionSymbol THROWABLE_GET_MESSAGE;
    public static final FunctionSymbol THROWABLE_GET_CAUSE;
    public static final FunctionSymbol THROWABLE_ADD_SUPPRESSED;
    public static final FunctionSymbol THROWABLE_GET_SUPPRESSED;
    public static final FunctionSymbol THROWABLE_GET_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_FILL_IN_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_FORMAT_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_PRINT_STACK_TRACE;
    public static final FunctionSymbol THROWABLE_TO_STRING;

    public static final CompositeSemanticType ERROR;
    public static final CompositeSemanticType EXCEPTION;
    public static final CompositeSemanticType NULL_POINTER_EXCEPTION;
    public static final CompositeSemanticType CAST_EXCEPTION;
    public static final CompositeSemanticType ILLEGAL_ARGUMENT_EXCEPTION;
    public static final CompositeSemanticType UNSUPPORTED_OPERATION_EXCEPTION;
    public static final CompositeSemanticType ARITHMETIC_EXCEPTION;
    public static final CompositeSemanticType ALLOCATION_EXCEPTION;
    public static final CompositeSemanticType INDEX_OUT_OF_BOUNDS_EXCEPTION;

    public static final GenericTypeTemplate INDEXABLE_TEMPLATE;
    public static final GenericTypeTemplate WRITABLE_INDEXABLE_TEMPLATE;
    public static final GenericTypeTemplate SLICEABLE_TEMPLATE;
    public static final GenericTypeTemplate WRITABLE_SLICEABLE_TEMPLATE;
    public static final GenericTypeTemplate CONSUMER_TEMPLATE;
    public static final GenericTypeTemplate PREDICATE_TEMPLATE;
    public static final GenericTypeTemplate FUNCTION_TEMPLATE;
    public static final GenericTypeTemplate SUPPLIER_TEMPLATE;

    private static final List<CompositeSemanticType> ALL_BUILTIN_TYPES;
    private static final List<GenericTypeTemplate> ALL_BUILTIN_GENERIC_TYPES;

    static {
        Set<TokenType> pubMod = EnumSet.of(TokenType.KW_PUBLIC);
        Set<TokenType> privMod = EnumSet.of(TokenType.KW_PRIVATE);
        Set<TokenType> pubAbsMod = EnumSet.of(TokenType.KW_PUBLIC, TokenType.KW_ABSTRACT);

        // 1. interface Closeable { void close(); }
        CLOSEABLE = new CompositeSemanticType("Closeable", CompositeSemanticType.Kind.INTERFACE, pubMod, SYNTHETIC_POS);
        CLOSEABLE.setOwnerModule(ModuleId.ANONYMOUS);
        CLOSEABLE.markBuiltin();
        CLOSEABLE_CLOSE = new FunctionSymbol(
                "close",
                new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                List.of(),
                pubAbsMod,
                SYNTHETIC_POS,
                false
        );
        CLOSEABLE.addMethod(CLOSEABLE_CLOSE, false);
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(CLOSEABLE);

        // 1b. interface Runnable { void run(); }
        RUNNABLE = new CompositeSemanticType("Runnable", CompositeSemanticType.Kind.INTERFACE, pubMod, SYNTHETIC_POS);
        RUNNABLE.setOwnerModule(ModuleId.ANONYMOUS);
        RUNNABLE.markBuiltin();
        RUNNABLE_RUN = new FunctionSymbol(
                "run",
                new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                List.of(),
                pubAbsMod,
                SYNTHETIC_POS,
                false
        );
        RUNNABLE.addMethod(RUNNABLE_RUN, false);
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(RUNNABLE);

        // 1c. interface Executor { void execute(Runnable task); }
        EXECUTOR = new CompositeSemanticType("Executor", CompositeSemanticType.Kind.INTERFACE, pubMod, SYNTHETIC_POS);
        EXECUTOR.setOwnerModule(ModuleId.ANONYMOUS);
        EXECUTOR.markBuiltin();
        EXECUTOR_EXECUTE = new FunctionSymbol(
                "execute",
                new FunctionSemanticType(PrimitiveType.VOID, List.of(RUNNABLE)),
                List.of("task"),
                pubAbsMod,
                SYNTHETIC_POS,
                false
        );
        EXECUTOR.addMethod(EXECUTOR_EXECUTE, false);
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(EXECUTOR);

        // 1d. struct StackTraceElement { public const string functionName; public const string moduleName; public const int line; string toString(); }
        Set<TokenType> pubConstMod = EnumSet.of(TokenType.KW_PUBLIC, TokenType.KW_CONST);
        STACK_TRACE_ELEMENT = new CompositeSemanticType("StackTraceElement", CompositeSemanticType.Kind.STRUCT, pubMod, SYNTHETIC_POS);
        STACK_TRACE_ELEMENT.setOwnerModule(ModuleId.ANONYMOUS);
        STACK_TRACE_ELEMENT.markBuiltin();
        STE_FUNCTION_FIELD = new FieldSymbol("functionName", StringSemanticType.INSTANCE, pubConstMod, SYNTHETIC_POS, STACK_TRACE_ELEMENT, false);
        STE_MODULE_FIELD = new FieldSymbol("moduleName", StringSemanticType.INSTANCE, pubConstMod, SYNTHETIC_POS, STACK_TRACE_ELEMENT, false);
        STE_LINE_FIELD = new FieldSymbol("line", PrimitiveType.INT, pubConstMod, SYNTHETIC_POS, STACK_TRACE_ELEMENT, false);
        STACK_TRACE_ELEMENT.addField(STE_FUNCTION_FIELD);
        STACK_TRACE_ELEMENT.addField(STE_MODULE_FIELD);
        STACK_TRACE_ELEMENT.addField(STE_LINE_FIELD);
        STE_TO_STRING = new FunctionSymbol(
                "toString",
                new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        STACK_TRACE_ELEMENT.addMethod(STE_TO_STRING, false);
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(STACK_TRACE_ELEMENT);

        // 2. class Throwable
        THROWABLE = new CompositeSemanticType("Throwable", CompositeSemanticType.Kind.CLASS, pubMod, SYNTHETIC_POS);
        THROWABLE.setOwnerModule(ModuleId.ANONYMOUS);
        THROWABLE.markBuiltin();

        SliceSemanticType throwableSlice = new SliceSemanticType(THROWABLE);
        SliceSemanticType stackTraceSlice = new SliceSemanticType(STACK_TRACE_ELEMENT);

        THROWABLE_MESSAGE_FIELD = new FieldSymbol("message", StringSemanticType.INSTANCE, privMod, SYNTHETIC_POS, THROWABLE, false);
        THROWABLE_CAUSE_FIELD = new FieldSymbol("cause", THROWABLE, privMod, SYNTHETIC_POS, THROWABLE, false);
        THROWABLE_SUPPRESSED_FIELD = new FieldSymbol("suppressed", throwableSlice, privMod, SYNTHETIC_POS, THROWABLE, false);
        THROWABLE_STACK_TRACE_FIELD = new FieldSymbol("stackTrace", stackTraceSlice, privMod, SYNTHETIC_POS, THROWABLE, false);
        THROWABLE.addField(THROWABLE_MESSAGE_FIELD);
        THROWABLE.addField(THROWABLE_CAUSE_FIELD);
        THROWABLE.addField(THROWABLE_SUPPRESSED_FIELD);
        THROWABLE.addField(THROWABLE_STACK_TRACE_FIELD);

        THROWABLE_CTOR_0 = new FunctionSymbol(
                "Throwable",
                new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_CTOR_MSG = new FunctionSymbol(
                "Throwable",
                new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE)),
                List.of("message"),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_CTOR_CAUSE = new FunctionSymbol(
                "Throwable",
                new FunctionSemanticType(PrimitiveType.VOID, List.of(THROWABLE)),
                List.of("cause"),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_CTOR_MSG_CAUSE = new FunctionSymbol(
                "Throwable",
                new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE, THROWABLE)),
                List.of("message", "cause"),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE.addConstructor(THROWABLE_CTOR_0);
        THROWABLE.addConstructor(THROWABLE_CTOR_MSG);
        THROWABLE.addConstructor(THROWABLE_CTOR_CAUSE);
        THROWABLE.addConstructor(THROWABLE_CTOR_MSG_CAUSE);

        THROWABLE_GET_MESSAGE = new FunctionSymbol(
                "getMessage",
                new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_GET_CAUSE = new FunctionSymbol(
                "getCause",
                new FunctionSemanticType(THROWABLE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_ADD_SUPPRESSED = new FunctionSymbol(
                "addSuppressed",
                new FunctionSemanticType(PrimitiveType.VOID, List.of(THROWABLE)),
                List.of("exception"),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_GET_SUPPRESSED = new FunctionSymbol(
                "getSuppressed",
                new FunctionSemanticType(throwableSlice, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_GET_STACK_TRACE = new FunctionSymbol(
                "getStackTrace",
                new FunctionSemanticType(stackTraceSlice, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_FILL_IN_STACK_TRACE = new FunctionSymbol(
                "fillInStackTrace",
                new FunctionSemanticType(THROWABLE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_FORMAT_STACK_TRACE = new FunctionSymbol(
                "formatStackTrace",
                new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_PRINT_STACK_TRACE = new FunctionSymbol(
                "printStackTrace",
                new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE_TO_STRING = new FunctionSymbol(
                "toString",
                new FunctionSemanticType(StringSemanticType.INSTANCE, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        );
        THROWABLE.addMethod(THROWABLE_GET_MESSAGE, false);
        THROWABLE.addMethod(THROWABLE_GET_CAUSE, false);
        THROWABLE.addMethod(THROWABLE_ADD_SUPPRESSED, false);
        THROWABLE.addMethod(THROWABLE_GET_SUPPRESSED, false);
        THROWABLE.addMethod(THROWABLE_GET_STACK_TRACE, false);
        THROWABLE.addMethod(THROWABLE_FILL_IN_STACK_TRACE, false);
        THROWABLE.addMethod(THROWABLE_FORMAT_STACK_TRACE, false);
        THROWABLE.addMethod(THROWABLE_PRINT_STACK_TRACE, false);
        THROWABLE.addMethod(THROWABLE_TO_STRING, false);
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(THROWABLE);

        // 3. Error & Exception hierarchy
        ERROR = buildExceptionSubclass("Error", THROWABLE);
        EXCEPTION = buildExceptionSubclass("Exception", THROWABLE);
        NULL_POINTER_EXCEPTION = buildExceptionSubclass("NullPointerException", EXCEPTION);
        CAST_EXCEPTION = buildExceptionSubclass("CastException", EXCEPTION);
        ILLEGAL_ARGUMENT_EXCEPTION = buildExceptionSubclass("IllegalArgumentException", EXCEPTION);
        UNSUPPORTED_OPERATION_EXCEPTION = buildExceptionSubclass("UnsupportedOperationException", EXCEPTION);
        ARITHMETIC_EXCEPTION = buildExceptionSubclass("ArithmeticException", EXCEPTION);
        ALLOCATION_EXCEPTION = buildExceptionSubclass("AllocationException", EXCEPTION);
        INDEX_OUT_OF_BOUNDS_EXCEPTION = buildExceptionSubclass("IndexOutOfBoundsException", EXCEPTION);

        ALL_BUILTIN_TYPES = List.of(
                CLOSEABLE,
                RUNNABLE,
                EXECUTOR,
                STACK_TRACE_ELEMENT,
                THROWABLE,
                ERROR,
                EXCEPTION,
                NULL_POINTER_EXCEPTION,
                CAST_EXCEPTION,
                ILLEGAL_ARGUMENT_EXCEPTION,
                UNSUPPORTED_OPERATION_EXCEPTION,
                ARITHMETIC_EXCEPTION,
                ALLOCATION_EXCEPTION,
                INDEX_OUT_OF_BOUNDS_EXCEPTION
        );

        // 4. Built-in generic ISP protocols & functional interfaces (no redundant 'public' on interface methods)
        List<GenericTypeTemplate> protocolTemplates = parseBuiltinProtocolTemplates();
        INDEXABLE_TEMPLATE = protocolTemplates.get(0);
        WRITABLE_INDEXABLE_TEMPLATE = protocolTemplates.get(1);
        SLICEABLE_TEMPLATE = protocolTemplates.get(2);
        WRITABLE_SLICEABLE_TEMPLATE = protocolTemplates.get(3);
        CONSUMER_TEMPLATE = protocolTemplates.get(4);
        PREDICATE_TEMPLATE = protocolTemplates.get(5);
        FUNCTION_TEMPLATE = protocolTemplates.get(6);
        SUPPLIER_TEMPLATE = protocolTemplates.get(7);
        ALL_BUILTIN_GENERIC_TYPES = List.copyOf(protocolTemplates);
    }

    private static List<GenericTypeTemplate> parseBuiltinProtocolTemplates() {
        String source = """
                public interface Indexable<K, V> {
                    V get(K index);
                    ulong size();
                }
                public interface WritableIndexable<K, V> extends Indexable<K, V> {
                    void set(K index, V value);
                }
                public interface Sliceable<T> extends Indexable<ulong, T> {
                    Sliceable<T> slice(ulong start, ulong end);
                }
                public interface WritableSliceable<T> extends Sliceable<T>, WritableIndexable<ulong, T> {
                    WritableSliceable<T> slice(ulong start, ulong end);
                }
                public interface Consumer<T> {
                    void accept(T value);
                }
                public interface Predicate<T> {
                    boolean test(T value);
                }
                public interface Function<A, B> {
                    B apply(A value);
                }
                public interface Supplier<T> {
                    T get();
                }
                """;
        try (Lexer lexer = new Lexer(source)) {
            List<Statement> stmts = new Parser(lexer.getTokens()).parseStatements(t -> !t.isAtEnd());
            List<GenericTypeTemplate> templates = new ArrayList<>(stmts.size());
            for (Statement stmt : stmts) {
                InterfaceDeclarationStatement iface = (InterfaceDeclarationStatement) stmt;
                templates.add(GenericTypeTemplate.builtin(
                        iface.name().lexeme(),
                        CompositeSemanticType.Kind.INTERFACE,
                        iface.modifiers(),
                        SYNTHETIC_POS,
                        iface.typeParameters(),
                        iface
                ));
            }
            return templates;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize built-in generic protocol interfaces", e);
        }
    }

    private BuiltinTypes() {
    }

    private static CompositeSemanticType buildExceptionSubclass(String name, CompositeSemanticType superCls) {
        Set<TokenType> pubMod = EnumSet.of(TokenType.KW_PUBLIC);
        CompositeSemanticType cls = new CompositeSemanticType(name, CompositeSemanticType.Kind.CLASS, pubMod, SYNTHETIC_POS);
        cls.setOwnerModule(ModuleId.ANONYMOUS);
        cls.markBuiltin();
        cls.setSuperClass(superCls);
        cls.addConstructor(new FunctionSymbol(
                name,
                new FunctionSemanticType(PrimitiveType.VOID, List.of()),
                List.of(),
                pubMod,
                SYNTHETIC_POS,
                true
        ));
        cls.addConstructor(new FunctionSymbol(
                name,
                new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE)),
                List.of("message"),
                pubMod,
                SYNTHETIC_POS,
                true
        ));
        cls.addConstructor(new FunctionSymbol(
                name,
                new FunctionSemanticType(PrimitiveType.VOID, List.of(THROWABLE)),
                List.of("cause"),
                pubMod,
                SYNTHETIC_POS,
                true
        ));
        cls.addConstructor(new FunctionSymbol(
                name,
                new FunctionSemanticType(PrimitiveType.VOID, List.of(StringSemanticType.INSTANCE, THROWABLE)),
                List.of("message", "cause"),
                pubMod,
                SYNTHETIC_POS,
                true
        ));
        TargetLayout.DEFAULT_64BIT.computeCompositeLayout(cls);
        return cls;
    }

    public static List<CompositeSemanticType> allBuiltinTypes() {
        return ALL_BUILTIN_TYPES;
    }

    public static List<GenericTypeTemplate> allBuiltinGenericTypes() {
        return ALL_BUILTIN_GENERIC_TYPES;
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
        return type instanceof CompositeSemanticType comp
                && comp.isClass()
                && comp.isSubtypeOf(THROWABLE);
    }

    public static boolean isCloseable(SemanticType type) {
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
        for (GenericTypeTemplate tpl : ALL_BUILTIN_GENERIC_TYPES) {
            model.registerBuiltinGenericType(tpl);
        }
        for (CompositeSemanticType type : ALL_BUILTIN_TYPES) {
            builtinScope.declareType(new TypeSymbol(type));
            for (FunctionSymbol ctor : type.constructors()) {
                model.recordConstructorOwner(ctor, type);
            }
            for (FunctionSymbol m : type.allDeclaredInstanceMethods()) {
                model.recordMethodOwner(m, type, false);
            }
            for (FunctionSymbol m : type.allDeclaredStaticMethods()) {
                model.recordMethodOwner(m, type, true);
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
}