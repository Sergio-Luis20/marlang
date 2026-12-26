package com.mar.compiler.semantic.type;

import java.util.Locale;
import java.util.Objects;

/**
 * Target operating system, CPU architecture, and optional LLVM target triple.
 * Decouples codegen/runtime emission from the compiler host's {@code os.name}.
 */
public record TargetPlatform(Os os, Arch arch, String targetTriple) {

    public enum Os {
        WINDOWS,
        LINUX,
        MACOS,
        OTHER
    }

    public enum Arch {
        X86_64,
        AARCH64,
        OTHER
    }

    public static final TargetPlatform WINDOWS_X86_64 =
            new TargetPlatform(Os.WINDOWS, Arch.X86_64, "x86_64-pc-windows-msvc");
    public static final TargetPlatform LINUX_X86_64 =
            new TargetPlatform(Os.LINUX, Arch.X86_64, "x86_64-unknown-linux-gnu");
    public static final TargetPlatform MACOS_AARCH64 =
            new TargetPlatform(Os.MACOS, Arch.AARCH64, "arm64-apple-darwin");
    public static final TargetPlatform MACOS_X86_64 =
            new TargetPlatform(Os.MACOS, Arch.X86_64, "x86_64-apple-darwin");

    private static final TargetPlatform HOST_DEFAULT = detectHost();

    public TargetPlatform {
        Objects.requireNonNull(os, "os cannot be null");
        Objects.requireNonNull(arch, "arch cannot be null");
    }

    public static TargetPlatform hostDefault() {
        return HOST_DEFAULT;
    }

    public static TargetPlatform fromTriple(String triple) {
        if (triple == null || triple.isBlank()) {
            return HOST_DEFAULT;
        }
        String lower = triple.trim().toLowerCase(Locale.ROOT);
        Os os;
        if (lower.contains("windows") || lower.contains("win32") || lower.contains("mingw") || lower.contains("msvc")) {
            os = Os.WINDOWS;
        } else if (lower.contains("darwin") || lower.contains("macos") || lower.contains("macosx") || lower.contains("apple")) {
            os = Os.MACOS;
        } else if (lower.contains("linux")) {
            os = Os.LINUX;
        } else {
            os = Os.OTHER;
        }

        Arch arch;
        if (lower.startsWith("x86_64") || lower.startsWith("amd64")) {
            arch = Arch.X86_64;
        } else if (lower.startsWith("aarch64") || lower.startsWith("arm64")) {
            arch = Arch.AARCH64;
        } else {
            arch = Arch.OTHER;
        }
        return new TargetPlatform(os, arch, triple.trim());
    }

    private static TargetPlatform detectHost() {
        String osName = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String osArch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        Os os;
        if (osName.contains("win")) {
            os = Os.WINDOWS;
        } else if (osName.contains("mac") || osName.contains("darwin")) {
            os = Os.MACOS;
        } else if (osName.contains("linux") || osName.contains("nix") || osName.contains("nux")) {
            os = Os.LINUX;
        } else {
            os = Os.OTHER;
        }

        Arch arch;
        if (osArch.contains("amd64") || osArch.contains("x86_64")) {
            arch = Arch.X86_64;
        } else if (osArch.contains("aarch64") || osArch.contains("arm64")) {
            arch = Arch.AARCH64;
        } else {
            arch = Arch.OTHER;
        }
        return new TargetPlatform(os, arch, null);
    }

    public boolean isWindows() {
        return os == Os.WINDOWS;
    }

    public boolean isMacOs() {
        return os == Os.MACOS;
    }

    public boolean isLinux() {
        return os == Os.LINUX;
    }

    public boolean isPosix() {
        return os != Os.WINDOWS;
    }

    public boolean supportsComdat() {
        return os != Os.MACOS;
    }
}
