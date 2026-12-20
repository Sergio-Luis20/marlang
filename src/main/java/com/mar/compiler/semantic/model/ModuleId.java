package com.mar.compiler.semantic.model;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

public record ModuleId(List<String> segments, Path sourceFile) {

    public static final ModuleId ANONYMOUS = new ModuleId(List.of(), null);

    public ModuleId {
        segments = List.copyOf(Objects.requireNonNull(segments, "segments cannot be null"));
    }

    public static ModuleId fromRelativePath(Path rootDir, Path filePath) {
        Path absRoot = rootDir.toAbsolutePath().normalize();
        Path absFile = filePath.toAbsolutePath().normalize();
        Path rel = absRoot.relativize(absFile);

        List<String> parts = new java.util.ArrayList<>();
        for (int i = 0; i < rel.getNameCount(); i++) {
            String name = rel.getName(i).toString();
            if (i == rel.getNameCount() - 1 && name.endsWith(".mar")) {
                name = name.substring(0, name.length() - 4);
            }
            parts.add(name);
        }
        return new ModuleId(parts, absFile);
    }

    public boolean isAnonymous() {
        return segments.isEmpty();
    }

    public String qualifiedName() {
        return String.join(".", segments);
    }

    public String moduleSimpleName() {
        return segments.isEmpty() ? "" : segments.getLast();
    }

    public List<String> directorySegments() {
        return segments.size() <= 1 ? List.of() : segments.subList(0, segments.size() - 1);
    }

    public boolean isInternalVisibleTo(ModuleId consumer) {
        if (this.equals(consumer)) {
            return true;
        }
        List<String> ownerDir = this.directorySegments();
        List<String> consumerDir = consumer.directorySegments();
        if (consumerDir.size() < ownerDir.size()) {
            return false;
        }
        for (int i = 0; i < ownerDir.size(); i++) {
            if (!ownerDir.get(i).equals(consumerDir.get(i))) {
                return false;
            }
        }
        return true;
    }

    public String manglePrefix() {
        return MangleCodec.encodeModulePrefix(segments);
    }
}