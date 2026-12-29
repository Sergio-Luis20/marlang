package com.mar.compiler.semantic.model;

import com.mar.compiler.Position;
import com.mar.compiler.Token;
import com.mar.compiler.TokenType;
import com.mar.compiler.ast.Expression;
import com.mar.compiler.ast.Statement;
import com.mar.compiler.ast.concrete.expression.LiteralExpression;
import com.mar.compiler.ast.concrete.statement.*;
import com.mar.compiler.ast.concrete.subnodes.AnnotationUse;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.semantic.diagnostic.DiagnosticBag;
import com.mar.compiler.semantic.pass.LiteralDecoder;
import com.mar.compiler.semantic.type.TargetPlatform;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Evaluates built-in {@code @Platform(...)}, {@code @file:Platform(...)}, {@code @Expect}, and
 * {@code @Actual} annotations for conditional compilation, cross-platform contracts, and platform
 * isolation checking.
 */
public final class PlatformFilter {

    public static final int MASK_WINDOWS    = 1 << 0;
    public static final int MASK_LINUX      = 1 << 1;
    public static final int MASK_MACOS      = 1 << 2;
    public static final int MASK_OTHER_UNIX = 1 << 3;
    public static final int MASK_UNIX       = MASK_LINUX | MASK_MACOS | MASK_OTHER_UNIX;
    public static final int MASK_ALL        = MASK_WINDOWS | MASK_UNIX;

    public record FilePlatformArg(Token name, Expression value) {
        public boolean isNamed() {
            return name != null;
        }
    }

    public record FilePlatformDirective(Position pos, List<FilePlatformArg> arguments) {
    }

    private static final WeakIdentityMap<Statement, List<FilePlatformDirective>> FILE_PLATFORM_DIRECTIVES =
            new WeakIdentityMap<>();
    private static final WeakIdentityMap<Statement, Integer> EFFECTIVE_PLATFORM_MASKS =
            new WeakIdentityMap<>();

    private static final class WeakIdentityMap<K, V> {
        private final ReferenceQueue<K> queue = new ReferenceQueue<>();
        private final ConcurrentHashMap<Key<K>, V> map = new ConcurrentHashMap<>();

        private static final class Key<K> extends WeakReference<K> {
            private final int identityHash;

            Key(K referent, ReferenceQueue<K> queue) {
                super(referent, queue);
                this.identityHash = System.identityHashCode(referent);
            }

            @Override
            public int hashCode() {
                return identityHash;
            }

            @Override
            public boolean equals(Object obj) {
                if (this == obj) {
                    return true;
                }
                if (!(obj instanceof Key<?> other)) {
                    return false;
                }
                Object a = this.get();
                Object b = other.get();
                return a != null && a == b;
            }
        }

        private void expungeStale() {
            Reference<? extends K> ref;
            while ((ref = queue.poll()) != null) {
                map.remove(ref);
            }
        }

        void put(K key, V value) {
            expungeStale();
            map.put(new Key<>(key, queue), value);
        }

        V get(K key) {
            expungeStale();
            return map.get(new Key<>(key, null));
        }
    }

    private static final Pattern FILE_OR_PARENT_PLATFORM_PATTERN = Pattern.compile(
            "@(?:file:)?Platform\\s*\\(([^)]*)\\)"
    );
    private static final Pattern KV_STRING_PATTERN = Pattern.compile(
            "(?:(\\w+)\\s*=\\s*)?\"([^\"]*)\""
    );

    private PlatformFilter() {
    }

    public static void attachFilePlatform(Statement firstStmt, List<FilePlatformDirective> directives) {
        if (firstStmt != null && directives != null && !directives.isEmpty()) {
            FILE_PLATFORM_DIRECTIVES.put(firstStmt, List.copyOf(directives));
        }
    }

    public static List<FilePlatformDirective> getFilePlatformDirectives(List<Statement> stmts) {
        if (stmts == null || stmts.isEmpty()) {
            return List.of();
        }
        List<FilePlatformDirective> found = FILE_PLATFORM_DIRECTIVES.get(stmts.getFirst());
        return found != null ? found : List.of();
    }

    public static void attachEffectivePlatformMask(Statement stmt, int mask) {
        if (stmt != null) {
            EFFECTIVE_PLATFORM_MASKS.put(stmt, mask);
        }
    }

