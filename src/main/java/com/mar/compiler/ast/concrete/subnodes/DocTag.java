package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;

import java.util.Locale;
import java.util.Objects;

public record DocTag(
        Kind kind,
        String rawName,
        String subject,
        String description,
        Position pos
) {
    public enum Kind {
        PARAM("param", true),
        RETURN("return", false),
        THROWS("throws", true),
        AUTHOR("author", false),
        IMPL_NOTE("implNote", false),
        API_NOTE("apiNote", false),
        SEE("see", false),
        SINCE("since", false),
        DEPRECATED("deprecated", false),
        UNKNOWN("", false);

        private final String tagName;
        private final boolean hasSubject;

        Kind(String tagName, boolean hasSubject) {
            this.tagName = tagName;
            this.hasSubject = hasSubject;
        }

        public String tagName() {
            return tagName;
        }

        public boolean hasSubject() {
            return hasSubject;
        }

        public static Kind fromName(String name) {
            if (name == null) {
                return UNKNOWN;
            }
            return switch (name) {
                case "param" -> PARAM;
                case "return" -> RETURN;
                case "throws" -> THROWS;
                case "author" -> AUTHOR;
                case "implNote" -> IMPL_NOTE;
                case "apiNote" -> API_NOTE;
                case "see" -> SEE;
                case "since" -> SINCE;
                case "deprecated" -> DEPRECATED;
                default -> switch (name.toLowerCase(Locale.ROOT)) {
                    case "implnote" -> IMPL_NOTE;
                    case "apinote" -> API_NOTE;
                    default -> UNKNOWN;
                };
            };
        }
    }

    public DocTag {
        Objects.requireNonNull(kind, "kind cannot be null");
        Objects.requireNonNull(rawName, "rawName cannot be null");
        description = description == null ? "" : description;
        Objects.requireNonNull(pos, "pos cannot be null");
    }
}
