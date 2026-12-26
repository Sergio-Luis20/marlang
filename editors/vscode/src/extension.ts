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

export async function activate(context: vscode.ExtensionContext): Promise<void> {
  outputChannel = vscode.window.createOutputChannel("Mar Language Server");
  context.subscriptions.push(outputChannel);

  context.subscriptions.push(
    vscode.commands.registerCommand("mar.restartServer", () =>
      enqueue(() => restartClient())
    )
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
