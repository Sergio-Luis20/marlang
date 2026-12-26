package com.mar.compiler.codegen.llvm;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class ClangDriver {

    public record ProcessResult(int exitCode, String output) {
        public boolean succeeded() {
            return exitCode == 0;
        }
    }

    private final String clangExecutable;

    public ClangDriver() {
        this("clang");
    }

    public ClangDriver(String clangExecutable) {
        this.clangExecutable = clangExecutable;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    public static Path normalizeExecutablePath(Path outputPath) {
        if (isWindows() && !outputPath.getFileName().toString().toLowerCase().endsWith(".exe")) {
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
        List<String> command = new java.util.ArrayList<>(1 + args.length);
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
        List<String> command = new java.util.ArrayList<>(1 + args.length);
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
        try {
            return runCommand(List.of(clangExecutable, "--version")).succeeded();
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }

    public ProcessResult linkObjectFile(Path objectFile, Path outputExecutable) throws IOException, InterruptedException {
        Path finalExe = normalizeExecutablePath(outputExecutable);
        return runCommand(List.of(
                clangExecutable,
                objectFile.toAbsolutePath().toString(),
                "-o",
                finalExe.toAbsolutePath().toString()
        ));
    }

    public ProcessResult linkObjectFiles(List<Path> objectFiles, Path outputExecutable) throws IOException, InterruptedException {
        Path finalExe = normalizeExecutablePath(outputExecutable);
        List<String> command = new java.util.ArrayList<>(objectFiles.size() + 3);
        command.add(clangExecutable);
        for (Path obj : objectFiles) {
            command.add(obj.toAbsolutePath().toString());
        }
        command.add("-o");
        command.add(finalExe.toAbsolutePath().toString());
        return runCommand(command);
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