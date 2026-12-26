package com.mar.compiler.ast.concrete.subnodes;

import com.mar.compiler.Position;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public record DocComment(
        boolean isModuleDoc,
        List<String> paragraphs,
        List<DocTag> tags,
        Position pos
) {
    public DocComment {
        paragraphs = paragraphs == null ? List.of() : List.copyOf(paragraphs);
        tags = tags == null ? List.of() : List.copyOf(tags);
        Objects.requireNonNull(pos, "pos cannot be null");
    }

    public boolean isEmpty() {
        return paragraphs.isEmpty() && tags.isEmpty();
    }

    public List<DocTag> tagsOf(DocTag.Kind kind) {
        List<DocTag> out = new ArrayList<>();
        for (DocTag t : tags) {
            if (t.kind() == kind) {
                out.add(t);
            }
        }
        return out;
    }

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();

        List<DocTag> deprecated = tagsOf(DocTag.Kind.DEPRECATED);
        if (!deprecated.isEmpty()) {
            for (DocTag d : deprecated) {
                sb.append("**Deprecated**");
                if (!d.description().isEmpty()) {
                    sb.append(": ").append(d.description());
                }
                sb.append("\n\n");
            }
        }

        for (int i = 0; i < paragraphs.size(); i++) {
            if (i > 0) {
                sb.append("\n\n");
            }
            sb.append(paragraphs.get(i));
        }

        appendNamedList(sb, "Parameters", tagsOf(DocTag.Kind.PARAM));
        appendSingleSection(sb, "Returns", tagsOf(DocTag.Kind.RETURN));
        appendNamedList(sb, "Throws", tagsOf(DocTag.Kind.THROWS));
        appendSingleSection(sb, "API Note", tagsOf(DocTag.Kind.API_NOTE));
        appendSingleSection(sb, "Implementation Note", tagsOf(DocTag.Kind.IMPL_NOTE));
        appendInlineList(sb, "See Also", tagsOf(DocTag.Kind.SEE));
        appendInlineList(sb, "Since", tagsOf(DocTag.Kind.SINCE));
        appendInlineList(sb, "Author", tagsOf(DocTag.Kind.AUTHOR));

        return sb.toString().trim();
    }

    private static void appendNamedList(StringBuilder sb, String title, List<DocTag> items) {
        if (items.isEmpty()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append("**").append(title).append(":**\n");
        for (DocTag t : items) {
            sb.append("- ");
            if (t.subject() != null && !t.subject().isEmpty()) {
                sb.append('`').append(t.subject()).append('`');
                if (!t.description().isEmpty()) {
                    sb.append(" — ").append(t.description());
                }
            } else {
                sb.append(t.description());
            }
            sb.append('\n');
        }
    }

    private static void appendSingleSection(StringBuilder sb, String title, List<DocTag> items) {
        if (items.isEmpty()) {
            return;
        }
        for (DocTag t : items) {
            if (!sb.isEmpty()) {
                sb.append("\n\n");
            }
            sb.append("**").append(title).append(":** ").append(t.description());
        }
    }

    private static void appendInlineList(StringBuilder sb, String title, List<DocTag> items) {
        if (items.isEmpty()) {
            return;
        }
        if (!sb.isEmpty()) {
            sb.append("\n\n");
        }
        sb.append("**").append(title).append(":** ");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(items.get(i).description());
        }
    }
}
