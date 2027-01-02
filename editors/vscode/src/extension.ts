import * as net from "net";
import * as path from "path";
import * as vscode from "vscode";
import {
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
  State,
  StreamInfo,
} from "vscode-languageclient/node";

type OptLevel = "-O0" | "-O1" | "-O2" | "-O3";

interface MarCompileTimings {
  parseAndDiscoverMs: number;
  semanticAndFlowMs: number;
  irCodegenMs: number;
  objEmitMs: number;
  linkMs: number;
  totalMs: number;
  totalModules: number;
  irCacheHits: number;
  objectCacheHits: number;
  executableCacheHit: boolean;
  manifestCacheHit: boolean;
  reusedLspAnalysis: boolean;
  linkerUsed: string;
  optLevel: string;
  summary: string;
}

interface MarCompileResponse {
  succeeded: boolean;
  executable?: string | null;
  optLevel?: string;
  errors?: string[];
  timings?: MarCompileTimings | null;
}

let client: LanguageClient | undefined;
let outputChannel: vscode.OutputChannel | undefined;
let lifecycleChain: Promise<void> = Promise.resolve();
let runTerminal: vscode.Terminal | undefined;

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  outputChannel = vscode.window.createOutputChannel("Mar Language Server");
  context.subscriptions.push(outputChannel);

  context.subscriptions.push(
    vscode.commands.registerCommand("mar.restartServer", () =>
      enqueue(() => restartClient())
    )
  );

  context.subscriptions.push(
    vscode.commands.registerCommand("mar.runFile", () => runCompilerCommand("run")),
    vscode.commands.registerCommand("mar.runFileWithOptimization", () =>
      runFileWithOptimizationPrompt()
    ),
    vscode.commands.registerCommand("mar.buildFile", () => runCompilerCommand("build")),
    vscode.commands.registerCommand("mar.precompileStdlib", () => runPrecompileStdlibCommand())
  );

  context.subscriptions.push(
    vscode.workspace.onDidChangeConfiguration((event) => {
      if (
        (event.affectsConfiguration("mar.lsp") &&
          !event.affectsConfiguration("mar.lsp.trace.server")) ||
        event.affectsConfiguration("mar.stdlib")
      ) {
        enqueue(() => restartClient());
      }
    })
  );

  context.subscriptions.push(
    vscode.window.onDidCloseTerminal((closed) => {
      if (closed === runTerminal) {
        runTerminal = undefined;
      }
    })
  );

  await enqueue(() => startClient());
}

export function deactivate(): Promise<void> {
  return enqueue(() => stopClient());
}

function enqueue(task: () => Promise<void>): Promise<void> {
  lifecycleChain = lifecycleChain.then(task, task);
  return lifecycleChain;
}

async function restartClient(): Promise<void> {
  await stopClient();
  await startClient();
}

async function stopClient(): Promise<void> {
  if (!client) {
    return;
  }
  const active = client;
  client = undefined;
  try {
    await active.stop();
  } catch (err) {
    outputChannel?.appendLine(`Error stopping Mar LSP client: ${formatError(err)}`);
  }
}

async function startClient(): Promise<void> {
  const config = vscode.workspace.getConfiguration("mar.lsp");
  if (!config.get<boolean>("enabled", true)) {
    outputChannel?.appendLine("Mar LSP client is disabled by configuration.");
    return;
  }

  const workspaceFolder = vscode.workspace.workspaceFolders?.[0];
  const cwd = workspaceFolder?.uri.fsPath;
  const transport = config.get<string>("transport", "stdio");

  const serverOptions = buildServerOptions(config, transport, cwd);
  const clientOptions: LanguageClientOptions = {
    documentSelector: [{ scheme: "file", language: "mar" }],
    outputChannel,
    synchronize: {
      fileEvents: [
        vscode.workspace.createFileSystemWatcher("**/*.mar"),
        vscode.workspace.createFileSystemWatcher("**/pack.yml"),
      ],
    },
  };

  const instance = new LanguageClient(
    "mar.lsp",
    "Mar Language Server",
    serverOptions,
    clientOptions
  );
  client = instance;

  try {
    await instance.start();
    outputChannel?.appendLine(`Mar LSP client connected (${transport} mode).`);
  } catch (err) {
    if (client === instance) {
      client = undefined;
    }
    const detail = formatError(err);
    outputChannel?.appendLine(`Failed to start Mar LSP client: ${detail}`);
    const action = await vscode.window.showErrorMessage(
      `Failed to start Mar Language Server (${transport}): ${detail}`,
      "Open Settings"
    );
    if (action === "Open Settings") {
      await vscode.commands.executeCommand("workbench.action.openSettings", "mar.lsp");
    }
  }
}

