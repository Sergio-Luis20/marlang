package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.semantic.type.TargetLayout;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class EmbedResourcesTest {

    @Test
    @DisplayName("E2E: embed_bytes, embed_string, embed_dir, and embed_fs (EmbeddedFileSystem) with extra resource folders and cache invalidation")
    void embedAllIntrinsicsAndEmbeddedFileSystem(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path proj = tempDir.resolve("embed-app");
        Path srcDir = proj.resolve("src");
        Path resDir = proj.resolve("resources");
        Path extraResDir = proj.resolve("extra_assets");
        Files.createDirectories(srcDir);
        Files.createDirectories(resDir.resolve("sql"));
        Files.createDirectories(extraResDir.resolve("sql"));

        Files.write(resDir.resolve("magic.bin"), new byte[]{0x7F, 0x4D, 0x41, 0x52, 0x00, (byte) 0xFF});
        Files.writeString(resDir.resolve("greeting.txt"), "Olá Mar 🚀!", StandardCharsets.UTF_8);
        Files.writeString(resDir.resolve("sql/01_init.sql"), "CREATE TABLE users(id INT);", StandardCharsets.UTF_8);
        Files.writeString(extraResDir.resolve("sql/02_seed.sql"), "INSERT INTO users VALUES(1);", StandardCharsets.UTF_8);
        Files.writeString(extraResDir.resolve("override.txt"), "from-extra", StandardCharsets.UTF_8);
        Files.writeString(resDir.resolve("override.txt"), "from-default", StandardCharsets.UTF_8);

        Path mainFile = srcDir.resolve("main.mar");
        Files.writeString(mainFile, """
                import mario;

                const Slice<const ubyte> MAGIC = embed_bytes("magic.bin");
                const string GREETING = embed_string("greeting.txt");
                const string OVERRIDDEN = embed_string("override.txt");
                const Slice<const EmbeddedEntry> SQL_ENTRIES = embed_dir("sql");

                int main() {
                  if (MAGIC.length != 6) return 1;
                  if (MAGIC[0] != 0x7F || MAGIC[1] != 0x4D || MAGIC[5] != 0xFF) return 2;
                  if (GREETING != "Olá Mar 🚀!") return 3;
                  if (OVERRIDDEN != "from-extra") return 4;
                  if (SQL_ENTRIES.length != 2) return 5;
                  if (SQL_ENTRIES[0].path != "01_init.sql") return 6;
                  if (SQL_ENTRIES[1].path != "02_seed.sql") return 7;

                  EmbeddedFileSystem fs = embed_fs("sql");
                  if (!fs.exists(Path("01_init.sql"))) return 8;
                  if (!fs.isFile(Path("02_seed.sql"))) return 9;
                  if (fs.exists(Path("missing.sql"))) return 10;
                  if (fs.readAllText(Path("01_init.sql")) != "CREATE TABLE users(id INT);") return 11;
                  if (fs.readAllText(Path("02_seed.sql")) != "INSERT INTO users VALUES(1);") return 12;

                  try (InputStream in = fs.openRead(Path("01_init.sql"))) {
                    ubyte[] all = in.readAllBytes();
                    if (all.length != 27) return 13;
                  }

                  DirEntry[] list = fs.list(Path(""));
                  if (list.length != 2) return 14;

                  Slice<const EmbeddedEntry> txtFiles = embed_dir("*.txt");
                  if (txtFiles.length != 2) return 15;

                  return 0;
                }
                """, StandardCharsets.UTF_8);

        Path cacheDir = tempDir.resolve("cache");
        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang);
        MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions.forRun(LlvmNativeBackend.OptLevel.O0)
                .withCacheDir(cacheDir)
                .withResourceDirs(List.of(resDir, extraResDir));

        MarProjectCompiler.CompilationResult res1 = compiler.compileForRun(mainFile, srcDir, null, opts);
        assertTrue(res1.succeeded(), "Initial embed compile failed: " + res1.errors());
        ClangDriver.ProcessResult run1 = clang.runExecutable(res1.outputExecutable());
        assertEquals(0, run1.exitCode(), "Initial embed run failed:\n" + run1.output());

        // Modify embedded resource on disk -> BuildCache manifest & IR MUST invalidate automatically!
        Files.writeString(resDir.resolve("greeting.txt"), "Updated!", StandardCharsets.UTF_8);
        MarProjectCompiler.CompilationResult res2 = compiler.compileForRun(mainFile, srcDir, null, opts);
        assertTrue(res2.succeeded(), "Second embed compile failed: " + res2.errors());
        ClangDriver.ProcessResult run2 = clang.runExecutable(res2.outputExecutable());
        assertEquals(3, run2.exitCode(), "Expected exit code 3 proving updated resource invalidated cache!");
    }

    @Test
    @DisplayName("E2E: .marlib module embeds its own bundled resource and links cleanly into consumer")
    void marLibModuleEmbedsOwnResourceIntoConsumerBinary(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        assumeTrue(clang.isClangAvailable(), "clang must be available on PATH");

        Path libDir = tempDir.resolve("banner-lib");
        Path libSrc = libDir.resolve("src");
        Path libRes = libDir.resolve("resources");
        Files.createDirectories(libSrc);
        Files.createDirectories(libRes);
        Files.writeString(libRes.resolve("banner.txt"), "== MAR LIB BANNER ==", StandardCharsets.UTF_8);
        Files.writeString(libSrc.resolve("banner.mar"), """
                const string BANNER_TEXT = embed_string("banner.txt");

                string get_banner() {
                  return BANNER_TEXT;
                }
                """, StandardCharsets.UTF_8);

        Path marlibOut = tempDir.resolve("dist/banner.marlib");
        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), clang);
        MarProjectCompiler.LibraryBuildResult libResOut = compiler.buildMarLib(
                "banner", "1.0.0", libSrc, List.of(), List.of(libRes), marlibOut,
                MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0).withCacheDir(tempDir.resolve("c-lib"))
        );
        assertTrue(libResOut.succeeded(), "Library build failed: " + libResOut.errors());

        MarLibArchive.deleteQuietly(libDir);

        Path appDir = tempDir.resolve("app");
        Files.createDirectories(appDir);
        Path appMain = appDir.resolve("main.mar");
        Files.writeString(appMain, """
                import banner;

                int main() {
                  return get_banner() == "== MAR LIB BANNER ==" ? 0 : 1;
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler.CompilationResult appRes = compiler.buildExecutable(
                appMain, appDir, tempDir.resolve("app_out"), null,
                MarProjectCompiler.BuildOptions.forBuild(LlvmNativeBackend.OptLevel.O0)
                        .withCacheDir(tempDir.resolve("c-app"))
                        .withLibraryPaths(List.of(marlibOut))
        );
        assertTrue(appRes.succeeded(), "Consumer build failed: " + appRes.errors());
        ClangDriver.ProcessResult run = clang.runExecutable(appRes.outputExecutable());
        assertEquals(0, run.exitCode(), run.output());
    }

    @Test
    @DisplayName("Semantic diagnostics: embed_* rejects non-constant path (E3094), path traversal (E3095), missing file (E3096), and invalid UTF-8 (E3097)")
    void embedSemanticErrors(@TempDir Path tempDir) throws Exception {
        Path resDir = tempDir.resolve("resources");
        Files.createDirectories(resDir);
        Files.write(resDir.resolve("bad_utf8.bin"), new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0x80});

        Path src = tempDir.resolve("src");
        Files.createDirectories(src);
        Path badFile = src.resolve("bad.mar");
        Files.writeString(badFile, """
                void check(string dynPath) {
                  Slice<const ubyte> a = embed_bytes(dynPath);
                  Slice<const ubyte> b = embed_bytes("../secret.txt");
                  Slice<const ubyte> c = embed_bytes("does_not_exist.bin");
                  string d = embed_string("bad_utf8.bin");
                }
                """, StandardCharsets.UTF_8);

        MarProjectCompiler compiler = new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver());
        MarProjectCompiler.ProjectAnalysisResult res = compiler.analyzeProject(badFile, src, Map.of(), List.of(), List.of(resDir));
        assertFalse(res.succeeded());

        List<String> codes = res.issuesByFile().getOrDefault(badFile.toAbsolutePath().normalize(), List.of())
                .stream().map(MarProjectCompiler.FrontendIssue::code).toList();
        assertTrue(codes.contains("E3094"), "Expected E3094 (non-const path), got: " + codes);
        assertTrue(codes.contains("E3095"), "Expected E3095 (path traversal), got: " + codes);
        assertTrue(codes.contains("E3096"), "Expected E3096 (missing resource), got: " + codes);
        assertTrue(codes.contains("E3097"), "Expected E3097 (invalid UTF-8), got: " + codes);
    }
}
