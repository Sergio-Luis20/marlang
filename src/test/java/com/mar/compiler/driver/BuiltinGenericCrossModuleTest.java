package com.mar.compiler.driver;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression test ensuring specializations of generic types declared in {@code core}
 * (such as {@code Maybe<T>}) emitted by a dependency module are properly declared as
 * {@code extern} in consumer modules and link cleanly against the dependency's
 * {@code linkonce_odr} definitions.
 */
class BuiltinGenericCrossModuleTest {

    @Test
    @DisplayName("E2E: Consuming core.Maybe<Struct> returned from an imported concrete module verifies IR and links cleanly")
    void crossModuleBuiltinGenericSpecialization(@TempDir Path tempDir) throws Exception {
        ClangDriver clang = new ClangDriver();
        Assumptions.assumeTrue(clang.isClangAvailable(), "clang is not available on PATH");

        Path srcRoot = tempDir.resolve("src");
        Files.createDirectories(srcRoot);

        Path libFile = srcRoot.resolve("repo.mar");
        Files.writeString(libFile, """
                public struct Item {
                  public int id;
                  public string label;

                  public Item() {
                    this.id = 0;
                    this.label = "";
                  }

                  public Item(int id, string label) {
                    this.id = id;
                    this.label = label;
                  }
                }

                public class Repo {
                  public Repo() {}

                  public Maybe<Item> find(int id) {
                    if (id == 7) {
                      return some(Item(7, "seven"));
                    }
                    return Maybe<Item>.none();
                  }
                }
                """);

        Path mainFile = srcRoot.resolve("app.mar");
        Files.writeString(mainFile, """
                import repo;

                int main() {
                  Repo r = new Repo();
                  Item hit = r.find(7).unwrap();
                  if (hit.id != 7) return 1;
                  if (hit.label != "seven") return 2;

                  Maybe<Item> miss = r.find(99);
                  if (!miss.isEmpty) return 3;
                  if (miss.isPresent) return 4;

                  Item fallback = miss.orElse(Item(42, "fallback"));
                  if (fallback.id != 42) return 5;
                  return 0;
                }
                """);

        Path exe = tempDir.resolve(ClangDriver.isWindows() ? "app.exe" : "app");
        MarProjectCompiler compiler = new MarProjectCompiler();
        MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions
                .forBuild(LlvmNativeBackend.OptLevel.O0)
                .withVerifyIr(true)
                .withUseCache(false);

        MarProjectCompiler.CompilationResult result = compiler.buildExecutable(mainFile, srcRoot, exe, null, opts);
        assertTrue(result.succeeded(), () -> "Build failed: " + result.errors());

        ClangDriver.ProcessResult run = clang.runExecutable(result.outputExecutable());
        assertEquals(0, run.exitCode(), () -> "Unexpected exit code " + run.exitCode() + ":\n" + run.output());
    }
}