function buildServerOptions(
  config: vscode.WorkspaceConfiguration,
  transport: string,
  cwd: string | undefined
): ServerOptions {
  if (transport === "socket") {
    const host = config.get<string>("socketHost", "127.0.0.1");
    const port = config.get<number>("socketPort", 5007);
    outputChannel?.appendLine(`Connecting to Mar LSP at ${host}:${port}...`);

    return () =>
      new Promise<StreamInfo>((resolve, reject) => {
        const socket = net.connect({ host, port });

        const onConnect = () => {
          socket.removeListener("error", onStartupError);
          resolve({ writer: socket, reader: socket });
        };

        const onStartupError = (err: Error) => {
          socket.removeListener("connect", onConnect);
          socket.destroy();
          reject(err);
        };

        socket.once("connect", onConnect);
        socket.once("error", onStartupError);
      });
  }

  const command = config.get<string>("command", "mar");
  const extraArgs = config.get<string[]>("args", []);
  const rawSourceRoot = config.get<string>("sourceRoot", "").trim();
  const debounceMs = Math.max(0, Math.floor(config.get<number>("diagnosticsDebounceMs", 180)));
  const stdlibConfig = vscode.workspace.getConfiguration("mar.stdlib");
  const resolvedStdlibDir = resolveConfiguredPath(stdlibConfig.get<string>("path", ""), cwd);
  const resolvedStdlibArchive = resolveConfiguredPath(stdlibConfig.get<string>("marlib", ""), cwd);

  const args = [...extraArgs, "lsp", "--stdio"];
  if (rawSourceRoot.length > 0) {
    const resolvedRoot = resolveConfiguredPath(rawSourceRoot, cwd);
    if (resolvedRoot) {
      args.push("--src", resolvedRoot);
    }
  }
  if (resolvedStdlibDir) {
    args.push("--stdlib", resolvedStdlibDir);
  }
  if (resolvedStdlibArchive) {
    args.push("--stdlib-lib", resolvedStdlibArchive);
  }
  args.push("--debounce-ms", String(debounceMs));

  outputChannel?.appendLine(`Starting Mar LSP: ${command} ${args.join(" ")}`);
  return {
    run: { command, args, options: cwd ? { cwd } : undefined },
    debug: { command, args, options: cwd ? { cwd } : undefined },
  };
}