    public static int getEffectivePlatformMask(Statement stmt) {
        if (stmt == null) {
            return MASK_ALL;
        }
        Integer fileMask = EFFECTIVE_PLATFORM_MASKS.get(stmt);
        int base = fileMask != null ? fileMask : MASK_ALL;
        int declMask = computeMask(annotationsOf(stmt));
        return base & declMask;
    }

    public static boolean isPlatformAnnotation(AnnotationUse use) {
        return use != null && use.nameSegments().size() == 1 && "Platform".equals(use.simpleName());
    }

    public static boolean isExpectAnnotation(AnnotationUse use) {
        return use != null && use.nameSegments().size() == 1 && "Expect".equals(use.simpleName());
    }

    public static boolean isActualAnnotation(AnnotationUse use) {
        return use != null && use.nameSegments().size() == 1 && "Actual".equals(use.simpleName());
    }

    public static boolean isBuiltinPlatformMetaAnnotation(AnnotationUse use) {
        return isPlatformAnnotation(use) || isExpectAnnotation(use) || isActualAnnotation(use);
    }

    public static boolean hasExpect(List<AnnotationUse> annotations) {
        if (annotations == null || annotations.isEmpty()) return false;
        for (AnnotationUse use : annotations) {
            if (isExpectAnnotation(use)) return true;
        }
        return false;
    }

    public static boolean hasActual(List<AnnotationUse> annotations) {
        if (annotations == null || annotations.isEmpty()) return false;
        for (AnnotationUse use : annotations) {
            if (isActualAnnotation(use)) return true;
        }
        return false;
    }

    public static List<AnnotationUse> withoutBuiltinPlatformMetaAnnotations(List<AnnotationUse> annotations) {
        if (annotations == null || annotations.isEmpty()) {
            return List.of();
        }
        List<AnnotationUse> out = null;
        for (int i = 0; i < annotations.size(); i++) {
            AnnotationUse use = annotations.get(i);
            if (isBuiltinPlatformMetaAnnotation(use)) {
                if (out == null) {
                    out = new ArrayList<>(annotations.size() - 1);
                    for (int j = 0; j < i; j++) {
                        out.add(annotations.get(j));
                    }
                }
            } else if (out != null) {
                out.add(use);
            }
        }
        return out == null ? annotations : out;
    }

    public static List<AnnotationUse> withoutPlatformAnnotations(List<AnnotationUse> annotations) {
        return withoutBuiltinPlatformMetaAnnotations(annotations);
    }

    public static List<AnnotationUse> annotationsOf(Statement stmt) {
        if (stmt == null) {
            return List.of();
        }
        return switch (stmt) {
            case ImportDeclarationStatement imp -> imp.annotations();
            case ClassDeclarationStatement c -> c.annotations();
            case StructDeclarationStatement s -> s.annotations();
            case UnionDeclarationStatement u -> u.annotations();
            case InterfaceDeclarationStatement i -> i.annotations();
            case EnumDeclarationStatement e -> e.annotations();
            case DummyDeclarationStatement d -> d.annotations();
            case AnnotationDeclarationStatement a -> a.annotations();
            case FunctionDeclarationStatement f -> f.annotations();
            case ConstructorDeclarationStatement c -> c.annotations();
            case PropertyDeclarationStatement p -> p.annotations();
            case VariableDeclarationStatement v -> v.annotations();
            default -> List.of();
        };
    }

    public static boolean isFileActive(List<Statement> rawStmts, TargetPlatform platform, DiagnosticBag diagnostics) {
        if (rawStmts == null || rawStmts.isEmpty()) {
            return true;
        }
        boolean active = true;
        for (FilePlatformDirective dir : getFilePlatformDirectives(rawStmts)) {
            if (!isFileDirectiveActive(dir, platform, diagnostics)) {
                active = false;
            }
        }
        for (Statement stmt : rawStmts) {
            if (stmt instanceof ImportDeclarationStatement imp && imp.isParent()) {
                if (!isActive(imp.annotations(), platform, diagnostics)) {
                    active = false;
                }
            }
        }
        return active;
    }

