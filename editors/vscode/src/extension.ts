import * as net from "net";
import * as path from "path";
import * as vscode from "vscode";
import {
  LanguageClient,
  LanguageClientOptions,
  ServerOptions,
  StreamInfo,
} from "vscode-languageclient/node";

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
      vscode.commands.registerCommand("mar.buildFile", () => runCompilerCommand("build"))
  );

  context.subscriptions.push(
    vscode.workspace.onDidChangeConfiguration((event) => {
      if (
        event.affectsConfiguration("mar.lsp") &&
        !event.affectsConfiguration("mar.lsp.trace.server")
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
      fileEvents: vscode.workspace.createFileSystemWatcher("**/*.mar"),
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

  const args = [...extraArgs, "lsp", "--stdio"];
  if (rawSourceRoot.length > 0) {
    const resolvedRoot =
      !path.isAbsolute(rawSourceRoot) && cwd
        ? path.resolve(cwd, rawSourceRoot)
        : rawSourceRoot;
    args.push("--src", resolvedRoot);
  }

  outputChannel?.appendLine(`Starting Mar LSP: ${command} ${args.join(" ")}`);
  return {
    run: { command, args, options: cwd ? { cwd } : undefined },
    debug: { command, args, options: cwd ? { cwd } : undefined },
  };
}

function formatError(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

async function runCompilerCommand(action: "run" | "build"): Promise<void> {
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
  const folder = vscode.workspace.getWorkspaceFolder(editor.document.uri);
  const cwd = folder?.uri.fsPath ?? path.dirname(filePath);

  const config = vscode.workspace.getConfiguration("mar.lsp");
  const command = config.get<string>("command", "mar");
  const extraArgs = config.get<string[]>("args", []);
  const rawSourceRoot = config.get<string>("sourceRoot", "").trim();

  const args = [...extraArgs, action, filePath];
  if (rawSourceRoot.length > 0) {
    const resolvedRoot = !path.isAbsolute(rawSourceRoot)
        ? path.resolve(cwd, rawSourceRoot)
        : rawSourceRoot;
    args.push("--src", resolvedRoot);
  }

  const terminal = vscode.window.activeTerminal ?? getOrCreateRunTerminal(cwd);
  terminal.show(false); // troque para true se quiser manter o foco no código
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
