package com.mar.compiler;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.lsp.LspTransport;
import com.mar.compiler.lsp.MarLspServer;
import com.mar.compiler.lsp.MarWorkspaceService;
import com.mar.compiler.lsp.NioSocketLspTransport;
import com.mar.compiler.lsp.StdioLspTransport;
import com.mar.compiler.semantic.type.TargetLayout;
import com.mar.compiler.semantic.type.TargetPlatform;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

public final class Main {

	public static void main(String[] args) {
		int exitCode = run(args);
		if (exitCode != 0) {
			System.exit(exitCode);
		}
	}

	public static int run(String[] args) {
		if (args.length < 1) {
			printUsage();
			return 1;
		}

		String command = args[0];
		if ("lsp".equals(command)) {
			return handleLsp(args);
		}
		if (args.length < 2) {
			printUsage();
			return 1;
		}
		Path inputFile = null;
		Path outputFile = null;
		Path sourceRoot = null;
		Path stdlibDir = null;
		String entryModule = null;
		String targetTriple = null;
		LlvmNativeBackend.OptLevel explicitOptLevel = null;
		boolean useCache = true;
		boolean verifyIr = false;
		boolean useFastLinker = true;
		boolean reportTimings = false;
		List<String> programArgs = new ArrayList<>();

		for (int i = 1; i < args.length; i++) {
			String arg = args[i];
			if ("--".equals(arg)) {
				programArgs.addAll(Arrays.asList(args).subList(i + 1, args.length));
				break;
			}
			switch (arg) {
				case "-o" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing path after -o");
						return 1;
					}
					outputFile = Path.of(args[++i]);
				}
				case "--src" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --src");
						return 1;
					}
					sourceRoot = Path.of(args[++i]);
				}
				case "--stdlib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --stdlib");
						return 1;
					}
					stdlibDir = Path.of(args[++i]);
				}
				case "--entry" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing module name after --entry");
						return 1;
					}
					entryModule = args[++i];
				}
				case "--target" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing target triple after --target");
						return 1;
					}
					targetTriple = args[++i];
				}
				case "-O0" -> explicitOptLevel = LlvmNativeBackend.OptLevel.O0;
				case "-O1" -> explicitOptLevel = LlvmNativeBackend.OptLevel.O1;
				case "-O2" -> explicitOptLevel = LlvmNativeBackend.OptLevel.O2;
				case "-O3" -> explicitOptLevel = LlvmNativeBackend.OptLevel.O3;
				case "--no-cache" -> useCache = false;
				case "--verify-ir" -> verifyIr = true;
				case "--no-lld" -> useFastLinker = false;
				case "--timings" -> reportTimings = true;
				default -> {
					if (arg.startsWith("-")) {
						System.err.println("Unknown option: " + arg);
						return 1;
					}
					if (inputFile == null) {
						inputFile = Path.of(arg);
					} else {
						System.err.println("Unexpected argument: " + arg);
						return 1;
					}
				}
			}
		}

		if (inputFile == null) {
			printUsage();
			return 1;
		}

		long jvmUptimeBeforeCompileMs = ManagementFactory.getRuntimeMXBean().getUptime();
		TargetLayout targetLayout = targetTriple != null
				? TargetLayout.forPlatform(TargetPlatform.fromTriple(targetTriple))
				: TargetLayout.DEFAULT_64BIT;
		ClangDriver clangDriver = new ClangDriver();
		MarProjectCompiler compiler = new MarProjectCompiler(targetLayout, new LlvmNativeBackend(), clangDriver, stdlibDir);

		return switch (command) {
			case "ir" -> handleIr(compiler, inputFile, sourceRoot, entryModule);
			case "build" -> {
				MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions.forBuild(explicitOptLevel)
						.withUseCache(useCache)
						.withVerifyIr(verifyIr)
						.withUseFastLinker(useFastLinker)
						.withReportTimings(reportTimings);
				yield handleBuild(compiler, inputFile, sourceRoot, outputFile, entryModule, options, jvmUptimeBeforeCompileMs);
			}
			case "run" -> {
				MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions.forRun(explicitOptLevel)
						.withUseCache(useCache)
						.withVerifyIr(verifyIr)
						.withUseFastLinker(useFastLinker)
						.withReportTimings(reportTimings);
				yield handleRun(compiler, clangDriver, inputFile, sourceRoot, programArgs, entryModule, options, jvmUptimeBeforeCompileMs);
			}
			default -> {
				System.err.println("Unknown command: " + command);
				printUsage();
				yield 1;
			}
		};
	}

	private static int handleIr(MarProjectCompiler compiler, Path inputFile, Path sourceRoot, String entryModule) {
		MarProjectCompiler.CompilationResult res = compiler.emitIr(inputFile, sourceRoot, entryModule);
		if (!res.succeeded()) {
			res.errors().forEach(System.err::println);
			return 1;
		}
		for (MarProjectCompiler.CompiledModule mod : res.modules()) {
			System.out.println("; ===== Module: " + mod.moduleId().qualifiedName() + " =====");
			System.out.println(mod.llvmIr());
		}
		return 0;
	}

	private static int handleBuild(
			MarProjectCompiler compiler,
			Path inputFile,
			Path sourceRoot,
			Path outputFile,
			String entryModule,
			MarProjectCompiler.BuildOptions options,
			long jvmUptimeBeforeCompileMs
	) {
		Path finalOut = outputFile != null ? outputFile : defaultExecutablePath(inputFile);
		MarProjectCompiler.CompilationResult res = compiler.buildExecutable(inputFile, sourceRoot, finalOut, entryModule, options);
		if (!res.succeeded()) {
			res.errors().forEach(System.err::println);
			return 1;
		}
		System.out.println("Built: " + res.outputExecutable().toAbsolutePath());
		if (options.reportTimings() && res.timings() != null) {
			System.err.print(res.timings().formatSummary(jvmUptimeBeforeCompileMs, null));
		}
		return 0;
	}

	private static int handleRun(
			MarProjectCompiler compiler,
			ClangDriver driver,
			Path inputFile,
			Path sourceRoot,
			List<String> programArgs,
			String entryModule,
			MarProjectCompiler.BuildOptions options,
			long jvmUptimeBeforeCompileMs
	) {
		Path tempDir = null;
		try {
			MarProjectCompiler.CompilationResult res;
			if (options.useCache() && options.allowCachedExecutable()) {
				res = compiler.compileForRun(inputFile, sourceRoot, entryModule, options);
			} else {
				tempDir = Files.createTempDirectory("mar-run-");
				Path exe = tempDir.resolve("app");
				res = compiler.buildExecutable(inputFile, sourceRoot, exe, entryModule, options);
			}
			if (!res.succeeded()) {
				res.errors().forEach(System.err::println);
				return 1;
			}
			long tRunStart = System.nanoTime();
			int exitCode = driver.runExecutableInteractive(
					res.outputExecutable(),
					System.out,
					System.err,
					programArgs.toArray(String[]::new)
			);
			long runNanos = System.nanoTime() - tRunStart;
			if (options.reportTimings() && res.timings() != null) {
				System.err.print(res.timings().formatSummary(jvmUptimeBeforeCompileMs, runNanos));
			}
			return exitCode;
		} catch (Exception e) {
			System.err.println("Run failed: " + e.getMessage());
			return 1;
		} finally {
			if (tempDir != null) {
				try (var walk = Files.walk(tempDir)) {
					walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
						try {
							Files.deleteIfExists(p);
						} catch (Exception ignored) {
						}
					});
				} catch (Exception ignored) {
				}
			}
		}
	}

	private static Path defaultExecutablePath(Path inputFile) {
		String name = inputFile.getFileName().toString();
		if (name.endsWith(".mar")) {
			name = name.substring(0, name.length() - 4);
		}
		return inputFile.toAbsolutePath().normalize().resolveSibling(name);
	}

	private static int handleLsp(String[] args) {
		Integer socketPort = null;
		Path sourceRoot = null;
		Path stdlibDir = null;
		Path cacheDir = null;
		boolean cleanCacheOnExit = true;
		for (int i = 1; i < args.length; i++) {
			String arg = args[i];
			switch (arg) {
				case "--stdio" -> socketPort = null;
				case "--socket" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing port number after --socket");
						return 1;
					}
					try {
						socketPort = Integer.parseInt(args[++i]);
					} catch (NumberFormatException e) {
						System.err.println("Invalid port number: " + args[i]);
						return 1;
					}
				}
				case "--src" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --src");
						return 1;
					}
					sourceRoot = Path.of(args[++i]);
				}
				case "--stdlib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --stdlib");
						return 1;
					}
					stdlibDir = Path.of(args[++i]);
				}
				case "--cache-dir" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --cache-dir");
						return 1;
					}
					cacheDir = Path.of(args[++i]);
				}
				case "--keep-cache" -> cleanCacheOnExit = false;
				default -> {
					System.err.println("Unknown lsp option: " + arg);
					return 1;
				}
			}
		}

		Path effectiveCacheDir = BuildCache.resolveCacheRoot(
				cacheDir,
				System.getenv(BuildCache.ENV_CACHE_DIR),
				System.getProperty("user.home")
		);
		AtomicBoolean cleaned = new AtomicBoolean(false);
		Runnable cleanupCache = cleanCacheOnExit
				? () -> {
					if (cleaned.compareAndSet(false, true)) {
						BuildCache.clearCacheDirectoryBestEffort(effectiveCacheDir);
					}
				}
				: null;
		Thread shutdownHook = cleanupCache != null ? new Thread(cleanupCache, "mar-lsp-cache-cleanup") : null;
		if (shutdownHook != null) {
			Runtime.getRuntime().addShutdownHook(shutdownHook);
		}

		MarWorkspaceService workspace = new MarWorkspaceService(
				new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver(), stdlibDir),
				sourceRoot
		);
		try {
			if (socketPort != null) {
				try (NioSocketLspTransport.Listener listener = new NioSocketLspTransport.Listener(socketPort)) {
					System.err.println("mar-lsp listening on 127.0.0.1:" + listener.boundPort());
					try (NioSocketLspTransport transport = listener.accept()) {
						if (transport == null) {
							return 0;
						}
						return new MarLspServer(transport, workspace, cleanupCache).run();
					}
				}
			} else {
				try (LspTransport transport = new StdioLspTransport()) {
					return new MarLspServer(transport, workspace, cleanupCache).run();
				}
			}
		} catch (Exception e) {
			System.err.println("LSP server failed: " + e.getMessage());
			return 1;
		} finally {
			if (cleanupCache != null) {
				cleanupCache.run();
			}
			if (shutdownHook != null) {
				try {
					Runtime.getRuntime().removeShutdownHook(shutdownHook);
				} catch (IllegalStateException ignored) {
					// JVM shutdown already in progress
				}
			}
		}
	}

	private static void printUsage() {
		System.err.println("""
                Usage:
                  mar build <file.mar> [-o <output>] [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--target <triple>] [--no-cache] [--verify-ir] [--no-lld] [--timings]
                  mar run   <file.mar> [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--no-cache] [--verify-ir] [--no-lld] [--timings] [-- <args...>]
                  mar ir    <file.mar> [--src <dir>] [--stdlib <dir>] [--target <triple>]
                  mar lsp   [--stdio | --socket <port>] [--src <dir>] [--stdlib <dir>] [--keep-cache] [--cache-dir <dir>]

                Defaults:
                  run   uses -O0 (fast dev compile) with on-disk .obj/.exe cache
                  build uses -O2 (optimized binary) with on-disk .obj cache
                """);
	}
}