    public static int computeFileMask(List<Statement> rawStmts) {
        if (rawStmts == null || rawStmts.isEmpty()) {
            return MASK_ALL;
        }
        int mask = MASK_ALL;
        for (FilePlatformDirective dir : getFilePlatformDirectives(rawStmts)) {
            mask &= computeDirectiveMask(dir);
        }
        for (Statement stmt : rawStmts) {
            if (stmt instanceof ImportDeclarationStatement imp && imp.isParent()) {
                mask &= computeMask(imp.annotations());
            }
        }
        return mask;
    }

    public static boolean isActive(Statement stmt, TargetPlatform platform) {
        return isActive(annotationsOf(stmt), platform, null);
    }

    public static boolean isActive(Statement stmt, TargetPlatform platform, DiagnosticBag diagnostics) {
        return isActive(annotationsOf(stmt), platform, diagnostics);
    }

    public static boolean isActive(
            List<AnnotationUse> annotations,
            TargetPlatform platform,
            DiagnosticBag diagnostics
    ) {
        if (annotations == null || annotations.isEmpty()) {
            return true;
        }
        boolean active = true;
        for (AnnotationUse use : annotations) {
            if (!isPlatformAnnotation(use)) {
                continue;
            }
            if (use.arguments().isEmpty()) {
                if (diagnostics != null) {
                    diagnostics.error(
                            "E2056",
                            use.pos(),
                            "'@Platform' requires at least one condition (e.g., os = \"windows\", osFamily = \"unix\", or arch = \"x86_64\")."
                    );
                }
                continue;
            }
            for (AnnotationUse.AnnotationArgument arg : use.arguments()) {
                String value = extractStringLiteral(arg.value());
                if (value == null) {
                    if (diagnostics != null) {
                        diagnostics.error("E2057", arg.value().pos(), "'@Platform' arguments must be string literals.");
                    }
                    continue;
                }
                if (!evalCondition(arg.isNamed() ? arg.name().lexeme() : null, value, platform, arg.isNamed() ? arg.name().pos() : arg.value().pos(), diagnostics)) {
                    active = false;
                }
            }
        }
        return active;
    }

    private static boolean isFileDirectiveActive(
            FilePlatformDirective dir,
            TargetPlatform platform,
            DiagnosticBag diagnostics
    ) {
        if (dir.arguments().isEmpty()) {
            if (diagnostics != null) {
                diagnostics.error(
                        "E2056",
                        dir.pos(),
                        "'@file:Platform' requires at least one condition (e.g., os = \"windows\", osFamily = \"unix\", or arch = \"x86_64\")."
                );
            }
            return true;
        }
        boolean active = true;
        for (FilePlatformArg arg : dir.arguments()) {
            String value = extractStringLiteral(arg.value());
            if (value == null) {
                if (diagnostics != null) {
                    diagnostics.error("E2057", arg.value().pos(), "'@file:Platform' arguments must be string literals.");
                }
                continue;
            }
            if (!evalCondition(arg.isNamed() ? arg.name().lexeme() : null, value, platform, arg.isNamed() ? arg.name().pos() : arg.value().pos(), diagnostics)) {
                active = false;
            }
        }
        return active;
    }

    private static boolean evalCondition(
            String key,
            String value,
            TargetPlatform platform,
            Position errPos,
            DiagnosticBag diagnostics
    ) {
        if (key == null) {
            return matchesShorthand(value, platform);
        }
        return switch (key) {
            case "os" -> matchesOsOrFamily(value, platform);
            case "osFamily" -> matchesExpression(value, currentFamily(platform));
            case "arch" -> matchesExpression(value, currentArch(platform));
            default -> {
                if (diagnostics != null) {
                    diagnostics.error(
                            "E2056",
                            errPos,
                            "Unknown '@Platform' attribute '" + key + "'; expected 'os', 'osFamily', or 'arch'."
                    );
                }
                yield true;
            }
        };
    }

    public static int computeMask(List<AnnotationUse> annotations) {
        if (annotations == null || annotations.isEmpty()) {
            return MASK_ALL;
        }
        int mask = MASK_ALL;
        for (AnnotationUse use : annotations) {
            if (!isPlatformAnnotation(use)) continue;
            for (AnnotationUse.AnnotationArgument arg : use.arguments()) {
                String value = extractStringLiteral(arg.value());
                if (value != null) {
                    mask &= maskForCondition(arg.isNamed() ? arg.name().lexeme() : null, value);
                }
            }
        }
        return mask;
    }