function formatError(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

async function runFileWithOptimizationPrompt(): Promise<void> {
  const defaultOpt = getConfiguredOptLevel("run");
  const picks: Array<vscode.QuickPickItem & { opt: OptLevel }> = [
    { label: "-O0", description: "Fastest compile time (dev default)", opt: "-O0" },
    { label: "-O1", description: "Basic LLVM optimizations", opt: "-O1" },
    { label: "-O2", description: "Standard LLVM optimizations", opt: "-O2" },
    { label: "-O3", description: "Aggressive LLVM optimizations", opt: "-O3" },
  ];
  const chosen = await vscode.window.showQuickPick(picks, {
    placeHolder: `Select optimization level for this run (configured default: ${defaultOpt})`,
  });
  if (!chosen) {
    return;
  }
  await runCompilerCommand("run", chosen.opt);
}

function getConfiguredOptLevel(action: "run" | "build"): OptLevel {
  const marConfig = vscode.workspace.getConfiguration("mar");
  const fallback: OptLevel = action === "run" ? "-O0" : "-O2";
  const key = action === "run" ? "run.optLevel" : "build.optLevel";
  const raw = marConfig.get<string>(key, fallback);
  if (raw === "-O0" || raw === "-O1" || raw === "-O2" || raw === "-O3") {
    return raw;
  }
  return fallback;
}

function lspSupportsMethod(activeClient: LanguageClient, action: "run" | "build"): boolean {
  const caps = activeClient.initializeResult?.capabilities as
    | { experimental?: { marCompileForRun?: boolean; marBuildFile?: boolean } }
    | undefined;
  const exp = caps?.experimental;
  if (!exp) {
    return false;
  }
  return action === "run" ? exp.marCompileForRun === true : exp.marBuildFile === true;
}

async function runCompilerCommand(
  action: "run" | "build",
  optLevelOverride?: OptLevel
): Promise<void> {
  const editor = vscode.window.activeTextEditor;
  if (!editor || editor.document.languageId !== "mar") {
    vscode.window.showWarningMessage("Open a .mar file to run or build.");
    return;
  }
  if (editor.document.uri.scheme !== "file") {
    vscode.window.showWarningMessage("Save the .mar file to disk first.");
    return;
  }
  if (editor.document.isDirty) {
    await editor.document.save();
  }

  const filePath = editor.document.uri.fsPath;
  const fileUri = editor.document.uri.toString();
  const folder = vscode.workspace.getWorkspaceFolder(editor.document.uri);
  const cwd = folder?.uri.fsPath ?? path.dirname(filePath);

  const lspConfig = vscode.workspace.getConfiguration("mar.lsp");
  const marConfig = vscode.workspace.getConfiguration("mar");
  const rawSourceRoot = lspConfig.get<string>("sourceRoot", "").trim();
  const resolvedRoot =
    rawSourceRoot.length > 0
      ? !path.isAbsolute(rawSourceRoot)
        ? path.resolve(cwd, rawSourceRoot)
        : rawSourceRoot
      : undefined;

  const optLevel = optLevelOverride ?? getConfiguredOptLevel(action);
  const useLsp = marConfig.get<boolean>("run.useLsp", true);
  const showTimings = marConfig.get<boolean>("run.showTimings", false);

  const activeClient = client;
  if (
    useLsp &&
    activeClient &&
    activeClient.state === State.Running &&
    lspSupportsMethod(activeClient, action)
  ) {
    const handled = await runViaWarmLsp(
      activeClient,
      action,
      fileUri,
      filePath,
      cwd,
      resolvedRoot,
      optLevel,
      showTimings
    );
    if (handled) {
      return;
    }
  }

  runViaCli(action, filePath, cwd, resolvedRoot, optLevel, showTimings, lspConfig);
}

async function runViaWarmLsp(
  activeClient: LanguageClient,
  action: "run" | "build",
  fileUri: string,
  filePath: string,
  cwd: string,
  resolvedRoot: string | undefined,
  optLevel: OptLevel,
  showTimings: boolean
): Promise<boolean> {
  const method = action === "run" ? "mar/compileForRun" : "mar/buildFile";
  const status = vscode.window.setStatusBarMessage(
    `$(sync~spin) Mar: ${action === "run" ? "Compiling" : "Building"} ${path.basename(filePath)} (${optLevel})...`
  );

  try {
    const params: Record<string, unknown> = {
      uri: fileUri,
      optLevel,
      reportTimings: showTimings,
    };
    if (resolvedRoot) {
      params.sourceRoot = resolvedRoot;
    }

    const res = await activeClient.sendRequest<MarCompileResponse>(method, params);
    status.dispose();

    if (showTimings && res.timings?.summary) {
      outputChannel?.append(res.timings.summary);
    }

    if (!res.succeeded || !res.executable) {
      const errs =
        res.errors && res.errors.length > 0 ? res.errors : ["Compilation failed."];
      outputChannel?.appendLine(
        `[mar ${action}] Failed for ${filePath} (${optLevel}):`
      );
      for (const line of errs) {
        outputChannel?.appendLine(`  ${line}`);
      }
      outputChannel?.show(true);
      vscode.window.showErrorMessage(`Mar ${action} failed: ${errs[0]}`);
      return true;
    }

    const totalMs = res.timings ? `${res.timings.totalMs.toFixed(0)} ms` : "";
    if (action === "build") {
      outputChannel?.appendLine(
        `[mar build] Built ${res.executable} (${res.optLevel ?? optLevel}${totalMs ? `, ${totalMs}` : ""})`
      );
      vscode.window.setStatusBarMessage(
        `$(check) Mar: Built ${path.basename(res.executable)} (${res.optLevel ?? optLevel}${totalMs ? `, ${totalMs}` : ""})`,
        5000
      );
      return true;
    }

    if (totalMs) {
      vscode.window.setStatusBarMessage(
        `$(check) Mar: Compiled in ${totalMs} (${res.optLevel ?? optLevel})`,
        4000
      );
    }

    const terminal = vscode.window.activeTerminal ?? getOrCreateRunTerminal(cwd);
    terminal.show(false);
    terminal.sendText(formatShellCommand(res.executable, []), true);
    return true;
  } catch (err) {
    status.dispose();
    const msg = formatError(err);
    outputChannel?.appendLine(
      `[mar ${action}] Warm LSP compile unavailable (${msg}); falling back to CLI.`
    );
    return false;
  }
}

function runViaCli(
  action: "run" | "build",
  filePath: string,
  cwd: string,
  resolvedRoot: string | undefined,
  optLevel: OptLevel,
  showTimings: boolean,
  lspConfig: vscode.WorkspaceConfiguration
): void {
  const command = lspConfig.get<string>("command", "mar");
  const extraArgs = lspConfig.get<string[]>("args", []);

  const stdlibConfig = vscode.workspace.getConfiguration("mar.stdlib");
  const resolvedStdlibDir = resolveConfiguredPath(stdlibConfig.get<string>("path", ""), cwd);
  const resolvedStdlibArchive = resolveConfiguredPath(stdlibConfig.get<string>("marlib", ""), cwd);

  const args = [...extraArgs, action, filePath, optLevel];
  if (resolvedRoot) {
    args.push("--src", resolvedRoot);
  }
  if (resolvedStdlibDir) {
    args.push("--stdlib", resolvedStdlibDir);
  }
  if (resolvedStdlibArchive) {
    args.push("--stdlib-lib", resolvedStdlibArchive);
  }
  if (showTimings) {
    args.push("--timings");
  }

  const terminal = vscode.window.activeTerminal ?? getOrCreateRunTerminal(cwd);
  terminal.show(false);
  terminal.sendText(formatShellCommand(command, args), true);
}

function getOrCreateRunTerminal(cwd: string): vscode.Terminal {
  if (runTerminal && runTerminal.exitStatus === undefined) {
    return runTerminal;
  }
  runTerminal = vscode.window.createTerminal({ name: "Mar", cwd });
  return runTerminal;
}

function formatShellCommand(command: string, args: string[]): string {
  const shell = (vscode.env.shell || "").toLowerCase();
  const isPowerShell = shell.includes("powershell") || shell.includes("pwsh");
  const isCmd =
    process.platform === "win32" &&
    !isPowerShell &&
    !shell.includes("bash") &&
    !shell.includes("sh");

  if (isPowerShell) {
    const quotePs = (s: string) =>
      /^[A-Za-z0-9_.:\\/-]+$/.test(s) ? s : `'${s.replace(/'/g, "''")}'`;
    const cmdPart = quotePs(command);
    const prefix = cmdPart.startsWith("'") ? `& ${cmdPart}` : cmdPart;
    return [prefix, ...args.map(quotePs)].join(" ");
  }

  if (isCmd) {
    const quoteCmd = (s: string) =>
      /[\s"&|<>^()]/.test(s) ? `"${s.replace(/"/g, '\\"')}"` : s;
    return [quoteCmd(command), ...args.map(quoteCmd)].join(" ");
  }

  const quotePosix = (s: string) =>
    /^[A-Za-z0-9_./:=+-]+$/.test(s) ? s : `'${s.replace(/'/g, "'\\''")}'`;
  return [quotePosix(command), ...args.map(quotePosix)].join(" ");
}

function resolveConfiguredPath(raw: string, cwd: string | undefined): string | undefined {
  const trimmed = (raw || "").trim();
  if (trimmed.length === 0) {
    return undefined;
  }
  return !path.isAbsolute(trimmed) && cwd ? path.resolve(cwd, trimmed) : trimmed;
}

function runPrecompileStdlibCommand(): void {
  const workspaceFolder = vscode.workspace.workspaceFolders?.[0];
  const cwd = workspaceFolder?.uri.fsPath ?? process.cwd();
  const lspConfig = vscode.workspace.getConfiguration("mar.lsp");
  const stdlibConfig = vscode.workspace.getConfiguration("mar.stdlib");
  const command = lspConfig.get<string>("command", "mar");
  const extraArgs = lspConfig.get<string[]>("args", []);
  const resolvedStdlibDir = resolveConfiguredPath(stdlibConfig.get<string>("path", ""), cwd);
  const resolvedStdlibArchive = resolveConfiguredPath(stdlibConfig.get<string>("marlib", ""), cwd);

  const args = [...extraArgs, "precompile-stdlib"];
  if (resolvedStdlibDir) {
    args.push("--stdlib", resolvedStdlibDir);
  }
  if (resolvedStdlibArchive) {
    args.push("-o", resolvedStdlibArchive);
  }
  args.push("--timings");

  const terminal = vscode.window.activeTerminal ?? getOrCreateRunTerminal(cwd);
  terminal.show(false);
  terminal.sendText(formatShellCommand(command, args), true);
}
