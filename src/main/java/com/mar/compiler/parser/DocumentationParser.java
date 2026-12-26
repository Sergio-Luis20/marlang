package com.mar.compiler.parser;

import com.mar.compiler.Position;
import com.mar.compiler.ast.concrete.subnodes.DocComment;
import com.mar.compiler.ast.concrete.subnodes.DocTag;

import java.util.ArrayList;
import java.util.List;

public final class DocumentationParser {

    public record RawDocComment(String body, boolean isModuleDoc, Position pos) {
    }

    private DocumentationParser() {
    }

    public static DocComment parse(RawDocComment raw) {
        return parse(raw.body(), raw.isModuleDoc(), raw.pos());
    }

    public static DocComment parse(String rawBody, boolean isModuleDoc, Position pos) {
        String normalized = rawBody == null ? "" : rawBody.replace("\r\n", "\n").replace('\r', '\n');
        String[] rawLines = normalized.split("\n", -1);

        List<String> lines = new ArrayList<>(rawLines.length);
        for (String line : rawLines) {
            lines.add(stripLeadingAsterisk(line));
        }

        List<String> paragraphs = new ArrayList<>();
        List<DocTag> tags = new ArrayList<>();

        StringBuilder currentParagraph = new StringBuilder();
        DocTag.Kind activeTagKind = null;
        String activeTagName = null;
        String activeTagSubject = null;
        StringBuilder activeTagDesc = null;
        Position activeTagPos = pos;

        for (int idx = 0; idx < lines.size(); idx++) {
            String trimmed = lines.get(idx).trim();

            if (trimmed.isEmpty()) {
                if (activeTagKind == null) {
                    flushParagraph(currentParagraph, paragraphs);
                } else if (!activeTagDesc.isEmpty() && !activeTagDesc.toString().endsWith("\n\n")) {
                    activeTagDesc.append("\n\n");
                }
                continue;
            }

            if (trimmed.startsWith("@") && trimmed.length() > 1 && Character.isLetter(trimmed.charAt(1))) {
                if (activeTagKind == null) {
                    flushParagraph(currentParagraph, paragraphs);
                } else {
                    flushTag(activeTagKind, activeTagName, activeTagSubject, activeTagDesc, activeTagPos, tags);
                }

                int space = findFirstWhitespace(trimmed, 1);
                String name = space < 0 ? trimmed.substring(1) : trimmed.substring(1, space);
                String rest = space < 0 ? "" : trimmed.substring(space).trim();

                activeTagKind = DocTag.Kind.fromName(name);
                activeTagName = name;
                activeTagPos = new Position(pos.row() + idx, 1, pos.row() + idx, 1 + trimmed.length());
                activeTagDesc = new StringBuilder();

                if (activeTagKind.hasSubject() && !rest.isEmpty()) {
                    int subjEnd = findFirstWhitespace(rest, 0);
                    if (subjEnd < 0) {
                        activeTagSubject = rest;
                    } else {
                        activeTagSubject = rest.substring(0, subjEnd);
                        activeTagDesc.append(rest.substring(subjEnd).trim());
                    }
                } else {
                    activeTagSubject = null;
                    activeTagDesc.append(rest);
                }
            } else if (activeTagKind != null) {
                if (!activeTagDesc.isEmpty() && !activeTagDesc.toString().endsWith("\n\n")) {
                    activeTagDesc.append(' ');
                }
                activeTagDesc.append(trimmed);
            } else {
                if (!currentParagraph.isEmpty()) {
                    currentParagraph.append(' ');
                }
                currentParagraph.append(trimmed);
            }
        }

        if (activeTagKind != null) {
            flushTag(activeTagKind, activeTagName, activeTagSubject, activeTagDesc, activeTagPos, tags);
        } else {
            flushParagraph(currentParagraph, paragraphs);
        }

        return new DocComment(isModuleDoc, paragraphs, tags, pos);
    }

    private static String stripLeadingAsterisk(String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        if (i < line.length() && line.charAt(i) == '*') {
            i++;
            if (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                i++;
            }
            return line.substring(i);
        }
        return line.substring(i);
    }

    private static int findFirstWhitespace(String s, int from) {
        for (int i = from; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    private static void flushParagraph(StringBuilder buf, List<String> out) {
        String text = buf.toString().trim();
        if (!text.isEmpty()) {
            out.add(text);
        }
        buf.setLength(0);
    }

    private static void flushTag(
            DocTag.Kind kind,
            String rawName,
            String subject,
            StringBuilder desc,
            Position pos,
            List<DocTag> out
    ) {
        out.add(new DocTag(kind, rawName, subject, desc.toString().trim(), pos));
    }
}
