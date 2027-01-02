package com.mar.compiler;

import com.mar.compiler.codegen.llvm.ClangDriver;
import com.mar.compiler.codegen.llvm.LlvmNativeBackend;
import com.mar.compiler.driver.BuildCache;
import com.mar.compiler.driver.MarLibArchive;
import com.mar.compiler.driver.MarProjectCompiler;
import com.mar.compiler.driver.PackManifest;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
		if ("init".equals(command)) {
			return handleInit(args);
		}
		if ("precompile-stdlib".equals(command)) {
			return handlePrecompileStdlib(args);
		}

		Path inputPath = null;
		Path outputFile = null;
		Path sourceRoot = null;
		Path stdlibDir = null;
		Path stdlibArchive = null;
		String entryModule = null;
		String targetTriple = null;
		String explicitName = null;
		String explicitVersion = null;
		LlvmNativeBackend.OptLevel explicitOptLevel = null;
		boolean useCache = true;
		boolean verifyIr = false;
		boolean useFastLinker = true;
		boolean reportTimings = false;
		List<String> cliLibSpecs = new ArrayList<>();
		List<String> cliLinks = new ArrayList<>();
		List<String> cliResourceDirs = new ArrayList<>();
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
				case "--stdlib-lib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing archive path after --stdlib-lib");
						return 1;
					}
					stdlibArchive = Path.of(args[++i]);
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
				case "--lib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing path, directory, or glob after --lib");
						return 1;
					}
					cliLibSpecs.add(args[++i]);
				}
				case "-l", "--link" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing library name after " + arg);
						return 1;
					}
					cliLinks.add(args[++i]);
				}
				case "--resources" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --resources");
						return 1;
					}
					cliResourceDirs.add(args[++i]);
				}
				case "--name" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing package name after --name");
						return 1;
					}
					explicitName = args[++i];
				}
				case "--version" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing version after --version");
						return 1;
					}
					explicitVersion = args[++i];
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
					if (inputPath == null) {
						inputPath = Path.of(arg);
					} else {
						System.err.println("Unexpected argument: " + arg);
						return 1;
					}
				}
			}
		}

		long jvmUptimeBeforeCompileMs = ManagementFactory.getRuntimeMXBean().getUptime();
		TargetLayout targetLayout = targetTriple != null
				? TargetLayout.forPlatform(TargetPlatform.fromTriple(targetTriple))
				: TargetLayout.DEFAULT_64BIT;
		ClangDriver clangDriver = new ClangDriver();
		MarProjectCompiler compiler = new MarProjectCompiler(targetLayout, new LlvmNativeBackend(), clangDriver, stdlibDir).setExplicitStdlibArchive(stdlibArchive);

		Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();

		PackManifest manifest = null;
		try {
			if (inputPath != null) {
				Path resolvedInput = PackManifest.resolvePathFrom(cwd, inputPath.toString());
				if (Files.isDirectory(resolvedInput)) {
					Path candidate = resolvedInput.resolve(PackManifest.FILE_NAME);
					if (Files.isRegularFile(candidate)) {
						manifest = PackManifest.load(candidate);
						inputPath = null;
					}
				} else if (resolvedInput.getFileName() != null
						&& PackManifest.FILE_NAME.equals(resolvedInput.getFileName().toString())) {
					manifest = PackManifest.load(resolvedInput);
					inputPath = null;
				} else {
					Optional<Path> ancestorPack = PackManifest.findInDirectoryOrAncestors(resolvedInput);
					if (ancestorPack.isPresent()) {
						manifest = PackManifest.load(ancestorPack.get());
					}
				}
			} else if ("build".equals(command) || "run".equals(command) || "pack".equals(command)) {
				Optional<Path> found = PackManifest.findInDirectoryOrAncestors(cwd);
				if (found.isPresent()) {
					manifest = PackManifest.load(found.get());
				}
			}
		} catch (PackManifest.InvalidManifestException e) {
			System.err.println("Manifest error: " + e.getMessage());
			return 1;
		}

		List<Path> resolvedLibs;
		List<String> resolvedLinks;
		List<Path> resolvedResourceDirs;
		try {
			Set<Path> libSet = new LinkedHashSet<>();
			if (manifest != null) {
				libSet.addAll(manifest.resolveDependencyArchives());
			}
			libSet.addAll(PackManifest.expandLibrarySpecs(cwd, cliLibSpecs));
			resolvedLibs = new ArrayList<>(libSet);

			Set<String> linkSet = new LinkedHashSet<>();
			if (manifest != null) {
				linkSet.addAll(manifest.links());
			}
			linkSet.addAll(cliLinks);
			resolvedLinks = new ArrayList<>(linkSet);

			Set<Path> resDirSet = new LinkedHashSet<>();
			if (manifest != null) {
				resDirSet.addAll(manifest.resolveResourceDirs());
			} else {
				Path defaultRes = cwd.resolve(PackManifest.DEFAULT_RESOURCES_DIR).normalize();
				if (Files.isDirectory(defaultRes)) {
					resDirSet.add(defaultRes);
				}
			}
			for (String rawRes : cliResourceDirs) {
				Path dir = PackManifest.resolvePathFrom(cwd, rawRes);
				if (!Files.isDirectory(dir)) {
					throw new PackManifest.InvalidManifestException("Resource directory not found: " + dir);
				}
				resDirSet.add(dir);
			}
			resolvedResourceDirs = new ArrayList<>(resDirSet);
		} catch (PackManifest.InvalidManifestException e) {
			System.err.println("Manifest/dependency error: " + e.getMessage());
			return 1;
		}

		if ("pack".equals(command)) {
			return handlePack(
					compiler, manifest, sourceRoot, outputFile, explicitName, explicitVersion,
					explicitOptLevel, useCache, verifyIr, useFastLinker, reportTimings,
					resolvedLibs, resolvedLinks, resolvedResourceDirs, jvmUptimeBeforeCompileMs, cwd
			);
		}

		if ("build".equals(command) && inputPath == null && manifest != null && manifest.kind() == PackManifest.PackageKind.MARLIB) {
			return handlePack(
					compiler, manifest, sourceRoot, outputFile, explicitName, explicitVersion,
					explicitOptLevel, useCache, verifyIr, useFastLinker, reportTimings,
					resolvedLibs, resolvedLinks, resolvedResourceDirs, jvmUptimeBeforeCompileMs, cwd
			);
		}

		Path effectiveInput = inputPath;
		Path effectiveSourceRoot = sourceRoot;
		Path effectiveOutput = outputFile;
		LlvmNativeBackend.OptLevel effectiveOpt = explicitOptLevel;

		if (effectiveInput == null && manifest != null) {
			Optional<Path> entryOpt = manifest.resolveEntryFile();
			if (entryOpt.isEmpty()) {
				System.err.println("Manifest '" + manifest.manifestFile() + "' does not specify a valid package.entry.");
				return 1;
			}
			effectiveInput = entryOpt.get();
			if (effectiveSourceRoot == null) {
				effectiveSourceRoot = manifest.resolveSourceRoot();
			}
			if (effectiveOutput == null && "build".equals(command)) {
				effectiveOutput = manifest.resolveDefaultOutputArtifact();
			}
			if (effectiveOpt == null && "build".equals(command)) {
				effectiveOpt = manifest.optLevel();
			}
		} else if (effectiveInput != null && manifest != null && effectiveSourceRoot == null) {
			Path absIn = effectiveInput.toAbsolutePath().normalize();
			Path mSrc = manifest.resolveSourceRoot();
			if (absIn.startsWith(mSrc) && Files.isDirectory(mSrc)) {
				effectiveSourceRoot = mSrc;
			}
		}

		if (effectiveInput == null) {
			printUsage();
			return 1;
		}

		Path finalInput = effectiveInput;
		Path finalSourceRoot = effectiveSourceRoot;
		Path finalOutput = effectiveOutput;
		LlvmNativeBackend.OptLevel finalOpt = effectiveOpt;

		return switch (command) {
			case "ir" -> handleIr(compiler, finalInput, finalSourceRoot, entryModule);
			case "build" -> {
				MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions.forBuild(finalOpt)
						.withUseCache(useCache)
						.withVerifyIr(verifyIr)
						.withUseFastLinker(useFastLinker)
						.withReportTimings(reportTimings)
						.withLibraryPaths(resolvedLibs)
						.withExtraLinks(resolvedLinks)
						.withResourceDirs(resolvedResourceDirs);
				yield handleBuild(compiler, finalInput, finalSourceRoot, finalOutput, entryModule, options, jvmUptimeBeforeCompileMs);
			}
			case "run" -> {
				MarProjectCompiler.BuildOptions options = MarProjectCompiler.BuildOptions.forRun(finalOpt)
						.withUseCache(useCache)
						.withVerifyIr(verifyIr)
						.withUseFastLinker(useFastLinker)
						.withReportTimings(reportTimings)
						.withLibraryPaths(resolvedLibs)
						.withExtraLinks(resolvedLinks)
						.withResourceDirs(resolvedResourceDirs);
				yield handleRun(compiler, clangDriver, finalInput, finalSourceRoot, programArgs, entryModule, options, jvmUptimeBeforeCompileMs);
			}
			default -> {
				System.err.println("Unknown command: " + command);
				printUsage();
				yield 1;
			}
		};
	}

	private static int handleInit(String[] args) {
		Path targetDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
		String name = null;
		PackManifest.PackageKind kind = PackManifest.PackageKind.BIN;
		for (int i = 1; i < args.length; i++) {
			String arg = args[i];
			switch (arg) {
				case "--lib", "--marlib" -> kind = PackManifest.PackageKind.MARLIB;
				case "--bin" -> kind = PackManifest.PackageKind.BIN;
				case "--name" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing name after --name");
						return 1;
					}
					name = args[++i];
				}
				default -> {
					if (arg.startsWith("-")) {
						System.err.println("Unknown init option: " + arg);
						return 1;
					}
					targetDir = PackManifest.resolvePathFrom(targetDir, arg);
				}
			}
		}
		try {
			PackManifest created = PackManifest.writeDefault(targetDir, name, kind);
			System.out.println("Initialized Mar " + created.kind().yamlName() + " project: " + created.manifestFile());
			return 0;
		} catch (Exception e) {
			System.err.println("Init failed: " + e.getMessage());
			return 1;
		}
	}

	private static int handlePrecompileStdlib(String[] args) {
		Path outputFile = null;
		Path stdlibDir = null;
		String targetTriple = null;
		LlvmNativeBackend.OptLevel optLevel = LlvmNativeBackend.OptLevel.O2;
		boolean useCache = true;
		boolean verifyIr = false;
		boolean reportTimings = false;

		for (int i = 1; i < args.length; i++) {
			String arg = args[i];
			switch (arg) {
				case "-o" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing path after -o");
						return 1;
					}
					outputFile = Path.of(args[++i]);
				}
				case "--stdlib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --stdlib");
						return 1;
					}
					stdlibDir = Path.of(args[++i]);
				}
				case "--target" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing target triple after --target");
						return 1;
					}
					targetTriple = args[++i];
				}
				case "-O0" -> optLevel = LlvmNativeBackend.OptLevel.O0;
				case "-O1" -> optLevel = LlvmNativeBackend.OptLevel.O1;
				case "-O2" -> optLevel = LlvmNativeBackend.OptLevel.O2;
				case "-O3" -> optLevel = LlvmNativeBackend.OptLevel.O3;
				case "--no-cache" -> useCache = false;
				case "--verify-ir" -> verifyIr = true;
				case "--timings" -> reportTimings = true;
				default -> {
					System.err.println("Unknown precompile-stdlib option: " + arg);
					return 1;
				}
			}
		}

		long jvmUptime = ManagementFactory.getRuntimeMXBean().getUptime();
		TargetLayout targetLayout = targetTriple != null
				? TargetLayout.forPlatform(TargetPlatform.fromTriple(targetTriple))
				: TargetLayout.DEFAULT_64BIT;
		MarProjectCompiler compiler = new MarProjectCompiler(targetLayout, new LlvmNativeBackend(), new ClangDriver(), stdlibDir);
		MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions.forBuild(optLevel)
				.withUseCache(useCache)
				.withVerifyIr(verifyIr)
				.withReportTimings(reportTimings);

		MarProjectCompiler.LibraryBuildResult res = compiler.precompileStdlib(stdlibDir, outputFile, opts);
		if (!res.succeeded()) {
			res.errors().forEach(System.err::println);
			return 1;
		}
		System.out.println("Precompiled marstdlib (" + res.modules().size() + " modules): " + res.outputArchive().toAbsolutePath());
		if (reportTimings && res.timings() != null) {
			System.err.print(res.timings().formatSummary(jvmUptime, null));
		}
		return 0;
	}

	private static int handlePack(
			MarProjectCompiler compiler,
			PackManifest manifest,
			Path explicitSourceRoot,
			Path explicitOutput,
			String explicitName,
			String explicitVersion,
			LlvmNativeBackend.OptLevel explicitOpt,
			boolean useCache,
			boolean verifyIr,
			boolean useFastLinker,
			boolean reportTimings,
			List<Path> resolvedLibs,
			List<String> resolvedLinks,
			List<Path> resolvedResourceDirs,
			long jvmUptime,
			Path cwd
	) {
		Path srcRoot = explicitSourceRoot != null
				? PackManifest.resolvePathFrom(cwd, explicitSourceRoot.toString())
				: (manifest != null ? manifest.resolveSourceRoot() : cwd.resolve("src"));
		String pkgName = explicitName != null
				? explicitName
				: (manifest != null ? manifest.name() : (cwd.getFileName() != null ? cwd.getFileName().toString() : "library"));
		String pkgVersion = explicitVersion != null
				? explicitVersion
				: (manifest != null ? manifest.version() : "0.1.0");
		Path outArchive;
		if (explicitOutput != null) {
			outArchive = PackManifest.resolvePathFrom(cwd, explicitOutput.toString());
		} else if (manifest != null) {
			String fileName = pkgName.endsWith(MarLibArchive.EXTENSION) ? pkgName : pkgName + MarLibArchive.EXTENSION;
			outArchive = manifest.resolveOutDir().resolve(fileName).normalize();
		} else {
			String fileName = pkgName.endsWith(MarLibArchive.EXTENSION) ? pkgName : pkgName + MarLibArchive.EXTENSION;
			outArchive = cwd.resolve("build").resolve(fileName).normalize();
		}

		LlvmNativeBackend.OptLevel opt = explicitOpt != null
				? explicitOpt
				: (manifest != null ? manifest.optLevel() : LlvmNativeBackend.OptLevel.O2);
		MarProjectCompiler.BuildOptions opts = MarProjectCompiler.BuildOptions.forBuild(opt)
				.withUseCache(useCache)
				.withVerifyIr(verifyIr)
				.withUseFastLinker(useFastLinker)
				.withReportTimings(reportTimings)
				.withLibraryPaths(resolvedLibs)
				.withExtraLinks(resolvedLinks);

		MarProjectCompiler.LibraryBuildResult res = compiler.buildMarLib(
				pkgName, pkgVersion, srcRoot, List.of(), resolvedResourceDirs, outArchive, opts
		);
		if (!res.succeeded()) {
			res.errors().forEach(System.err::println);
			return 1;
		}
		System.out.println("Packed: " + res.outputArchive().toAbsolutePath());
		if (reportTimings && res.timings() != null) {
			System.err.print(res.timings().formatSummary(jvmUptime, null));
		}
		return 0;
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
		try {
			if (finalOut.toAbsolutePath().getParent() != null) {
				Files.createDirectories(finalOut.toAbsolutePath().getParent());
			}
		} catch (Exception e) {
			System.err.println("Failed to create output directory: " + e.getMessage());
			return 1;
		}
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
		Path stdlibArchive = null;
		Path cacheDir = null;
		long debounceMs = 180L;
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
				case "--stdlib-lib" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing archive path after --stdlib-lib");
						return 1;
					}
					stdlibArchive = Path.of(args[++i]);
				}
				case "--cache-dir" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing directory after --cache-dir");
						return 1;
					}
					cacheDir = Path.of(args[++i]);
				}
				case "--keep-cache" -> cleanCacheOnExit = false;
				case "--debounce-ms" -> {
					if (i + 1 >= args.length) {
						System.err.println("Missing milliseconds after --debounce-ms");
						return 1;
					}
					try {
						debounceMs = Math.max(0L, Long.parseLong(args[++i]));
					} catch (NumberFormatException e) {
						System.err.println("Invalid debounce value: " + args[i]);
						return 1;
					}
				}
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
						BuildCache.clearTransientCacheBestEffort(effectiveCacheDir);
					}
				}
				: null;
		Thread shutdownHook = cleanupCache != null ? new Thread(cleanupCache, "mar-lsp-cache-cleanup") : null;
		if (shutdownHook != null) {
			Runtime.getRuntime().addShutdownHook(shutdownHook);
		}

		MarWorkspaceService workspace = new MarWorkspaceService(
				new MarProjectCompiler(TargetLayout.DEFAULT_64BIT, new LlvmNativeBackend(), new ClangDriver(), stdlibDir)
						.setExplicitStdlibArchive(stdlibArchive),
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
						return new MarLspServer(transport, workspace, cleanupCache, debounceMs).run();
					}
				}
			} else {
				try (LspTransport transport = new StdioLspTransport()) {
					return new MarLspServer(transport, workspace, cleanupCache, debounceMs).run();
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
				}
			}
		}
	}

	private static void printUsage() {
		System.err.println("""
                Usage:
                  mar init  [--bin | --lib] [--name <name>] [dir]
                  mar build [<file.mar|dir|pack.yml>] [-o <output>] [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--lib <path|dir|glob>] [-l <link>] [--resources <dir>] [--target <triple>] [--no-cache] [--verify-ir] [--no-lld] [--timings]
                  mar run   [<file.mar|dir|pack.yml>] [-O0|-O1|-O2|-O3] [--src <dir>] [--stdlib <dir>] [--lib <path|dir|glob>] [-l <link>] [--no-cache] [--verify-ir] [--no-lld] [--timings] [-- <args...>]
                  mar pack  [<dir|pack.yml>] [-o <output.marlib>] [--src <dir>] [--resources <dir>] [--name <name>] [--version <ver>] [--lib <path|dir|glob>] [-l <link>] [-O0|-O1|-O2|-O3] [--stdlib <dir>] [--target <triple>]
                  mar precompile-stdlib [-o <marstdlib.marlib>] [-O0|-O1|-O2|-O3] [--stdlib <dir>] [--target <triple>] [--no-cache] [--timings]
                  mar ir    <file.mar> [--src <dir>] [--stdlib <dir>] [--target <triple>]
                  mar lsp   [--stdio | --socket <port>] [--src <dir>] [--stdlib <dir>] [--stdlib-lib <marstdlib.marlib>] [--debounce-ms <ms>] [--keep-cache] [--cache-dir <dir>]

                Defaults:
                  run   uses -O0 (fast dev compile) with on-disk .obj/.exe cache
                  build uses -O2 (optimized binary or .marlib when pack.yml has kind: marlib)
                """);
	}
}