    private static int computeDirectiveMask(FilePlatformDirective dir) {
        int mask = MASK_ALL;
        for (FilePlatformArg arg : dir.arguments()) {
            String value = extractStringLiteral(arg.value());
            if (value != null) {
                mask &= maskForCondition(arg.isNamed() ? arg.name().lexeme() : null, value);
            }
        }
        return mask;
    }

    private static int maskForCondition(String key, String rawExpr) {
        if ("arch".equals(key)) {
            return MASK_ALL;
        }
        String trimmed = rawExpr.trim();
        boolean negate = trimmed.startsWith("!");
        String body = negate ? trimmed.substring(1).trim() : trimmed;
        int matched = 0;
        boolean recognizedOsOrFamily = false;
        for (String part : body.split(",")) {
            String token = normalizeValue(part);
            switch (token) {
                case "windows" -> { matched |= MASK_WINDOWS; recognizedOsOrFamily = true; }
                case "linux" -> { matched |= MASK_LINUX; recognizedOsOrFamily = true; }
                case "macos" -> { matched |= MASK_MACOS; recognizedOsOrFamily = true; }
                case "freebsd" -> { matched |= MASK_OTHER_UNIX; recognizedOsOrFamily = true; }
                case "unix" -> { matched |= MASK_UNIX; recognizedOsOrFamily = true; }
                default -> { }
            }
        }
        if (!recognizedOsOrFamily) {
            return MASK_ALL;
        }
        return negate ? (MASK_ALL & ~matched) : matched;
    }

    public static String formatMask(int mask) {
        if (mask == MASK_ALL) return "all platforms";
        if (mask == MASK_WINDOWS) return "windows";
        if (mask == MASK_UNIX) return "unix";
        if (mask == MASK_LINUX) return "linux";
        if (mask == MASK_MACOS) return "macos";
        List<String> parts = new ArrayList<>();
        if ((mask & MASK_WINDOWS) != 0) parts.add("windows");
        if ((mask & MASK_LINUX) != 0) parts.add("linux");
        if ((mask & MASK_MACOS) != 0) parts.add("macos");
        if ((mask & MASK_OTHER_UNIX) != 0) parts.add("unix");
        return parts.isEmpty() ? "none" : String.join(", ", parts);
    }

    public static TargetPlatform pickCompatiblePlatform(String sourceText, TargetPlatform defaultPlatform) {
        if (sourceText == null || sourceText.isBlank()) {
            return defaultPlatform;
        }
        int scanLimit = Math.min(sourceText.length(), 1024);
        String header = sourceText.substring(0, scanLimit);
        int fileMask = MASK_ALL;
        boolean sawFilePlatform = false;

        Matcher m = FILE_OR_PARENT_PLATFORM_PATTERN.matcher(header);
        while (m.find()) {
            String full = m.group(0);
            int afterEnd = m.end();
            String tail = header.substring(afterEnd).trim();
            boolean isFileLevel = full.startsWith("@file:") || tail.startsWith("import parent") || tail.startsWith("import\tparent");
            if (!isFileLevel) {
                continue;
            }
            sawFilePlatform = true;
            Matcher kv = KV_STRING_PATTERN.matcher(m.group(1));
            while (kv.find()) {
                fileMask &= maskForCondition(kv.group(1), kv.group(2));
            }
        }

        if (!sawFilePlatform || fileMask == MASK_ALL) {
            return defaultPlatform;
        }
        int defaultBit = platformBit(defaultPlatform);
        if ((fileMask & defaultBit) != 0) {
            return defaultPlatform;
        }
        if ((fileMask & MASK_LINUX) != 0) {
            return TargetPlatform.LINUX_X86_64;
        }
        if ((fileMask & MASK_MACOS) != 0) {
            return TargetPlatform.MACOS_AARCH64;
        }
        if ((fileMask & MASK_WINDOWS) != 0) {
            return TargetPlatform.WINDOWS_X86_64;
        }
        return defaultPlatform;
    }

    private static int platformBit(TargetPlatform platform) {
        if (platform == null) return MASK_ALL;
        return switch (currentOs(platform)) {
            case "windows" -> MASK_WINDOWS;
            case "linux" -> MASK_LINUX;
            case "macos" -> MASK_MACOS;
            default -> MASK_OTHER_UNIX;
        };
    }

