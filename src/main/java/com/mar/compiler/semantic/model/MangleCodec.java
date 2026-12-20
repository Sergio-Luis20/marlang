package com.mar.compiler.semantic.model;

import java.util.List;

/**
 * Injective ASCII identifier and module-path encoder for LLVM IR and native linker symbols.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>{@link #escapeAtom(String)} maps every Unicode string injectively to {@code [a-zA-Z0-9_]*},
 *       escaping {@code '_'} as {@code "__"} and any other non-alphanumeric code point as {@code "_u<hex>_"}.
 *       Because literal {@code "u00e9"} has no leading underscore and literal {@code "_ue9_"} becomes
 *       {@code "__ue9__"}, distinct strings never collide.</li>
 *   <li>{@link #encodeIdent(String)} prefixes the escaped atom with its exact length
 *       ({@code "<len>_<escaped>"}), making concatenated components unambiguously self-delimiting.</li>
 *   <li>{@link #encodeModulePrefix(List)} encodes non-empty segment lists as
 *       {@code "M<count>_<len1>_<esc1>_..._<lenN>_<escN>_"} and the empty list as {@code ""}.
 *       Because named prefixes start with {@code 'M'} while {@link #encodeIdent(String)} starts with a digit,
 *       anonymous and named modules are also mutually disjoint.</li>
 * </ul>
 */
public final class MangleCodec {

    private MangleCodec() {
    }

    public static String escapeAtom(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        raw.codePoints().forEach(cp -> {
            if ((cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9')) {
                sb.append((char) cp);
            } else if (cp == '_') {
                sb.append("__");
            } else {
                sb.append("_u").append(Integer.toHexString(cp)).append('_');
            }
        });
        return sb.toString();
    }

    public static String encodeIdent(String raw) {
        String escaped = escapeAtom(raw);
        return escaped.length() + "_" + escaped;
    }

    public static String encodeModulePrefix(List<String> segments) {
        if (segments.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append('M').append(segments.size()).append('_');
        for (String seg : segments) {
            sb.append(encodeIdent(seg)).append('_');
        }
        return sb.toString();
    }
}