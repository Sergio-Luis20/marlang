package com.mar.compiler.driver;

import com.mar.compiler.Main;
import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.lsp.MarWorkspaceService;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class MarLibAndPackManifestTest {

    @Test
    @DisplayName("PackManifest: parses snake_case pack.yml with relative, absolute, directory, glob dependencies and default/extra resource folders")
    void packManifestResolvesRelativeAbsoluteDirGlobAndResources(@TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("my-app");
        Path libsDir = projectDir.resolve("libs");
        Path extDir = tempDir.resolve("external-libs");
        Path defaultResDir = projectDir.resolve("resources");
        Path extraRelResDir = projectDir.resolve("assets");
        Path extraAbsResDir = tempDir.resolve("shared-assets");
        Files.createDirectories(libsDir);
        Files.createDirectories(extDir);
        Files.createDirectories(defaultResDir.resolve("sql"));
        Files.createDirectories(extraRelResDir);
        Files.createDirectories(extraAbsResDir);

        Files.writeString(defaultResDir.resolve("sql/init.sql"), "CREATE TABLE t(id INT);", StandardCharsets.UTF_8);
        Files.writeString(extraRelResDir.resolve("theme.yml"), "dark: true\n", StandardCharsets.UTF_8);
        Files.writeString(extraAbsResDir.resolve("banner.txt"), "MAR", StandardCharsets.UTF_8);

        Path libA = libsDir.resolve("alpha.marlib");
        Path libB = libsDir.resolve("beta.marlib");
        Path libExt = extDir.resolve("gamma.marlib");
        Files.writeString(libA, "stub-a");
        Files.writeString(libB, "stub-b");
        Files.writeString(libExt, "stub-g");

        Path absOutDir = tempDir.resolve("custom-out").toAbsolutePath().normalize();
        String extGlob = extDir.toAbsolutePath().normalize().toString().replace("\\", "/") + "/*.marlib";
        String absResStr = extraAbsResDir.toAbsolutePath().normalize().toString().replace("\\", "/");

        Path packFile = projectDir.resolve("pack.yml");
        Files.writeString(packFile, """
                package:
                  name: demo_app
                  version: "0.2.0"
                  kind: bin
                  entry: src/main.mar
                  src: src

                build:
                  opt: O1
                  out_dir: "%s"
                  links:
                    - m

                resources:
                  - assets
                  - "%s"

                dependencies:
                  - libs/*.marlib
                  - "%s"
                """.formatted(absOutDir.toString().replace("\\", "/"), absResStr, extGlob), StandardCharsets.UTF_8);

        PackManifest m = PackManifest.load(packFile);
        assertEquals("demo_app", m.name());
        assertEquals("0.2.0", m.version());
        assertEquals(PackManifest.PackageKind.BIN, m.kind());
        assertEquals(LlvmNativeBackend.OptLevel.O1, m.optLevel());
        assertEquals(projectDir.resolve("src").toAbsolutePath().normalize(), m.resolveSourceRoot());
        assertEquals(absOutDir, m.resolveOutDir());
        assertEquals(List.of("m"), m.links());

        List<Path> resDirs = m.resolveResourceDirs();
        assertEquals(3, resDirs.size(), "Expected default resources/ + 2 extra resource dirs: " + resDirs);
        assertEquals(defaultResDir.toAbsolutePath().normalize(), resDirs.get(0));
        assertEquals(extraRelResDir.toAbsolutePath().normalize(), resDirs.get(1));
        assertEquals(extraAbsResDir.toAbsolutePath().normalize(), resDirs.get(2));

        Map<String, Path> resFiles = PackManifest.collectResourceFiles(resDirs);
        assertEquals(3, resFiles.size());
        assertTrue(resFiles.containsKey("sql/init.sql"));
        assertTrue(resFiles.containsKey("theme.yml"));
        assertTrue(resFiles.containsKey("banner.txt"));

        List<Path> deps = m.resolveDependencyArchives();
        assertEquals(3, deps.size(), "Expected 3 resolved .marlib files: " + deps);
        assertTrue(deps.contains(libA.toAbsolutePath().normalize()));
        assertTrue(deps.contains(libB.toAbsolutePath().normalize()));
        assertTrue(deps.contains(libExt.toAbsolutePath().normalize()));

        Path nested = projectDir.resolve("src/sub/deep");
        Files.createDirectories(nested);
        assertEquals(packFile.toAbsolutePath().normalize(), PackManifest.findInDirectoryOrAncestors(nested).orElseThrow());
    }

    @Test
    @DisplayName("E2E: build .marlib (multifile + global init + generics + bundled resources/), consume via pack.yml glob with precompiled object reuse, and verify LSP")
    void buildAndConsumeMarLibWithPrecompiledReuseResourcesAndLsp(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path libProj = tempDir.resolve("vecmath");
        Path libSrc = libProj.resolve("src");
        Path libRes = libProj.resolve("resources");
        Path extraRes = libProj.resolve("extra_assets");
        Files.createDirectories(libSrc.resolve("vecmath"));
        Files.createDirectories(libRes.resolve("config"));
        Files.createDirectories(extraRes);

        Files.writeString(libRes.resolve("config/defaults.yml"), "precision: 64\n", StandardCharsets.UTF_8);
        Files.writeString(extraRes.resolve("notice.txt"), "VecMath Asset", StandardCharsets.UTF_8);

        Files.writeString(libSrc.resolve("vecmath.mar"), """
                import child vecmath.helpers;

                public int INIT_SEED = compute_seed();

                private int compute_seed() {
                  return 100;
                }

                public <T extends Number> T add_scaled(T a, T b) {
                  return a + b + (T) scale_factor();
                }
                """, StandardCharsets.UTF_8);

        Files.writeString(libSrc.resolve("vecmath/helpers.mar"), """
                import parent vecmath;

                public int scale_factor() {
                  return 7;
                }

                public int seeded_value(int x) {
                  return INIT_SEED + x;
                }
                """, StandardCharsets.UTF_8);

        Path libCacheDir = tempDir.resolve("cache-lib");
        Path marlibOut = tempDir.resolve("dist/vecmath.marlib");

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang);
        MarProjectCompiler.BuildOptions libOpts = MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(libCacheDir);

        MarProjectCompiler.LibraryBuildResult libResOut = compiler.buildMarLib(
                "vecmath", "1.0.0", libSrc, List.of(), List.of(libRes, extraRes), marlibOut, libOpts
        );
        assertTrue(libResOut.succeeded(), "Library build failed: " + libResOut.errors());
        assertTrue(Files.isRegularFile(marlibOut));

        MarLibArchive.ArchiveManifest manifest = MarLibArchive.readManifest(marlibOut);
        assertEquals("vecmath", manifest.name());
        assertEquals("1.0.0", manifest.version());
        assertEquals(1, manifest.modules().size());
        assertEquals("vecmath", manifest.modules().getFirst().qualifiedName());
        assertEquals(List.of("config/defaults.yml", "notice.txt"), manifest.resources());
        assertFalse(manifest.modules().getFirst().initFunction().isBlank(),
                "Expected __mar_init_* recorded for INIT_SEED global initializer");
        try (ZipFile zf = new ZipFile(marlibOut.toFile())) {
            assertNotNull(zf.getEntry("manifest.yml"));
            assertNotNull(zf.getEntry("sources/vecmath.mar"));
            assertNotNull(zf.getEntry("sources/vecmath/helpers.mar"));
            assertNotNull(zf.getEntry("resources/config/defaults.yml"));
            assertNotNull(zf.getEntry("resources/notice.txt"));
            assertNotNull(zf.getEntry(manifest.modules().getFirst().objectPath()));
        }

        BuildCache verifyCache = BuildCache.open(tempDir.resolve("cache-res-check")).orElseThrow();
        MarLibArchive.LoadedLibrary loaded = MarLibArchive.load(marlibOut, verifyCache);
        Path extractedCfg = loaded.findResource("config/defaults.yml").orElseThrow();
        assertEquals("precision: 64\n", Files.readString(extractedCfg, StandardCharsets.UTF_8));
        assertTrue(loaded.findResource("../manifest.yml").isEmpty(), "Path traversal must be rejected");

        Path appProj = tempDir.resolve("consumer-app");
        Path appSrc = appProj.resolve("src");
        Path appLibs = appProj.resolve("libs");
        Files.createDirectories(appSrc);
        Files.createDirectories(appLibs);
        Files.copy(marlibOut, appLibs.resolve("vecmath.marlib"));

        Path appPackYml = appProj.resolve("pack.yml");
        Files.writeString(appPackYml, """
                package:
                  name: consumer_app
                  version: "0.1.0"
                  kind: bin
                  entry: src/main.mar
                  src: src

                build:
                  opt: O0
                  out_dir: build

                dependencies:
                  - libs/*.marlib
                """, StandardCharsets.UTF_8);

        Path appMain = appSrc.resolve("main.mar");
        Files.writeString(appMain, """
                import vecmath;

                int main() {
                  int a = seeded_value(23);
                  int b = add_scaled<int>(10, 20);
                  if (a != 123) return 1;
                  if (b != 37) return 2;
                  return 0;
                }
                """, StandardCharsets.UTF_8);

        PackManifest loadedAppManifest = PackManifest.load(appPackYml);
        Path freshCache = tempDir.resolve("cache-consumer-fresh");
        MarProjectCompiler.BuildOptions appOpts = MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(freshCache)
                .withLibraryPaths(loadedAppManifest.resolveDependencyArchives())
                .withExtraLinks(loadedAppManifest.links());

        Path exeOut = loadedAppManifest.resolveDefaultOutputArtifact();
        Files.createDirectories(exeOut.getParent());
        MarProjectCompiler.CompilationResult appRes = compiler.buildExecutable(
                appMain, loadedAppManifest.resolveSourceRoot(), exeOut, null, appOpts
        );
        assertTrue(appRes.succeeded(), "Consumer build failed: " + appRes.errors());
        assertNotNull(appRes.timings());
        assertTrue(appRes.timings().irCacheHits() >= 1,
                "Expected precompiled .marlib module to skip IR generation: " + appRes.timings());
        assertTrue(appRes.timings().objectCacheHits() >= 1,
                "Expected precompiled .marlib module to skip LLVM object emission: " + appRes.timings());

        ClangDriver.ProcessResult runRes = clang.runExecutable(appRes.outputExecutable());
        assertEquals(0, runRes.exitCode(), "Consumer execution failed:\n" + runRes.output());

        MarWorkspaceService ws = new MarWorkspaceService(compiler, appProj);
        Map<Path, List<MarProjectCompiler.FrontendIssue>> diags = ws.analyzeFile(appMain);
        List<MarProjectCompiler.FrontendIssue> mainErrors = diags.getOrDefault(appMain.toAbsolutePath().normalize(), List.of())
                .stream().filter(i -> !i.warning()).toList();
        assertTrue(mainErrors.isEmpty(), "Unexpected LSP errors when importing from .marlib: " + mainErrors);

        Path compFile = appSrc.resolve("comp_test.mar");
        ws.updateDocument(compFile, "import vec\n");
        List<Map<String, Object>> completions = ws.completion(compFile, 0, "import vec".length());
        assertTrue(
                completions.stream().anyMatch(item -> "vecmath".equals(item.get("label"))),
                "Expected LSP import completion to suggest 'vecmath' from .marlib: " + completions
        );
    }

    private static int runMainQuiet(String... args) {
        PrintStream prevOut = System.out;
        PrintStream prevErr = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try (PrintStream sink = new PrintStream(captured, true, StandardCharsets.UTF_8)) {
            System.setOut(sink);
            System.setErr(sink);
            return Main.run(args);
        } finally {
            System.setOut(prevOut);
            System.setErr(prevErr);
        }
    }

    @Test
    @DisplayName("CLI: mar init --lib (with resources/) + mar build (pack .marlib) + mar init + mar build (bin) end-to-end")
    void cliInitPackAndBuildFlow(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path libDir = tempDir.resolve("greeter_lib");
        assertEquals(0, runMainQuiet("init", "--lib", "--name", "greeter", libDir.toString()));
        assertTrue(Files.isRegularFile(libDir.resolve("pack.yml")));
        Files.createDirectories(libDir.resolve("resources"));
        Files.writeString(libDir.resolve("resources/motd.txt"), "Welcome!", StandardCharsets.UTF_8);

        assertEquals(0, runMainQuiet("build", libDir.toString(), "-O0"));

        Path packed = libDir.resolve("build/greeter.marlib");
        assertTrue(Files.isRegularFile(packed), "Expected packed .marlib at " + packed);
        MarLibArchive.ArchiveManifest libMan = MarLibArchive.readManifest(packed);
        assertEquals(List.of("motd.txt"), libMan.resources());

        Path binDir = tempDir.resolve("hello_app");
        assertEquals(0, runMainQuiet("init", "--bin", "--name", "hello_app", binDir.toString()));
        Files.writeString(binDir.resolve("pack.yml"), """
                package:
                  name: hello_app
                  version: "0.1.0"
                  kind: bin
                  entry: src/main.mar
                  src: src

                build:
                  opt: O0
                  out_dir: build

                dependencies:
                  - "%s"
                """.formatted(packed.toAbsolutePath().normalize().toString().replace("\\", "/")), StandardCharsets.UTF_8);

        Files.writeString(binDir.resolve("src/main.mar"), """
                import greeter;

                int main() {
                  string msg = greeting("Mar");
                  return msg == "Hello, Mar!" ? 0 : 1;
                }
                """, StandardCharsets.UTF_8);

        assertEquals(0, runMainQuiet("build", binDir.toString()));
        Path builtExe = ClangDriver.normalizeExecutablePath(binDir.resolve("build/hello_app"));
        assertTrue(Files.isRegularFile(builtExe), "Expected built executable at " + builtExe);

        ClangDriver.ProcessResult res = clang.runExecutable(builtExe);
        assertEquals(0, res.exitCode(), res.output());
    }

    @Test
    @DisplayName("Stdlib precompilation: precompiled marstdlib.marlib is auto-discovered and reused cleanly")
    void precompiledMiniStdlibAutoDiscoveredAndReused(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path miniStdlib = tempDir.resolve("marstdlib");
        Files.createDirectories(miniStdlib);
        Files.writeString(miniStdlib.resolve("core.mar"), "// marker\n", StandardCharsets.UTF_8);
        Files.writeString(miniStdlib.resolve("util.mar"), """
                public int MAGIC_BASE = 40;
                public int magic_answer(int delta) {
                  return MAGIC_BASE + delta;
                }
                """, StandardCharsets.UTF_8);

        Path cacheDir = tempDir.resolve("shared-cache");
        MarProjectCompiler compiler = new MarProjectCompiler(
                TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang, miniStdlib
        );

        MarProjectCompiler.LibraryBuildResult preRes = compiler.precompileStdlib(
                miniStdlib,
                null,
                MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0).withCacheDir(cacheDir)
        );
        assertTrue(preRes.succeeded(), "precompileStdlib failed: " + preRes.errors());
        assertTrue(Files.isRegularFile(preRes.outputArchive()));

        BuildCache.clearCacheDirectoryBestEffort(cacheDir.resolve("obj"));
        BuildCache.clearCacheDirectoryBestEffort(cacheDir.resolve("ir"));

        Path appFile = tempDir.resolve("app/main.mar");
        Files.createDirectories(appFile.getParent());
        Files.writeString(appFile, """
                import util;

                int main() {
                  return magic_answer(2) == 42 ? 0 : 1;
                }
                """, StandardCharsets.UTF_8);

        Path exeOut = tempDir.resolve("app/out_app");
        MarProjectCompiler.CompilationResult appRes = compiler.buildExecutable(
                appFile,
                appFile.getParent(),
                exeOut,
                null,
                MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0).withCacheDir(cacheDir)
        );
        assertTrue(appRes.succeeded(), "Build using precompiled stdlib failed: " + appRes.errors());
        assertTrue(appRes.timings().irCacheHits() >= 1,
                "Expected precompiled stdlib 'util' to bypass IR generation: " + appRes.timings());
        assertTrue(appRes.timings().objectCacheHits() >= 1,
                "Expected precompiled stdlib 'util' to bypass LLVM object emission: " + appRes.timings());

        ClangDriver.ProcessResult run = clang.runExecutable(appRes.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }

    @Test
    @DisplayName("Stdlib W4001 cleanup: zero unreachable statement warnings across logging, db, json, yaml, image, and audio")
    void zeroW4001WarningsInCleanedStdlibModules(@TempDir Path tempDir) throws Exception {
        Path stdlibDir = StdlibResolver.resolve(null, Path.of(".").toAbsolutePath().normalize()).orElse(null);
        assumeTrue(stdlibDir != null, "Real marstdlib directory not available");

        Path probe = tempDir.resolve("probe.mar");
        Files.writeString(probe, """
                import logging;
                import db;
                import json;
                import yaml;
                import image;
                import audio;

                int main() { return 0; }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(
                TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver(), stdlibDir
        );
        MarProjectCompiler.ProjectAnalysisResult analysis = compiler.analyzeProject(probe, tempDir, Map.of());
        assertTrue(analysis.succeeded(), "Analysis errors: " + analysis.globalErrors());

        List<String> w4001 = analysis.issuesByFile().values().stream()
                .flatMap(List::stream)
                .filter(i -> "W4001".equals(i.code()))
                .map(i -> i.file().getFileName() + ":" + i.pos() + " " + i.message())
                .toList();
        assertTrue(w4001.isEmpty(), "Expected zero W4001 warnings in stdlib modules, found: " + w4001);
    }
}