    public static List<Statement> filterStatements(
            List<Statement> stmts,
            TargetPlatform platform,
            Map<Object, DocComment> docCommentsByNode
    ) {
        if (stmts == null || stmts.isEmpty()) {
            return stmts == null ? List.of() : stmts;
        }
        int fileMask = computeFileMask(stmts);
        List<Statement> out = new ArrayList<>(stmts.size());
        boolean changed = false;
        for (Statement stmt : stmts) {
            if (!isActive(stmt, platform, null)) {
                changed = true;
                continue;
            }
            Statement filtered = filterCompositeMembers(stmt, platform, docCommentsByNode);
            if (filtered != stmt) {
                changed = true;
                if (docCommentsByNode != null) {
                    DocComment doc = docCommentsByNode.get(stmt);
                    if (doc != null) {
                        docCommentsByNode.put(filtered, doc);
                    }
                }
            }
            if (fileMask != MASK_ALL) {
                attachEffectivePlatformMask(filtered, fileMask);
            }
            out.add(filtered);
        }
        return changed ? out : stmts;
    }

    private static Statement filterCompositeMembers(
            Statement stmt,
            TargetPlatform platform,
            Map<Object, DocComment> docCommentsByNode
    ) {
        return switch (stmt) {
            case ClassDeclarationStatement c -> {
                List<Statement> m = filterStatements(c.members(), platform, docCommentsByNode);
                yield m == c.members() ? c : new ClassDeclarationStatement(
                        c.annotations(), c.modifiers(), c.keyword(), c.name(), c.typeParameters(),
                        c.superClass(), c.implementedInterfaces(), c.permittedSubtypes(), m
                );
            }
            case StructDeclarationStatement s -> {
                List<Statement> m = filterStatements(s.members(), platform, docCommentsByNode);
                yield m == s.members() ? s : new StructDeclarationStatement(
                        s.annotations(), s.modifiers(), s.keyword(), s.name(), s.typeParameters(),
                        s.implementedInterfaces(), m
                );
            }
            case UnionDeclarationStatement u -> {
                List<Statement> m = filterStatements(u.members(), platform, docCommentsByNode);
                yield m == u.members() ? u : new UnionDeclarationStatement(
                        u.annotations(), u.modifiers(), u.keyword(), u.name(), u.typeParameters(),
                        u.implementedInterfaces(), m
                );
            }
            case InterfaceDeclarationStatement i -> {
                List<Statement> m = filterStatements(i.members(), platform, docCommentsByNode);
                yield m == i.members() ? i : new InterfaceDeclarationStatement(
                        i.annotations(), i.modifiers(), i.keyword(), i.name(), i.typeParameters(),
                        i.extendedInterfaces(), i.permittedSubtypes(), m
                );
            }
            case EnumDeclarationStatement e -> {
                List<Statement> m = filterStatements(e.members(), platform, docCommentsByNode);
                yield m == e.members() ? e : new EnumDeclarationStatement(
                        e.annotations(), e.modifiers(), e.keyword(), e.name(), e.backingType(),
                        e.implementedInterfaces(), e.variants(), m
                );
            }
            case DummyDeclarationStatement d -> {
                List<VariableDeclarationStatement> fields = filterVariableList(d.fields(), platform);
                yield fields == d.fields() ? d : new DummyDeclarationStatement(
                        d.annotations(), d.modifiers(), d.keyword(), d.name(), d.superDummy(), fields
                );
            }
            case AnnotationDeclarationStatement a -> {
                List<VariableDeclarationStatement> fields = filterVariableList(a.fields(), platform);
                yield fields == a.fields() ? a : new AnnotationDeclarationStatement(
                        a.annotations(), a.modifiers(), a.keyword(), a.name(), fields
                );
            }
            default -> stmt;
        };
    }

    private static List<VariableDeclarationStatement> filterVariableList(
            List<VariableDeclarationStatement> fields,
            TargetPlatform platform
    ) {
        if (fields == null || fields.isEmpty()) {
            return fields;
        }
        List<VariableDeclarationStatement> out = new ArrayList<>(fields.size());
        boolean changed = false;
        for (VariableDeclarationStatement f : fields) {
            if (isActive(f, platform, null)) {
                out.add(f);
            } else {
                changed = true;
            }
        }
        return changed ? out : fields;
    }

