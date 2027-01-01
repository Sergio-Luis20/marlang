package com.mar.compiler.codegen.llvm;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class ClangDriver {

    public static final String ENV_LINKER = "MAR_LINKER";

    public record ProcessResult(int exitCode, String output) {
        public boolean succeeded() {
            return exitCode == 0;
        }
    }

    private final String clangExecutable;
    private volatile Boolean cachedClangAvailable;
    private volatile Boolean cachedLldAvailable;
    private volatile boolean lldFallbackTriggered = false;

    public ClangDriver() {
        this("clang");
    }

    public ClangDriver(String clangExecutable) {
        this.clangExecutable = clangExecutable;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    public static Path normalizeExecutablePath(Path outputPath) {
        if (isWindows() && !outputPath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe")) {
            return outputPath.resolveSibling(outputPath.getFileName() + ".exe");
        }
        return outputPath;
    }

    public ProcessResult compileIr(String llvmIr, Path llFile, Path outputExecutable) throws IOException, InterruptedException {
        Files.writeString(llFile, llvmIr, StandardCharsets.UTF_8);
        Path finalExe = normalizeExecutablePath(outputExecutable);
        return runCommand(List.of(
                clangExecutable,
                "-Wno-override-module",
                llFile.toAbsolutePath().toString(),
                "-o",
                finalExe.toAbsolutePath().toString()
        ));
    }

    public ProcessResult runExecutable(Path executable, String... args) throws IOException, InterruptedException {
        Path finalExe = normalizeExecutablePath(executable);
        List<String> command = new ArrayList<>(1 + args.length);
        command.add(finalExe.toAbsolutePath().toString());
        command.addAll(List.of(args));
        return runCommand(command);
    }

    public int runExecutableInteractive(
            Path executable,
            java.io.OutputStream out,
            java.io.OutputStream err,
            String... args
    ) throws IOException, InterruptedException {
        Path finalExe = normalizeExecutablePath(executable);
        List<String> command = new ArrayList<>(1 + args.length);
        command.add(finalExe.toAbsolutePath().toString());
        command.addAll(List.of(args));

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectInput(ProcessBuilder.Redirect.INHERIT);
        Process process = pb.start();

        Thread outPump = Thread.ofVirtual().start(() -> pumpStream(process.getInputStream(), out));
        Thread errPump = Thread.ofVirtual().start(() -> pumpStream(process.getErrorStream(), err));

        int exitCode = process.waitFor();
        outPump.join();
        errPump.join();
        return exitCode;
    }

    private static void pumpStream(java.io.InputStream in, java.io.OutputStream out) {
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
        }
    }

    public boolean isClangAvailable() {
        Boolean cached = cachedClangAvailable;
        if (cached != null) {
            return cached;
        }
        boolean available;
        try {
            available = runCommand(List.of(clangExecutable, "--version")).succeeded();
        } catch (IOException | InterruptedException e) {
            available = false;
        }
        cachedClangAvailable = available;
        return available;
    }

    /**
     * Zero-process detection of whether LLD is available for {@code -fuse-ld=lld}.
     */
    public boolean isLldAvailable() {
        if (lldFallbackTriggered) {
            return false;
        }
        String override = System.getenv(ENV_LINKER);
        if (override != null && !override.isBlank()) {
            String trimmed = override.trim().toLowerCase(Locale.ROOT);
            if ("default".equals(trimmed) || "none".equals(trimmed)) {
                return false;
            }
            if ("lld".equals(trimmed)) {
                return true;
            }
        }
        Boolean cached = cachedLldAvailable;
        if (cached != null) {
            return cached;
        }
        boolean found = detectLldOnPath();
        cachedLldAvailable = found;
        return found;
    }

    public String activeLinkerLabel(boolean useFastLinker) {
        if (useFastLinker && isLldAvailable()) {
            return "clang+lld";
        }
        return "clang";
    }

    public ProcessResult linkObjectFile(Path objectFile, Path outputExecutable) throws IOException, InterruptedException {
        return linkObjectFiles(List.of(objectFile), outputExecutable, true);
    }

    public ProcessResult linkObjectFiles(List<Path> objectFiles, Path outputExecutable) throws IOException, InterruptedException {
        return linkObjectFiles(objectFiles, outputExecutable, true);
    }

    public ProcessResult linkObjectFiles(
            List<Path> objectFiles,
            Path outputExecutable,
            boolean useFastLinker
    ) throws IOException, InterruptedException {
        return linkObjectFiles(objectFiles, outputExecutable, useFastLinker, List.of());
    }

    public ProcessResult linkObjectFiles(
            List<Path> objectFiles,
            Path outputExecutable,
            boolean useFastLinker,
            List<String> extraLinks
    ) throws IOException, InterruptedException {
        Path finalExe = normalizeExecutablePath(outputExecutable);
        boolean tryLld = useFastLinker && isLldAvailable();
        ProcessResult result = runCommand(buildLinkCommand(objectFiles, finalExe, tryLld, extraLinks));
        if (!result.succeeded() && tryLld && isLldInvocationFailure(result.output())) {
            lldFallbackTriggered = true;
            cachedLldAvailable = false;
            result = runCommand(buildLinkCommand(objectFiles, finalExe, false, extraLinks));
        }
        return result;
    }

    private List<String> buildLinkCommand(
            List<Path> objectFiles,
            Path finalExe,
            boolean useLld,
            List<String> extraLinks
    ) {
        int extraSize = extraLinks != null ? extraLinks.size() : 0;
        List<String> command = new ArrayList<>(objectFiles.size() + extraSize + 6);
        command.add(clangExecutable);
        if (useLld) {
            command.add("-fuse-ld=lld");
        }
        for (Path obj : objectFiles) {
            command.add(obj.toAbsolutePath().toString());
        }
        command.add("-o");
        command.add(finalExe.toAbsolutePath().toString());
        if (!isWindows() && !isMacOs()) {
            command.add("-lpthread");
        }
        if (extraLinks != null) {
            for (String raw : extraLinks) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                String link = raw.trim();
                if (link.startsWith("-")) {
                    command.add(link);
                } else {
                    boolean isFile = false;
                    try {
                        isFile = Files.isRegularFile(Paths.get(link));
                    } catch (Exception ignored) {
                    }
                    command.add(isFile ? Paths.get(link).toAbsolutePath().toString() : "-l" + link);
                }
            }
        }
        return command;
    }

    private static boolean isLldInvocationFailure(String output) {
        if (output == null || output.isEmpty()) {
            return false;
        }
        String lower = output.toLowerCase(Locale.ROOT);
        return lower.contains("invalid linker name")
                || lower.contains("unable to execute command")
                || lower.contains("lld-link") && lower.contains("not found")
                || lower.contains("ld.lld") && lower.contains("not found")
                || lower.contains("fuse-ld=lld");
    }

    private boolean detectLldOnPath() {
        List<String> lldNames = isWindows()
                ? List.of("lld-link.exe", "lld-link")
                : (isMacOs() ? List.of("ld64.lld", "lld") : List.of("ld.lld", "lld"));

        // 1. Check sibling directory if clangExecutable is an explicit path
        try {
            Path clangPath = Paths.get(clangExecutable);
            if (clangPath.getParent() != null) {
                for (String name : lldNames) {
                    if (Files.isRegularFile(clangPath.getParent().resolve(name))) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // 2. Scan PATH without spawning any child process
        String pathEnv = System.getenv("PATH");
        if (pathEnv == null || pathEnv.isBlank()) {
            return false;
        }
        String[] dirs = pathEnv.split(java.util.regex.Pattern.quote(File.pathSeparator));
        for (String rawDir : dirs) {
            if (rawDir == null || rawDir.isBlank()) {
                continue;
            }
            try {
                Path dir = Paths.get(rawDir.trim());
                for (String name : lldNames) {
                    if (Files.isRegularFile(dir.resolve(name))) {
                        return true;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    private ProcessResult runCommand(List<String> command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        return new ProcessResult(exitCode, output);
    }
}