    private static boolean matchesShorthand(String rawExpr, TargetPlatform platform) {
        String trimmed = rawExpr.trim();
        boolean negate = trimmed.startsWith("!");
        String body = negate ? trimmed.substring(1).trim() : trimmed;
        String os = currentOs(platform);
        String family = currentFamily(platform);
        String arch = currentArch(platform);

        boolean matched = false;
        for (String part : body.split(",")) {
            String token = normalizeValue(part);
            if (token.isEmpty()) continue;
            if (token.equals(os) || token.equals(family) || token.equals(arch)) {
                matched = true;
                break;
            }
        }
        return negate ? !matched : matched;
    }

    private static boolean matchesOsOrFamily(String rawExpr, TargetPlatform platform) {
        String trimmed = rawExpr.trim();
        boolean negate = trimmed.startsWith("!");
        String body = negate ? trimmed.substring(1).trim() : trimmed;
        String os = currentOs(platform);
        String family = currentFamily(platform);

        boolean matched = false;
        for (String part : body.split(",")) {
            String token = normalizeValue(part);
            if (!token.isEmpty() && (token.equals(os) || token.equals(family))) {
                matched = true;
                break;
            }
        }
        return negate ? !matched : matched;
    }

    private static boolean matchesExpression(String rawExpr, String actualNormalized) {
        String trimmed = rawExpr.trim();
        boolean negate = trimmed.startsWith("!");
        String body = negate ? trimmed.substring(1).trim() : trimmed;

        boolean matched = false;
        for (String part : body.split(",")) {
            String token = normalizeValue(part);
            if (!token.isEmpty() && token.equals(actualNormalized)) {
                matched = true;
                break;
            }
        }
        return negate ? !matched : matched;
    }

    private static String normalizeValue(String raw) {
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "win", "win32", "win64" -> "windows";
            case "darwin", "osx", "mac" -> "macos";
            case "posix" -> "unix";
            case "amd64", "x64" -> "x86_64";
            case "arm64" -> "aarch64";
            default -> lower;
        };
    }

    public static String currentOs(TargetPlatform platform) {
        if (platform == null) return "unknown";
        if (platform.isWindows()) return "windows";
        String info = platformInfoString(platform);
        if (info.contains("darwin") || info.contains("macos") || info.contains("apple")) return "macos";
        if (info.contains("linux")) return "linux";
        if (info.contains("freebsd")) return "freebsd";
        return "unix";
    }

    public static String currentFamily(TargetPlatform platform) {
        if (platform == null) return "unknown";
        return platform.isWindows() ? "windows" : "unix";
    }

    public static String currentArch(TargetPlatform platform) {
        if (platform == null) return "unknown";
        String info = platformInfoString(platform);
        if (info.contains("aarch64") || info.contains("arm64")) return "aarch64";
        if (info.contains("x86_64") || info.contains("amd64") || info.contains("x64")) return "x86_64";
        if (info.contains("riscv64")) return "riscv64";
        if (info.contains("wasm64")) return "wasm64";
        if (info.contains("wasm32")) return "wasm32";
        if (info.contains("i386") || info.contains("i686")) return "x86";
        return "x86_64";
    }

    private static String platformInfoString(TargetPlatform platform) {
        for (String methodName : List.of("llvmTriple", "triple", "targetTriple")) {
            try {
                Object val = platform.getClass().getMethod(methodName).invoke(platform);
                if (val instanceof String s && !s.isBlank()) {
                    return s.toLowerCase(Locale.ROOT);
                }
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return platform.toString().toLowerCase(Locale.ROOT);
    }

    private static String extractStringLiteral(Expression expr) {
        if (expr instanceof LiteralExpression lit && lit.token().type() == TokenType.STRING_LIT) {
            DiagnosticBag tmp = new DiagnosticBag();
            LiteralDecoder.DecodeResult dec = LiteralDecoder.decode(lit.token(), tmp);
            if (!tmp.hasErrors() && dec.decoded() instanceof DecodedLiteral.StringLiteral sl) {
                return sl.value();
            }
        }
        return null;
    }
}
